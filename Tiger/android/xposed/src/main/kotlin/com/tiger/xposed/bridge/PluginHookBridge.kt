package com.tiger.xposed.bridge

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import java.lang.reflect.Method
import java.lang.reflect.Constructor
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bridge between WASM plugins (running in Rust PluginEngine) and the Xposed hook system.
 *
 * This bridge:
 * 1. Queries the PluginEngine (via JNI → Rust) for registered plugin hooks
 * 2. For each plugin hook, creates a [HotSwappableHook] that dispatches to the WASM handler
 * 3. Supports dynamic registration: when a plugin registers a new hook at runtime, installs it
 * 4. Supports hot-swap: when a plugin is updated, atomically replaces the hook handler via CAS
 * 5. Manages full hook lifecycle: register on plugin load, unregister on plugin unload
 * 6. Supports method signature matching for overloaded methods via JVM type descriptors
 *
 * ## Architecture
 *
 * ```
 * Target App Process
 * ┌─────────────────────────────────────────────────────────────────────┐
 * │  PluginHookBridge                                                   │
 * │  ┌──────────────────────┐     ┌──────────────────────────────────┐ │
 * │  │ DynamicHookRegistry  │     │ PluginLifecycleManager           │ │
 * │  │ (ConcurrentHashMap)  │     │ (load/unload/hot-swap tracking)  │ │
 * │  └──────────┬───────────┘     └──────────────┬───────────────────┘ │
 * │             │                                │                     │
 * │  ┌──────────▼───────────┐     ┌──────────────▼───────────────────┐ │
 * │  │ HotSwappableHook     │────►│ WasmDispatchHandler              │ │
 * │  │ (AtomicRef CAS)      │     │ (calls JNI → Rust WASM)          │ │
 * │  └──────────────────────┘     └──────────────────────────────────┘ │
 * │             ▲                                │                     │
 * │             │ hot_swap()                     │ invokePlugin()      │
 * │             │                                ▼                     │
 * │  ┌──────────────────────┐     ┌──────────────────────────────────┐ │
 * │  │ MethodSignatureMatcher│    │ libtiger_core.so (JNI)           │ │
 * │  │ (overload resolution)│     │ → Wasmtime WASM Runtime          │ │
 * │  └──────────────────────┘     └──────────────────────────────────┘ │
 * └─────────────────────────────────────────────────────────────────────┘
 * ```
 *
 * ## Thread Safety
 *
 * All hook dispatches are thread-safe via [HotSwappableHook]'s AtomicReference.
 * Plugin registration/unregistration is synchronized via ConcurrentHashMap.
 * Hot-swap uses CAS — each in-flight call completes with either old or new logic.
 *
 * ## Hook Lifecycle
 *
 * 1. Plugin Load → [onPluginLoaded] → queries plugin for hook declarations → installs hooks
 * 2. Runtime Registration → [registerDynamicHook] → plugin calls tiger_register_hook() → installs immediately
 * 3. Hot-Swap → [hotSwapPluginHooks] → atomic CAS replacement of all plugin handlers
 * 4. Plugin Unload → [onPluginUnloaded] → deactivates all hooks (NoOp) → cleans up registry
 *
 * ## Requirements: 8.3, 30.1, 33.1
 */
object PluginHookBridge {

    private const val TAG = "Tiger.PluginHookBridge"

    /**
     * Registry of active plugin hooks.
     * Key: hookId (format: "{pluginId}:{className}.{methodName}({paramSignature})")
     * Value: [PluginHookEntry] containing the HotSwappableHook and metadata
     */
    private val activeHooks = ConcurrentHashMap<String, PluginHookEntry>()

    /**
     * Registry of plugin hooks grouped by plugin ID.
     * Used for bulk unregistration when a plugin is unloaded.
     * Key: pluginId
     * Value: Set of hookIds belonging to that plugin
     */
    private val pluginHookIndex = ConcurrentHashMap<String, MutableSet<String>>()

    /**
     * Plugin lifecycle state tracking.
     * Key: pluginId
     * Value: [PluginLifecycleState] with load time, status, and metadata
     */
    private val pluginStates = ConcurrentHashMap<String, PluginLifecycleState>()

    /**
     * Reference to the current LoadPackageParam for dynamic hook registration.
     * Set during [installPluginHooks] and used for late-binding hooks.
     */
    @Volatile
    private var currentLpparam: XC_LoadPackage.LoadPackageParam? = null

    /**
     * Whether the native library (libtiger_core.so) is loaded in this process.
     */
    @Volatile
    private var nativeLoaded = false

    /**
     * Counter for total plugin hook dispatches (for monitoring/debugging).
     */
    private val dispatchCounter = AtomicLong(0)

    /**
     * Counter for total dynamic hook registrations.
     */
    private val registrationCounter = AtomicLong(0)

    /**
     * Counter for active in-flight hook calls (used for safe unload).
     */
    private val inFlightCalls = AtomicInteger(0)

    // ========================================================================
    // Public API — Plugin Lifecycle Management (Requirement 33.1, 30.1)
    // ========================================================================

    /**
     * Called when a WASM plugin is loaded into the PluginEngine.
     *
     * This is the entry point for the plugin hook lifecycle. When a plugin
     * is loaded, we:
     * 1. Record the plugin's lifecycle state
     * 2. Query the plugin for its declared hook targets
     * 3. Install all declared hooks dynamically
     *
     * This method is called from the JNI layer when the Rust PluginEngine
     * successfully loads a new plugin (after signature verification and
     * capability checks pass).
     *
     * @param pluginId unique identifier of the loaded plugin
     * @param hookDeclarationsJson JSON array of hook declarations from the plugin manifest
     * @return number of hooks successfully installed
     */
    fun onPluginLoaded(pluginId: String, hookDeclarationsJson: String): Int {
        val lpparam = currentLpparam ?: run {
            log("onPluginLoaded: No LoadPackageParam available, deferring hooks for '$pluginId'")
            // Store as pending — hooks will be installed when installPluginHooks is called
            pluginStates[pluginId] = PluginLifecycleState(
                pluginId = pluginId,
                status = PluginStatus.PENDING,
                loadTimeNanos = System.nanoTime(),
                pendingHookDeclarations = hookDeclarationsJson,
            )
            return 0
        }

        pluginStates[pluginId] = PluginLifecycleState(
            pluginId = pluginId,
            status = PluginStatus.ACTIVE,
            loadTimeNanos = System.nanoTime(),
            pendingHookDeclarations = null,
        )

        val hookDefs = parsePluginHookDefs(pluginId, hookDeclarationsJson)
        if (hookDefs.isEmpty()) {
            log("onPluginLoaded: Plugin '$pluginId' declared no hooks")
            return 0
        }

        var installedCount = 0
        for (hookDef in hookDefs) {
            if (safeInstallHook(lpparam, hookDef)) {
                installedCount++
            }
        }

        log("onPluginLoaded: Installed $installedCount/${hookDefs.size} hooks for plugin '$pluginId'")
        return installedCount
    }

    /**
     * Called when a WASM plugin is unloaded from the PluginEngine.
     *
     * Performs full cleanup:
     * 1. Waits for in-flight hook calls to complete (bounded spin, max 50ms)
     * 2. Replaces all plugin hooks with NoOp handlers (atomic CAS)
     * 3. Removes plugin from all registries
     * 4. Updates lifecycle state to UNLOADED
     *
     * After this call, the plugin's hooks are effectively dead — they still
     * exist in Xposed's hook chain (can't unhook) but do nothing.
     *
     * @param pluginId unique identifier of the plugin being unloaded
     * @return number of hooks deactivated
     */
    fun onPluginUnloaded(pluginId: String): Int {
        val state = pluginStates[pluginId]
        if (state == null) {
            log("onPluginUnloaded: Plugin '$pluginId' was not tracked, nothing to clean up")
            return 0
        }

        // Mark as unloading to prevent new registrations
        pluginStates[pluginId] = state.copy(status = PluginStatus.UNLOADING)

        // Wait for in-flight calls to drain (bounded: max 50ms)
        val deadline = System.nanoTime() + 50_000_000L // 50ms
        while (inFlightCalls.get() > 0 && System.nanoTime() < deadline) {
            Thread.yield()
        }

        // Deactivate all hooks belonging to this plugin
        val deactivatedCount = unregisterPluginHooks(pluginId)

        // Update lifecycle state
        pluginStates[pluginId] = state.copy(
            status = PluginStatus.UNLOADED,
            unloadTimeNanos = System.nanoTime(),
        )

        log("onPluginUnloaded: Plugin '$pluginId' fully unloaded, $deactivatedCount hooks deactivated")
        return deactivatedCount
    }

    /**
     * Register a dynamic hook at runtime from a WASM plugin.
     *
     * Called from the JNI layer when a plugin invokes `tiger_register_hook()` at runtime
     * (not just at init time). This enables plugins to dynamically decide which methods
     * to hook based on runtime conditions.
     *
     * The hook is installed immediately if a LoadPackageParam is available.
     * Otherwise, it is queued as pending.
     *
     * @param pluginId the plugin requesting the hook registration
     * @param className fully qualified Java class name (e.g., "android.os.Build")
     * @param methodName method or field name (e.g., "getSerial" or "MODEL")
     * @param paramTypes JVM type descriptors for method parameters (e.g., ["int", "java.lang.String"])
     *                   Empty array for fields or methods with no parameters.
     * @param hookType "method_before", "method_after", "field_read", or "field_write"
     * @param handlerFnIndex WASM function table index of the handler in the plugin
     * @return 0 on success, negative error code on failure
     */
    fun registerDynamicHook(
        pluginId: String,
        className: String,
        methodName: String,
        paramTypes: Array<String>,
        hookType: String,
        handlerFnIndex: Int,
    ): Int {
        // Validate plugin state — only ACTIVE plugins can register hooks
        val state = pluginStates[pluginId]
        if (state == null || state.status != PluginStatus.ACTIVE) {
            log("registerDynamicHook: Plugin '$pluginId' is not active (state=${state?.status}), rejecting")
            return -1
        }

        val hookDef = PluginHookDef(
            pluginId = pluginId,
            className = className,
            memberName = methodName,
            paramTypes = paramTypes.toList(),
            hookType = parseHookType(hookType),
            handlerFnIndex = handlerFnIndex,
        )

        val lpparam = currentLpparam
        if (lpparam == null) {
            // Queue as pending — will be installed when installPluginHooks is called
            val pendingState = pluginStates[pluginId]
            if (pendingState != null) {
                val existing = pendingState.pendingDynamicHooks ?: mutableListOf()
                existing.add(hookDef)
                pluginStates[pluginId] = pendingState.copy(pendingDynamicHooks = existing)
            }
            log("registerDynamicHook: No lpparam, queued hook for '$pluginId': $className.$methodName")
            return 0
        }

        // Install immediately
        val success = safeInstallHook(lpparam, hookDef)
        if (success) {
            registrationCounter.incrementAndGet()
            log("registerDynamicHook: Installed hook for '$pluginId': $className.$methodName(${paramTypes.joinToString(",")})")
            return 0
        }

        log("registerDynamicHook: Failed to install hook for '$pluginId': $className.$methodName")
        return -2
    }

    /**
     * Hot-swap all hooks belonging to a plugin with updated handler logic.
     *
     * Called when a plugin is hot-reloaded (new WASM binary loaded). All existing
     * hooks for the plugin have their handlers atomically replaced via CAS.
     * In-flight calls complete with either old or new logic — never mixed.
     *
     * @param pluginId the plugin being hot-swapped
     * @param newHandlerFnIndexMap map of hookId → new handler function index
     * @return number of hooks successfully swapped
     */
    fun hotSwapPluginHooks(pluginId: String, newHandlerFnIndexMap: Map<String, Int>): Int {
        val hookIds = pluginHookIndex[pluginId] ?: run {
            log("hotSwapPluginHooks: No hooks registered for plugin '$pluginId'")
            return 0
        }

        var swappedCount = 0
        for (hookId in hookIds) {
            val entry = activeHooks[hookId] ?: continue
            val newFnIndex = newHandlerFnIndexMap[hookId] ?: entry.hookDef.handlerFnIndex

            // Create new handler pointing to the updated WASM function
            val newHandler = WasmDispatchHandler(
                pluginId = pluginId,
                hookDef = entry.hookDef.copy(handlerFnIndex = newFnIndex),
                inFlightCounter = inFlightCalls,
                dispatchCounter = dispatchCounter,
            )

            // Atomic CAS swap — in-flight calls finish with old handler
            entry.hotSwappableHook.swapHandler(newHandler)
            swappedCount++
        }

        log("hotSwapPluginHooks: Swapped $swappedCount hooks for plugin '$pluginId'")
        return swappedCount
    }

    /**
     * Get the lifecycle state of a plugin.
     *
     * @param pluginId the plugin to query
     * @return lifecycle state, or null if plugin was never loaded in this process
     */
    fun getPluginState(pluginId: String): PluginLifecycleState? = pluginStates[pluginId]

    /**
     * Get all active plugin IDs (plugins with at least one installed hook).
     */
    fun getActivePluginIds(): Set<String> = pluginHookIndex.keys.toSet()

    /**
     * Get the total number of hook dispatches across all plugins.
     */
    fun getTotalDispatches(): Long = dispatchCounter.get()

    /**
     * Get the total number of dynamic hook registrations.
     */
    fun getTotalRegistrations(): Long = registrationCounter.get()

    /**
     * Get the number of currently active hooks across all plugins.
     */
    fun getActiveHookCount(): Int = activeHooks.size

    // ========================================================================
    // Public API — Called from Main.handleLoadPackage
    // ========================================================================

    /**
     * Install all plugin hooks for the current target package.
     *
     * Called from [com.tiger.xposed.Main.handleLoadPackage] after category hooks
     * are installed. Queries the PluginEngine for hooks targeting this package
     * and installs them as [HotSwappableHook] instances.
     *
     * Also installs any pending hooks from plugins that were loaded before
     * the target process started (deferred registration).
     *
     * @param lpparam the LoadPackageParam for the target app
     */
    fun installPluginHooks(lpparam: XC_LoadPackage.LoadPackageParam) {
        currentLpparam = lpparam

        if (!ensureNativeLoaded()) {
            log("installPluginHooks: Native library not available, skipping plugin hooks")
            return
        }

        // Install pending hooks from plugins loaded before this process started
        installPendingPluginHooks(lpparam)

        // Query the PluginEngine for hooks registered by all loaded plugins
        val hookDefs = queryPluginHooks(lpparam.packageName)
        if (hookDefs.isEmpty()) {
            log("installPluginHooks: No plugin hooks for ${lpparam.packageName}")
            return
        }

        log("installPluginHooks: Installing ${hookDefs.size} plugin hook(s) for ${lpparam.packageName}")

        for (hookDef in hookDefs) {
            safeInstallHook(lpparam, hookDef)
        }
    }

    // ========================================================================
    // Private — Hook Installation
    // ========================================================================

    /**
     * Safely install a single hook, catching exceptions.
     *
     * Resolves the target class and method using [MethodSignatureMatcher],
     * creates a [WasmDispatchHandler], wraps it in a [HotSwappableHook],
     * and registers it with Xposed.
     *
     * @param lpparam the LoadPackageParam providing the ClassLoader
     * @param hookDef the hook definition from the plugin
     * @return true if the hook was installed successfully
     */
    private fun safeInstallHook(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hookDef: PluginHookDef,
    ): Boolean {
        return try {
            installHookInternal(lpparam, hookDef)
            true
        } catch (e: ClassNotFoundException) {
            log("safeInstallHook: Class not found: ${hookDef.className} (plugin=${hookDef.pluginId})")
            false
        } catch (e: NoSuchMethodException) {
            log("safeInstallHook: Method not found: ${hookDef.className}.${hookDef.memberName} " +
                "params=${hookDef.paramTypes} (plugin=${hookDef.pluginId})")
            false
        } catch (e: Throwable) {
            log("safeInstallHook: Unexpected error installing hook " +
                "${hookDef.className}.${hookDef.memberName}: ${e.message}")
            false
        }
    }

    /**
     * Internal hook installation — resolves class/method and registers with Xposed.
     *
     * For method hooks:
     * - Uses [MethodSignatureMatcher.resolveMethod] to find the exact method
     *   (handles overloaded methods via parameter type matching)
     * - Creates a [WasmDispatchHandler] that dispatches to the WASM plugin
     * - Wraps in [HotSwappableHook] for atomic hot-swap support
     * - Registers with XposedBridge
     *
     * For field hooks:
     * - Hooks the class's static initializer or field accessor
     * - Uses field reflection to set/intercept field values
     *
     * @throws ClassNotFoundException if the target class cannot be found
     * @throws NoSuchMethodException if the target method cannot be resolved
     */
    private fun installHookInternal(
        lpparam: XC_LoadPackage.LoadPackageParam,
        hookDef: PluginHookDef,
    ) {
        val classLoader = lpparam.classLoader
        val targetClass = XposedHelpers.findClass(hookDef.className, classLoader)

        val hookId = buildHookId(hookDef)

        // Check if this hook is already installed (idempotent)
        if (activeHooks.containsKey(hookId)) {
            log("installHookInternal: Hook already installed: $hookId")
            return
        }

        // Create the WASM dispatch handler
        val handler = WasmDispatchHandler(
            pluginId = hookDef.pluginId,
            hookDef = hookDef,
            inFlightCounter = inFlightCalls,
            dispatchCounter = dispatchCounter,
        )

        val hotSwappableHook = HotSwappableHook(handler)

        when (hookDef.hookType) {
            HookType.METHOD_BEFORE, HookType.METHOD_AFTER -> {
                installMethodHook(targetClass, hookDef, hotSwappableHook, classLoader)
            }
            HookType.FIELD_READ -> {
                installFieldReadHook(targetClass, hookDef, hotSwappableHook, classLoader)
            }
            HookType.FIELD_WRITE -> {
                installFieldWriteHook(targetClass, hookDef, hotSwappableHook, classLoader)
            }
        }

        // Register in the active hooks registry
        val entry = PluginHookEntry(
            hookId = hookId,
            hookDef = hookDef,
            hotSwappableHook = hotSwappableHook,
            installedAtNanos = System.nanoTime(),
        )
        activeHooks[hookId] = entry

        // Update plugin → hookId index
        pluginHookIndex.getOrPut(hookDef.pluginId) {
            ConcurrentHashMap.newKeySet()
        }.add(hookId)

        registrationCounter.incrementAndGet()
    }

    /**
     * Install a method hook using Xposed, with overload resolution via signature matching.
     *
     * Uses [MethodSignatureMatcher] to resolve the exact method when parameter types
     * are specified. If no parameter types are given, hooks all overloads.
     */
    private fun installMethodHook(
        targetClass: Class<*>,
        hookDef: PluginHookDef,
        hook: HotSwappableHook,
        classLoader: ClassLoader,
    ) {
        if (hookDef.memberName == "<init>") {
            // Constructor hook
            if (hookDef.paramTypes.isEmpty()) {
                // Hook all constructors
                for (ctor in targetClass.declaredConstructors) {
                    XposedBridge.hookMethod(ctor, hook)
                }
            } else {
                val paramClasses = MethodSignatureMatcher.resolveParamTypes(
                    hookDef.paramTypes, classLoader
                )
                val ctor = MethodSignatureMatcher.resolveConstructor(targetClass, paramClasses)
                XposedBridge.hookMethod(ctor, hook)
            }
        } else if (hookDef.paramTypes.isEmpty()) {
            // No param types specified — hook all overloads of this method name
            val methods = targetClass.declaredMethods.filter { it.name == hookDef.memberName }
            if (methods.isEmpty()) {
                throw NoSuchMethodException(
                    "${hookDef.className}.${hookDef.memberName} (no overloads found)"
                )
            }
            for (method in methods) {
                XposedBridge.hookMethod(method, hook)
            }
        } else {
            // Specific overload — resolve via parameter type matching
            val paramClasses = MethodSignatureMatcher.resolveParamTypes(
                hookDef.paramTypes, classLoader
            )
            val method = MethodSignatureMatcher.resolveMethod(
                targetClass, hookDef.memberName, paramClasses
            )
            XposedBridge.hookMethod(method, hook)
        }
    }

    /**
     * Install a field read hook.
     *
     * Since Xposed doesn't directly support field hooks, we implement this by:
     * 1. Hooking the class's static initializer (<clinit>) to intercept field initialization
     * 2. Using XposedHelpers.setStaticObjectField to override the field value
     * 3. Hooking any getter methods that access the field
     *
     * For static final fields (like Build.MODEL), we directly set the field value
     * after class initialization using reflection with accessibility override.
     */
    private fun installFieldReadHook(
        targetClass: Class<*>,
        hookDef: PluginHookDef,
        hook: HotSwappableHook,
        classLoader: ClassLoader,
    ) {
        // For static fields, we use a class-load callback approach:
        // Set the field value directly using XposedHelpers
        try {
            // Invoke the WASM handler to get the replacement value
            val replacementValue = invokePluginForFieldValue(hookDef)
            if (replacementValue != null) {
                XposedHelpers.setStaticObjectField(targetClass, hookDef.memberName, replacementValue)
            }
        } catch (e: Throwable) {
            log("installFieldReadHook: Failed to set field ${hookDef.className}.${hookDef.memberName}: ${e.message}")
        }

        // Also hook any getter methods that might access this field
        // Common pattern: getXxx() methods that return the field value
        val getterName = "get${hookDef.memberName.replaceFirstChar { it.uppercase() }}"
        try {
            val getterMethods = targetClass.declaredMethods.filter { it.name == getterName }
            for (method in getterMethods) {
                XposedBridge.hookMethod(method, hook)
            }
        } catch (_: Throwable) {
            // Getter may not exist — that's fine
        }
    }

    /**
     * Install a field write hook.
     *
     * Hooks setter methods for the target field to intercept writes.
     */
    private fun installFieldWriteHook(
        targetClass: Class<*>,
        hookDef: PluginHookDef,
        hook: HotSwappableHook,
        classLoader: ClassLoader,
    ) {
        val setterName = "set${hookDef.memberName.replaceFirstChar { it.uppercase() }}"
        try {
            val setterMethods = targetClass.declaredMethods.filter { it.name == setterName }
            for (method in setterMethods) {
                XposedBridge.hookMethod(method, hook)
            }
        } catch (e: Throwable) {
            log("installFieldWriteHook: No setter found for ${hookDef.className}.${hookDef.memberName}")
        }
    }

    // ========================================================================
    // Private — Hook Unregistration
    // ========================================================================

    /**
     * Unregister all hooks belonging to a plugin.
     *
     * Since Xposed doesn't support unhooking, we replace all handlers with
     * [NoOpHandler] which does nothing. This effectively deactivates the hooks
     * without removing them from the hook chain.
     *
     * @param pluginId the plugin whose hooks should be deactivated
     * @return number of hooks deactivated
     */
    private fun unregisterPluginHooks(pluginId: String): Int {
        val hookIds = pluginHookIndex.remove(pluginId) ?: return 0
        var count = 0

        for (hookId in hookIds) {
            val entry = activeHooks.remove(hookId) ?: continue
            // Replace handler with NoOp — atomic, in-flight calls finish with old handler
            entry.hotSwappableHook.swapHandler(NoOpHandler)
            count++
        }

        return count
    }

    // ========================================================================
    // Private — Pending Hook Installation
    // ========================================================================

    /**
     * Install hooks from plugins that were loaded before the target process started.
     *
     * When a plugin is loaded (via onPluginLoaded) but no LoadPackageParam is available
     * yet, hooks are stored as pending. This method installs them once the target
     * process is ready.
     */
    private fun installPendingPluginHooks(lpparam: XC_LoadPackage.LoadPackageParam) {
        for ((pluginId, state) in pluginStates) {
            if (state.status != PluginStatus.PENDING) continue

            // Install hooks from the initial declaration
            val pendingJson = state.pendingHookDeclarations
            if (pendingJson != null) {
                val hookDefs = parsePluginHookDefs(pluginId, pendingJson)
                var installed = 0
                for (hookDef in hookDefs) {
                    if (safeInstallHook(lpparam, hookDef)) installed++
                }
                log("installPendingPluginHooks: Installed $installed pending hooks for '$pluginId'")
            }

            // Install dynamically registered hooks that were queued
            val pendingDynamic = state.pendingDynamicHooks
            if (pendingDynamic != null && pendingDynamic.isNotEmpty()) {
                var installed = 0
                for (hookDef in pendingDynamic) {
                    if (safeInstallHook(lpparam, hookDef)) installed++
                }
                log("installPendingPluginHooks: Installed $installed pending dynamic hooks for '$pluginId'")
            }

            // Transition to ACTIVE
            pluginStates[pluginId] = state.copy(
                status = PluginStatus.ACTIVE,
                pendingHookDeclarations = null,
                pendingDynamicHooks = null,
            )
        }
    }

    // ========================================================================
    // Private — Plugin Engine Query (JNI → Rust)
    // ========================================================================

    /**
     * Query the Rust PluginEngine for hooks targeting a specific package.
     *
     * Calls into libtiger_core.so via JNI to get all registered plugin hooks
     * that should be applied to the given target package.
     *
     * @param targetPackage the package name of the target app
     * @return list of hook definitions from all loaded plugins
     */
    private fun queryPluginHooks(targetPackage: String): List<PluginHookDef> {
        return try {
            val json = nativeQueryPluginHooks(targetPackage)
            if (json.isNullOrEmpty()) return emptyList()
            parsePluginHookDefsFromQuery(json)
        } catch (e: Throwable) {
            log("queryPluginHooks: JNI call failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * Invoke the WASM plugin handler to get a field replacement value.
     *
     * Used for field_read hooks where we need the plugin to provide
     * the spoofed value at hook installation time.
     *
     * @param hookDef the field hook definition
     * @return the replacement value as a String, or null for passthrough
     */
    private fun invokePluginForFieldValue(hookDef: PluginHookDef): Any? {
        return try {
            val result = nativeInvokePluginHook(
                hookDef.pluginId,
                hookDef.handlerFnIndex,
                hookDef.className,
                hookDef.memberName,
                "" // empty args for field read
            )
            if (result.isNullOrEmpty()) null else result
        } catch (e: Throwable) {
            log("invokePluginForFieldValue: Failed for ${hookDef.pluginId}: ${e.message}")
            null
        }
    }

    // ========================================================================
    // Private — JSON Parsing
    // ========================================================================

    /**
     * Parse plugin hook declarations from JSON.
     *
     * Expected format (from plugin manifest or tiger_register_hook):
     * ```json
     * [
     *   {
     *     "type": "method",
     *     "class": "android.os.Build",
     *     "method": "getSerial",
     *     "params": [""],
     *     "handler_fn": 1
     *   },
     *   {
     *     "type": "field",
     *     "class": "android.os.Build",
     *     "field": "MODEL",
     *     "handler_fn": 2
     *   }
     * ]
     * ```
     */
    private fun parsePluginHookDefs(pluginId: String, json: String): List<PluginHookDef> {
        return try {
            val defs = mutableListOf<PluginHookDef>()
            // Simple JSON array parsing without external dependencies
            // (Xposed modules should minimize dependencies)
            val entries = parseJsonArray(json)
            for (entry in entries) {
                val def = parseHookDefFromMap(pluginId, entry)
                if (def != null) defs.add(def)
            }
            defs
        } catch (e: Throwable) {
            log("parsePluginHookDefs: Failed to parse JSON for '$pluginId': ${e.message}")
            emptyList()
        }
    }

    /**
     * Parse hook definitions from the native query response.
     * Same format as [parsePluginHookDefs] but entries include pluginId.
     */
    private fun parsePluginHookDefsFromQuery(json: String): List<PluginHookDef> {
        return try {
            val defs = mutableListOf<PluginHookDef>()
            val entries = parseJsonArray(json)
            for (entry in entries) {
                val pluginId = entry["plugin_id"] ?: continue
                val def = parseHookDefFromMap(pluginId, entry)
                if (def != null) defs.add(def)
            }
            defs
        } catch (e: Throwable) {
            log("parsePluginHookDefsFromQuery: Failed to parse: ${e.message}")
            emptyList()
        }
    }

    /**
     * Parse a single hook definition from a key-value map.
     */
    private fun parseHookDefFromMap(pluginId: String, map: Map<String, String>): PluginHookDef? {
        val type = map["type"] ?: return null
        val className = map["class"] ?: return null
        val handlerFn = map["handler_fn"]?.toIntOrNull() ?: 0

        return when (type) {
            "method" -> {
                val methodName = map["method"] ?: return null
                val params = map["params"]
                    ?.removeSurrounding("[", "]")
                    ?.split(",")
                    ?.map { it.trim().removeSurrounding("\"") }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList()

                PluginHookDef(
                    pluginId = pluginId,
                    className = className,
                    memberName = methodName,
                    paramTypes = params,
                    hookType = HookType.METHOD_BEFORE,
                    handlerFnIndex = handlerFn,
                )
            }
            "method_after" -> {
                val methodName = map["method"] ?: return null
                val params = map["params"]
                    ?.removeSurrounding("[", "]")
                    ?.split(",")
                    ?.map { it.trim().removeSurrounding("\"") }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList()

                PluginHookDef(
                    pluginId = pluginId,
                    className = className,
                    memberName = methodName,
                    paramTypes = params,
                    hookType = HookType.METHOD_AFTER,
                    handlerFnIndex = handlerFn,
                )
            }
            "field" -> {
                val fieldName = map["field"] ?: return null
                PluginHookDef(
                    pluginId = pluginId,
                    className = className,
                    memberName = fieldName,
                    paramTypes = emptyList(),
                    hookType = HookType.FIELD_READ,
                    handlerFnIndex = handlerFn,
                )
            }
            "field_write" -> {
                val fieldName = map["field"] ?: return null
                PluginHookDef(
                    pluginId = pluginId,
                    className = className,
                    memberName = fieldName,
                    paramTypes = emptyList(),
                    hookType = HookType.FIELD_WRITE,
                    handlerFnIndex = handlerFn,
                )
            }
            else -> {
                log("parseHookDefFromMap: Unknown hook type '$type'")
                null
            }
        }
    }

    /**
     * Minimal JSON array parser for hook definitions.
     *
     * Parses a JSON array of objects into a list of string maps.
     * This avoids pulling in a full JSON library (Gson/Moshi) into the Xposed module.
     *
     * Handles the specific format used by tigerdk hook definitions.
     */
    private fun parseJsonArray(json: String): List<Map<String, String>> {
        val results = mutableListOf<Map<String, String>>()
        val trimmed = json.trim()
        if (!trimmed.startsWith("[")) return results

        // Split into individual objects
        var depth = 0
        var objStart = -1
        for (i in trimmed.indices) {
            when (trimmed[i]) {
                '{' -> {
                    if (depth == 1) objStart = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 1 && objStart >= 0) {
                        val objStr = trimmed.substring(objStart, i + 1)
                        val map = parseJsonObject(objStr)
                        if (map.isNotEmpty()) results.add(map)
                        objStart = -1
                    }
                }
                '[' -> if (depth == 0) depth = 1
            }
        }
        return results
    }

    /**
     * Parse a single JSON object into a string map.
     * Handles nested arrays (like "params") by keeping them as raw strings.
     */
    private fun parseJsonObject(json: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val content = json.trim().removeSurrounding("{", "}")

        var i = 0
        while (i < content.length) {
            // Find key
            val keyStart = content.indexOf('"', i)
            if (keyStart < 0) break
            val keyEnd = content.indexOf('"', keyStart + 1)
            if (keyEnd < 0) break
            val key = content.substring(keyStart + 1, keyEnd)

            // Find colon
            val colonIdx = content.indexOf(':', keyEnd + 1)
            if (colonIdx < 0) break

            // Find value
            var valueStart = colonIdx + 1
            while (valueStart < content.length && content[valueStart] == ' ') valueStart++

            if (valueStart >= content.length) break

            val value: String
            when (content[valueStart]) {
                '"' -> {
                    // String value
                    val valueEnd = findClosingQuote(content, valueStart + 1)
                    value = content.substring(valueStart + 1, valueEnd)
                    i = valueEnd + 1
                }
                '[' -> {
                    // Array value — keep as raw string
                    val arrayEnd = findClosingBracket(content, valueStart)
                    value = content.substring(valueStart, arrayEnd + 1)
                    i = arrayEnd + 1
                }
                else -> {
                    // Number or other literal
                    var valueEnd = valueStart
                    while (valueEnd < content.length && content[valueEnd] != ',' && content[valueEnd] != '}') {
                        valueEnd++
                    }
                    value = content.substring(valueStart, valueEnd).trim()
                    i = valueEnd
                }
            }

            map[key] = value
            // Skip comma
            while (i < content.length && (content[i] == ',' || content[i] == ' ')) i++
        }

        return map
    }

    private fun findClosingQuote(s: String, startAfterQuote: Int): Int {
        var i = startAfterQuote
        while (i < s.length) {
            if (s[i] == '"' && (i == 0 || s[i - 1] != '\\')) return i
            i++
        }
        return s.length - 1
    }

    private fun findClosingBracket(s: String, openIdx: Int): Int {
        var depth = 0
        for (i in openIdx until s.length) {
            when (s[i]) {
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return s.length - 1
    }

    // ========================================================================
    // Private — Utility
    // ========================================================================

    /**
     * Build a unique hook ID from a hook definition.
     * Format: "{pluginId}:{className}.{methodName}({param1,param2,...})"
     */
    private fun buildHookId(hookDef: PluginHookDef): String {
        val paramSig = hookDef.paramTypes.joinToString(",")
        return "${hookDef.pluginId}:${hookDef.className}.${hookDef.memberName}($paramSig)"
    }

    /**
     * Parse a hook type string into the [HookType] enum.
     */
    private fun parseHookType(type: String): HookType {
        return when (type.lowercase()) {
            "method_before", "method" -> HookType.METHOD_BEFORE
            "method_after" -> HookType.METHOD_AFTER
            "field_read", "field" -> HookType.FIELD_READ
            "field_write" -> HookType.FIELD_WRITE
            else -> HookType.METHOD_BEFORE
        }
    }

    /**
     * Ensure the native library (libtiger_core.so) is loaded.
     * Returns true if loaded successfully, false otherwise.
     */
    private fun ensureNativeLoaded(): Boolean {
        if (nativeLoaded) return true
        return try {
            System.loadLibrary("tiger_core")
            nativeLoaded = true
            true
        } catch (e: UnsatisfiedLinkError) {
            log("ensureNativeLoaded: Failed to load libtiger_core.so: ${e.message}")
            false
        }
    }

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    // ========================================================================
    // JNI Native Methods (implemented in libtiger_core.so)
    // ========================================================================

    /**
     * Query the Rust PluginEngine for hooks targeting a specific package.
     *
     * @param targetPackage the package name to query hooks for
     * @return JSON string of hook definitions, or null if none
     */
    @JvmStatic
    private external fun nativeQueryPluginHooks(targetPackage: String): String?

    /**
     * Invoke a WASM plugin hook handler and get the result.
     *
     * @param pluginId the plugin to invoke
     * @param handlerFnIndex the WASM function table index
     * @param className the target class name
     * @param memberName the target method/field name
     * @param argsJson serialized arguments as JSON
     * @return the hook result as a string, or null for passthrough
     */
    @JvmStatic
    private external fun nativeInvokePluginHook(
        pluginId: String,
        handlerFnIndex: Int,
        className: String,
        memberName: String,
        argsJson: String,
    ): String?
}

// ============================================================================
// Data Classes
// ============================================================================

/**
 * Hook type enum matching the tigerdk HookType.
 */
enum class HookType {
    METHOD_BEFORE,
    METHOD_AFTER,
    FIELD_READ,
    FIELD_WRITE,
}

/**
 * Plugin lifecycle status.
 */
enum class PluginStatus {
    /** Plugin loaded but target process not yet available — hooks are pending. */
    PENDING,
    /** Plugin is active with hooks installed. */
    ACTIVE,
    /** Plugin is being unloaded — no new registrations accepted. */
    UNLOADING,
    /** Plugin fully unloaded — all hooks deactivated. */
    UNLOADED,
}

/**
 * Plugin lifecycle state tracking.
 */
data class PluginLifecycleState(
    val pluginId: String,
    val status: PluginStatus,
    val loadTimeNanos: Long,
    val unloadTimeNanos: Long? = null,
    /** JSON hook declarations waiting to be installed (when lpparam becomes available). */
    val pendingHookDeclarations: String? = null,
    /** Dynamically registered hooks waiting to be installed. */
    val pendingDynamicHooks: MutableList<PluginHookDef>? = null,
)

/**
 * A hook definition from a WASM plugin.
 *
 * Describes what class/method/field to hook and which WASM function handles it.
 */
data class PluginHookDef(
    /** Plugin that owns this hook. */
    val pluginId: String,
    /** Fully qualified Java class name (e.g., "android.os.Build"). */
    val className: String,
    /** Method or field name (e.g., "getSerial" or "MODEL"). */
    val memberName: String,
    /**
     * Parameter types for method signature matching.
     * Uses Java type names: "int", "long", "boolean", "java.lang.String", etc.
     * Empty list means hook all overloads (or field hook).
     */
    val paramTypes: List<String>,
    /** The type of hook to install. */
    val hookType: HookType,
    /** WASM function table index of the handler in the plugin. */
    val handlerFnIndex: Int,
)

/**
 * An active hook entry in the registry.
 */
data class PluginHookEntry(
    /** Unique hook identifier. */
    val hookId: String,
    /** The hook definition from the plugin. */
    val hookDef: PluginHookDef,
    /** The hot-swappable hook instance registered with Xposed. */
    val hotSwappableHook: HotSwappableHook,
    /** Timestamp when the hook was installed. */
    val installedAtNanos: Long,
)

// ============================================================================
// WasmDispatchHandler — Dispatches hook calls to WASM plugin via JNI
// ============================================================================

/**
 * Hook handler that dispatches method interceptions to a WASM plugin.
 *
 * When a hooked method is called in the target app, this handler:
 * 1. Increments the in-flight call counter (for safe unload tracking)
 * 2. Serializes the method arguments
 * 3. Calls into libtiger_core.so via JNI to invoke the WASM handler
 * 4. Applies the result (replace return value, passthrough, or throw)
 * 5. Decrements the in-flight call counter
 *
 * Thread-safe: multiple threads can dispatch concurrently.
 * Hot-swap safe: the handler reference is read once by [HotSwappableHook].
 */
class WasmDispatchHandler(
    private val pluginId: String,
    private val hookDef: PluginHookDef,
    private val inFlightCounter: AtomicInteger,
    private val dispatchCounter: AtomicLong,
) : HookHandler() {

    override val handlerName: String
        get() = "WASM:$pluginId:${hookDef.className}.${hookDef.memberName}"

    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
        if (hookDef.hookType != HookType.METHOD_BEFORE && hookDef.hookType != HookType.FIELD_READ) {
            return
        }

        inFlightCounter.incrementAndGet()
        try {
            dispatchCounter.incrementAndGet()

            // Serialize arguments to JSON for the WASM handler
            val argsJson = serializeArgs(param.args)

            // Call into native to invoke the WASM plugin handler
            val result = nativeDispatchHook(
                pluginId,
                hookDef.handlerFnIndex,
                hookDef.className,
                hookDef.memberName,
                argsJson,
            )

            // Apply result
            if (result != null) {
                applyHookResult(param, result)
            }
        } catch (e: Throwable) {
            // Plugin errors should not crash the target app
            XposedBridge.log("[Tiger.WasmDispatch] Error in plugin '$pluginId': ${e.message}")
        } finally {
            inFlightCounter.decrementAndGet()
        }
    }

    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
        if (hookDef.hookType != HookType.METHOD_AFTER) {
            return
        }

        inFlightCounter.incrementAndGet()
        try {
            dispatchCounter.incrementAndGet()

            // Include original result in args for after-hooks
            val argsJson = serializeArgsWithResult(param.args, param.result)

            val result = nativeDispatchHook(
                pluginId,
                hookDef.handlerFnIndex,
                hookDef.className,
                hookDef.memberName,
                argsJson,
            )

            if (result != null) {
                applyHookResult(param, result)
            }
        } catch (e: Throwable) {
            XposedBridge.log("[Tiger.WasmDispatch] Error in plugin '$pluginId' (after): ${e.message}")
        } finally {
            inFlightCounter.decrementAndGet()
        }
    }

    /**
     * Apply the WASM hook result to the method hook param.
     *
     * Result format from native:
     * - null or empty: passthrough (don't modify)
     * - "REPLACE:<value>": replace the return value
     * - "THROW:<message>": throw an exception
     */
    private fun applyHookResult(param: XC_MethodHook.MethodHookParam, result: String) {
        when {
            result.startsWith("REPLACE:") -> {
                val value = result.removePrefix("REPLACE:")
                param.result = deserializeReturnValue(value, param.method)
            }
            result.startsWith("THROW:") -> {
                val message = result.removePrefix("THROW:")
                param.throwable = RuntimeException(message)
            }
            // else: passthrough
        }
    }

    /**
     * Serialize method arguments to a JSON string for the WASM handler.
     */
    private fun serializeArgs(args: Array<Any?>?): String {
        if (args == null || args.isEmpty()) return "[]"
        val sb = StringBuilder("[")
        for (i in args.indices) {
            if (i > 0) sb.append(",")
            sb.append(serializeValue(args[i]))
        }
        sb.append("]")
        return sb.toString()
    }

    /**
     * Serialize method arguments plus the original return value.
     */
    private fun serializeArgsWithResult(args: Array<Any?>?, result: Any?): String {
        val argsStr = serializeArgs(args)
        val resultStr = serializeValue(result)
        return """{"args":$argsStr,"result":$resultStr}"""
    }

    /**
     * Serialize a single value to JSON-compatible string.
     */
    private fun serializeValue(value: Any?): String {
        return when (value) {
            null -> "null"
            is String -> "\"${escapeJsonString(value)}\""
            is Boolean -> value.toString()
            is Number -> value.toString()
            is ByteArray -> "\"${android.util.Base64.encodeToString(value, android.util.Base64.NO_WRAP)}\""
            is CharArray -> "\"${String(value)}\""
            else -> "\"${escapeJsonString(value.toString())}\""
        }
    }

    /**
     * Escape special characters in a JSON string.
     */
    private fun escapeJsonString(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /**
     * Deserialize a return value string to the appropriate type based on the method signature.
     */
    private fun deserializeReturnValue(value: String, method: java.lang.reflect.Member?): Any? {
        if (method !is Method) return value

        return when (method.returnType) {
            String::class.java, java.lang.String::class.java -> value
            Int::class.java, java.lang.Integer::class.java -> value.toIntOrNull() ?: 0
            Long::class.java, java.lang.Long::class.java -> value.toLongOrNull() ?: 0L
            Float::class.java, java.lang.Float::class.java -> value.toFloatOrNull() ?: 0f
            Double::class.java, java.lang.Double::class.java -> value.toDoubleOrNull() ?: 0.0
            Boolean::class.java, java.lang.Boolean::class.java -> value.toBooleanStrictOrNull() ?: false
            ByteArray::class.java -> android.util.Base64.decode(value, android.util.Base64.NO_WRAP)
            else -> value
        }
    }

    companion object {
        /**
         * JNI call to dispatch a hook invocation to the WASM plugin engine.
         *
         * @param pluginId the plugin to invoke
         * @param handlerFnIndex WASM function table index
         * @param className target class name
         * @param memberName target method/field name
         * @param argsJson serialized arguments
         * @return result string, or null for passthrough
         */
        @JvmStatic
        private external fun nativeDispatchHook(
            pluginId: String,
            handlerFnIndex: Int,
            className: String,
            memberName: String,
            argsJson: String,
        ): String?
    }
}

// ============================================================================
// NoOpHandler — Used to deactivate hooks on plugin unload
// ============================================================================

/**
 * A no-op hook handler that does nothing.
 *
 * Used to replace active handlers when a plugin is unloaded.
 * Since Xposed doesn't support unhooking, we swap in this handler
 * to effectively deactivate the hook without removing it from the chain.
 */
object NoOpHandler : HookHandler() {
    override val handlerName: String = "NoOp"
    // Both beforeHookedMethod and afterHookedMethod are inherited as no-ops
}

// ============================================================================
// MethodSignatureMatcher — Overloaded method resolution
// ============================================================================

/**
 * Resolves overloaded Java methods by matching parameter type signatures.
 *
 * When a WASM plugin declares a hook on a method like `getImei(int)`, we need
 * to find the exact overload among potentially many methods with the same name.
 * This class handles:
 *
 * - Primitive type name resolution ("int" → Int::class.java)
 * - Fully qualified class name resolution ("java.lang.String" → String::class.java)
 * - Array type resolution ("int[]" → IntArray::class.java)
 * - Constructor resolution ("<init>" with parameter types)
 *
 * ## JVM Type Descriptor Support
 *
 * Accepts both human-readable names and JVM descriptors:
 * - "int", "long", "boolean", "byte", "char", "short", "float", "double"
 * - "java.lang.String", "android.content.Context"
 * - "int[]", "java.lang.String[]"
 * - "I" (JVM descriptor for int), "Ljava/lang/String;" (JVM descriptor)
 */
object MethodSignatureMatcher {

    /**
     * Resolve parameter type names to Class objects.
     *
     * @param paramTypeNames list of type names (e.g., ["int", "java.lang.String"])
     * @param classLoader the ClassLoader to use for resolving non-primitive types
     * @return array of resolved Class objects
     * @throws ClassNotFoundException if a type cannot be resolved
     */
    fun resolveParamTypes(paramTypeNames: List<String>, classLoader: ClassLoader): Array<Class<*>> {
        return paramTypeNames.map { typeName ->
            resolveType(typeName.trim(), classLoader)
        }.toTypedArray()
    }

    /**
     * Resolve a single type name to a Class object.
     *
     * Handles:
     * - Primitive types: "int", "long", "boolean", etc.
     * - Primitive arrays: "int[]", "byte[]", etc.
     * - Object types: "java.lang.String", "android.content.Context"
     * - Object arrays: "java.lang.String[]"
     * - JVM descriptors: "I", "J", "Z", "Ljava/lang/String;"
     */
    fun resolveType(typeName: String, classLoader: ClassLoader): Class<*> {
        // Check primitive types first
        PRIMITIVE_TYPE_MAP[typeName]?.let { return it }

        // Check primitive array types
        PRIMITIVE_ARRAY_TYPE_MAP[typeName]?.let { return it }

        // JVM single-char descriptors
        JVM_DESCRIPTOR_MAP[typeName]?.let { return it }

        // JVM object descriptor: "Ljava/lang/String;"
        if (typeName.startsWith("L") && typeName.endsWith(";")) {
            val className = typeName.substring(1, typeName.length - 1).replace('/', '.')
            return Class.forName(className, false, classLoader)
        }

        // JVM array descriptor: "[I", "[Ljava/lang/String;"
        if (typeName.startsWith("[")) {
            return Class.forName(typeName.replace('/', '.'), false, classLoader)
        }

        // Object array: "java.lang.String[]"
        if (typeName.endsWith("[]")) {
            val componentName = typeName.removeSuffix("[]")
            val componentClass = resolveType(componentName, classLoader)
            return java.lang.reflect.Array.newInstance(componentClass, 0).javaClass
        }

        // Fully qualified class name
        return Class.forName(typeName, false, classLoader)
    }

    /**
     * Resolve a method by name and parameter types.
     *
     * @param targetClass the class containing the method
     * @param methodName the method name
     * @param paramTypes resolved parameter Class objects
     * @return the resolved Method
     * @throws NoSuchMethodException if no matching method is found
     */
    fun resolveMethod(
        targetClass: Class<*>,
        methodName: String,
        paramTypes: Array<Class<*>>,
    ): Method {
        // Try exact match first
        try {
            return targetClass.getDeclaredMethod(methodName, *paramTypes)
        } catch (_: NoSuchMethodException) {
            // Fall through to fuzzy matching
        }

        // Try superclass chain
        try {
            return targetClass.getMethod(methodName, *paramTypes)
        } catch (_: NoSuchMethodException) {
            // Fall through to fuzzy matching
        }

        // Fuzzy match: find methods with same name and compatible parameter count
        val candidates = targetClass.declaredMethods.filter {
            it.name == methodName && it.parameterTypes.size == paramTypes.size
        }

        if (candidates.isEmpty()) {
            throw NoSuchMethodException(
                "${targetClass.name}.$methodName(${paramTypes.joinToString(",") { it.name }})"
            )
        }

        // Try assignability matching (handles subtype relationships)
        for (candidate in candidates) {
            if (isAssignableMatch(candidate.parameterTypes, paramTypes)) {
                return candidate
            }
        }

        // If only one candidate with matching param count, use it
        if (candidates.size == 1) {
            return candidates[0]
        }

        throw NoSuchMethodException(
            "${targetClass.name}.$methodName(${paramTypes.joinToString(",") { it.name }}) " +
            "— ${candidates.size} candidates but none matched exactly"
        )
    }

    /**
     * Resolve a constructor by parameter types.
     */
    fun resolveConstructor(
        targetClass: Class<*>,
        paramTypes: Array<Class<*>>,
    ): Constructor<*> {
        try {
            return targetClass.getDeclaredConstructor(*paramTypes)
        } catch (_: NoSuchMethodException) {
            // Try fuzzy match
        }

        val candidates = targetClass.declaredConstructors.filter {
            it.parameterTypes.size == paramTypes.size
        }

        for (candidate in candidates) {
            if (isAssignableMatch(candidate.parameterTypes, paramTypes)) {
                return candidate
            }
        }

        if (candidates.size == 1) {
            return candidates[0]
        }

        throw NoSuchMethodException(
            "${targetClass.name}.<init>(${paramTypes.joinToString(",") { it.name }})"
        )
    }

    /**
     * Check if declared parameter types are assignable from the specified types.
     * Handles primitive/wrapper boxing relationships.
     */
    private fun isAssignableMatch(
        declared: Array<Class<*>>,
        specified: Array<Class<*>>,
    ): Boolean {
        if (declared.size != specified.size) return false
        for (i in declared.indices) {
            if (!isTypeCompatible(declared[i], specified[i])) return false
        }
        return true
    }

    /**
     * Check if two types are compatible (considering boxing/unboxing).
     */
    private fun isTypeCompatible(declared: Class<*>, specified: Class<*>): Boolean {
        if (declared == specified) return true
        if (declared.isAssignableFrom(specified)) return true

        // Check primitive ↔ wrapper compatibility
        val declaredPrimitive = WRAPPER_TO_PRIMITIVE[declared] ?: declared
        val specifiedPrimitive = WRAPPER_TO_PRIMITIVE[specified] ?: specified
        return declaredPrimitive == specifiedPrimitive
    }

    // Primitive type name → Class mapping
    private val PRIMITIVE_TYPE_MAP = mapOf(
        "int" to Int::class.java,
        "long" to Long::class.java,
        "boolean" to Boolean::class.java,
        "byte" to Byte::class.java,
        "char" to Char::class.java,
        "short" to Short::class.java,
        "float" to Float::class.java,
        "double" to Double::class.java,
        "void" to Void.TYPE,
    )

    // Primitive array type name → Class mapping
    private val PRIMITIVE_ARRAY_TYPE_MAP = mapOf(
        "int[]" to IntArray::class.java,
        "long[]" to LongArray::class.java,
        "boolean[]" to BooleanArray::class.java,
        "byte[]" to ByteArray::class.java,
        "char[]" to CharArray::class.java,
        "short[]" to ShortArray::class.java,
        "float[]" to FloatArray::class.java,
        "double[]" to DoubleArray::class.java,
    )

    // JVM single-character type descriptors
    private val JVM_DESCRIPTOR_MAP = mapOf(
        "I" to Int::class.java,
        "J" to Long::class.java,
        "Z" to Boolean::class.java,
        "B" to Byte::class.java,
        "C" to Char::class.java,
        "S" to Short::class.java,
        "F" to Float::class.java,
        "D" to Double::class.java,
        "V" to Void.TYPE,
    )

    // Wrapper class → primitive class mapping
    private val WRAPPER_TO_PRIMITIVE = mapOf(
        java.lang.Integer::class.java to Int::class.java,
        java.lang.Long::class.java to Long::class.java,
        java.lang.Boolean::class.java to Boolean::class.java,
        java.lang.Byte::class.java to Byte::class.java,
        java.lang.Character::class.java to Char::class.java,
        java.lang.Short::class.java to Short::class.java,
        java.lang.Float::class.java to Float::class.java,
        java.lang.Double::class.java to Double::class.java,
    )
}
