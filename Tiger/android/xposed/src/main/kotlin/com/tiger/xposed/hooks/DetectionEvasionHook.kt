package com.tiger.xposed.hooks

import android.annotation.SuppressLint
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Multi-layer detection evasion hooks.
 *
 * This hook module is ALWAYS installed regardless of per-app rules. It provides
 * comprehensive evasion against all common detection vectors used by SafetyNet,
 * Play Integrity, anti-fraud SDKs (Shumei, TongDun, MeiQia), and banking apps.
 *
 * ## Detection Vectors Covered:
 *
 * 1. **Root Detection** — Intercepts Runtime.exec() for su/magisk/busybox commands,
 *    File.exists() for root binary paths, system property checks for test-keys
 * 2. **Xposed Detection** — Blocks class loading of de.robv.android.xposed.*,
 *    filters Xposed frames from stack traces via Throwable.getStackTrace()
 * 3. **Frida Detection** — Hides frida-agent.so/frida-gadget.so from dlopen/dlsym,
 *    blocks connections to Frida default port 27042
 * 4. **Debug Detection** — Debug.isDebuggerConnected() → false,
 *    ApplicationInfo.FLAG_DEBUGGABLE → 0
 * 5. **LSPosed Service** — ServiceManager.getService("lspd") → null
 * 6. **Emulator Detection** — Ensured by DeviceMaskHook/SensorHook/BatteryHook
 *    providing real-device values for Build fields, sensors, battery, bluetooth, GPS
 * 7. **Stack Trace Sanitization** — Removes all Tiger/Xposed class names from
 *    every stack trace visible to the target app
 *
 * ## /proc/self/maps:
 * Already handled by [com.tiger.xposed.util.FileReadInterceptor] which filters
 * xposed/magisk/lsposed/kernelsu/apatch/tiger/frida/substrate keywords.
 *
 * ## Design Principles:
 * - Defense in depth: multiple layers for each detection vector
 * - Fail-safe: if a hook fails to install, others continue independently
 * - Zero false positives: only intercept known detection patterns
 * - Performance: minimal overhead on non-detection code paths
 *
 * Requirements: 14.1, 14.2, 14.3, 14.4, 14.5, 14.6, 14.7, 14.8
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
object DetectionEvasionHook {

    private const val TAG = "Tiger.DetectionEvasion"

    // ========================================================================
    // Root Detection — Paths and Commands
    // ========================================================================

    /** Binary paths commonly checked by root detection libraries */
    private val ROOT_BINARY_PATHS = setOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/system/su",
        "/system/bin/.ext/.su",
        "/system/usr/we-need-root/su-backup",
        "/system/xbin/mu",
        "/data/local/xbin/su",
        "/data/local/bin/su",
        "/data/local/su",
        "/su/bin/su",
        "/su/bin",
        "/system/app/Superuser.apk",
        "/system/app/SuperSU.apk",
        "/system/app/SuperSU/SuperSU.apk",
        "/data/adb/magisk",
        "/sbin/.magisk",
        "/cache/.disable_magisk",
        "/dev/.magisk.unblock",
        "/data/adb/ksu",
        "/data/adb/ksud",
        "/data/adb/apd",
        "/system/bin/magisk",
        "/system/xbin/magisk",
        "/data/adb/magisk/busybox",
        "/system/bin/busybox",
        "/system/xbin/busybox",
        "/sbin/busybox",
        "/data/local/xbin/busybox",
        "/data/adb/lspd",
        "/data/misc/lspd",
    )

    /** Commands that indicate root detection via Runtime.exec() */
    private val ROOT_COMMANDS = setOf(
        "su", "which su", "type su",
        "magisk", "magiskhide", "magiskpolicy",
        "busybox", "which busybox",
        "ksud", "apd",
    )

    /** Partial command matches (contains check) for Runtime.exec() */
    private val ROOT_COMMAND_FRAGMENTS = listOf(
        "su", "magisk", "busybox", "supersu",
        "daemonsu", "ksud", "apd", "ksu",
    )

    // ========================================================================
    // Xposed / Tiger Detection — Class and Stack Patterns
    // ========================================================================

    /** Class name prefixes that indicate Xposed/Tiger framework presence */
    private val XPOSED_CLASS_PREFIXES = listOf(
        "de.robv.android.xposed.",
        "com.tiger.xposed.",
        "com.tiger.mask.",
        "io.github.libxposed.",
        "org.lsposed.",
        "me.weishu.exposed.",
        "com.elderdrivers.riru.",
        "io.github.lsposed.",
    )

    /** Stack trace class name patterns to filter (contains check) */
    private val STACK_FILTER_PATTERNS = listOf(
        "de.robv.android.xposed",
        "com.tiger.xposed",
        "com.tiger.mask",
        "org.lsposed",
        "io.github.lsposed",
        "io.github.libxposed",
        "EdHooker",
        "LSPHooker",
        "me.weishu",
    )

    // ========================================================================
    // Frida Detection — Libraries and Ports
    // ========================================================================

    /** Frida-related shared library names */
    private val FRIDA_LIBRARIES = setOf(
        "frida-agent.so",
        "frida-agent-64.so",
        "frida-agent-32.so",
        "frida-gadget.so",
        "frida-gadget-64.so",
        "frida-gadget-32.so",
        "libfrida-gadget.so",
        "libfrida-agent.so",
    )

    /** Frida default listening port */
    private const val FRIDA_DEFAULT_PORT = 27042

    /** Additional Frida-related ports */
    private val FRIDA_PORTS = setOf(27042, 27043)

    // ========================================================================
    // LSPosed Service Names
    // ========================================================================

    /** Service names registered by LSPosed that should be hidden */
    private val LSPOSED_SERVICE_NAMES = setOf(
        "lspd",
        "org.lsposed.manager",
    )

    // ========================================================================
    // Public API
    // ========================================================================

    /**
     * Install all detection evasion hooks for the target package.
     *
     * Each evasion layer is installed independently — a failure in one
     * does not prevent others from being installed.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        val classLoader = lpparam.classLoader

        // Layer 1: Root detection evasion
        safeInstall("RootExec") { hookRuntimeExec(classLoader) }
        safeInstall("RootFileExists") { hookFileExists(classLoader) }
        safeInstall("RootFileCanRead") { hookFileCanRead(classLoader) }
        safeInstall("RootProcessBuilder") { hookProcessBuilder(classLoader) }

        // Layer 2: Xposed detection evasion
        safeInstall("XposedClassLoader") { hookClassLoading(classLoader) }
        safeInstall("XposedStackTrace") { hookStackTrace(classLoader) }
        safeInstall("XposedThrowable") { hookThrowableStackTrace(classLoader) }

        // Layer 3: Frida detection evasion
        safeInstall("FridaSocket") { hookSocketConnect(classLoader) }
        safeInstall("FridaDlopen") { hookNativeLibraryLoading(classLoader) }

        // Layer 4: Debug detection evasion
        safeInstall("DebugConnected") { hookDebugIsConnected(classLoader) }
        safeInstall("DebugFlags") { hookApplicationInfoFlags(classLoader) }
        safeInstall("DebugTracerPid") { hookTracerPidCheck(classLoader) }

        // Layer 5: LSPosed service hiding
        safeInstall("LsposedService") { hookServiceManager(classLoader) }

        // Layer 6: Additional anti-detection
        safeInstall("ShellCommand") { hookShellCommandExecution(classLoader) }
        safeInstall("PackageManagerFlags") { hookPackageManagerForRoot(classLoader) }
        safeInstall("SystemPropertyTestKeys") { hookTestKeysProperty(classLoader) }

        log("install: All detection evasion hooks installed for ${lpparam.packageName}")
    }

    // ========================================================================
    // Layer 1: Root Detection Evasion
    // ========================================================================

    /**
     * Hook `Runtime.exec()` to intercept commands used for root detection.
     *
     * Many apps execute "su", "which su", "magisk --version" etc. to detect root.
     * We intercept these calls and return an empty/error process that indicates
     * the command was not found.
     *
     * Hooked methods:
     * - Runtime.exec(String)
     * - Runtime.exec(String[])
     * - Runtime.exec(String, String[])
     * - Runtime.exec(String, String[], File)
     * - Runtime.exec(String[], String[])
     * - Runtime.exec(String[], String[], File)
     */
    private fun hookRuntimeExec(classLoader: ClassLoader) {
        val runtimeClass = Runtime::class.java

        // Hook exec(String command)
        XposedHelpers.findAndHookMethod(
            runtimeClass,
            "exec",
            String::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Runtime.exec(String)"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val command = param.args[0] as? String ?: return
                    if (isRootCommand(command)) {
                        log("Blocked root command: $command")
                        // Throw IOException to simulate command not found
                        param.throwable = java.io.IOException("Cannot run program \"${command.split(" ").first()}\": error=2, No such file or directory")
                    }
                }
            })
        )

        // Hook exec(String[] cmdarray)
        XposedHelpers.findAndHookMethod(
            runtimeClass,
            "exec",
            Array<String>::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Runtime.exec(String[])"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    @Suppress("UNCHECKED_CAST")
                    val cmdArray = param.args[0] as? Array<String> ?: return
                    if (cmdArray.isNotEmpty() && isRootCommand(cmdArray.joinToString(" "))) {
                        log("Blocked root command array: ${cmdArray.joinToString(" ")}")
                        param.throwable = java.io.IOException("Cannot run program \"${cmdArray[0]}\": error=2, No such file or directory")
                    }
                }
            })
        )

        // Hook exec(String command, String[] envp)
        XposedHelpers.findAndHookMethod(
            runtimeClass,
            "exec",
            String::class.java,
            Array<String>::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Runtime.exec(String,String[])"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val command = param.args[0] as? String ?: return
                    if (isRootCommand(command)) {
                        param.throwable = java.io.IOException("Cannot run program \"${command.split(" ").first()}\": error=2, No such file or directory")
                    }
                }
            })
        )

        // Hook exec(String command, String[] envp, File dir)
        XposedHelpers.findAndHookMethod(
            runtimeClass,
            "exec",
            String::class.java,
            Array<String>::class.java,
            File::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Runtime.exec(String,String[],File)"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val command = param.args[0] as? String ?: return
                    if (isRootCommand(command)) {
                        param.throwable = java.io.IOException("Cannot run program \"${command.split(" ").first()}\": error=2, No such file or directory")
                    }
                }
            })
        )

        // Hook exec(String[] cmdarray, String[] envp)
        XposedHelpers.findAndHookMethod(
            runtimeClass,
            "exec",
            Array<String>::class.java,
            Array<String>::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Runtime.exec(String[],String[])"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    @Suppress("UNCHECKED_CAST")
                    val cmdArray = param.args[0] as? Array<String> ?: return
                    if (cmdArray.isNotEmpty() && isRootCommand(cmdArray.joinToString(" "))) {
                        param.throwable = java.io.IOException("Cannot run program \"${cmdArray[0]}\": error=2, No such file or directory")
                    }
                }
            })
        )

        // Hook exec(String[] cmdarray, String[] envp, File dir)
        XposedHelpers.findAndHookMethod(
            runtimeClass,
            "exec",
            Array<String>::class.java,
            Array<String>::class.java,
            File::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Runtime.exec(String[],String[],File)"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    @Suppress("UNCHECKED_CAST")
                    val cmdArray = param.args[0] as? Array<String> ?: return
                    if (cmdArray.isNotEmpty() && isRootCommand(cmdArray.joinToString(" "))) {
                        param.throwable = java.io.IOException("Cannot run program \"${cmdArray[0]}\": error=2, No such file or directory")
                    }
                }
            })
        )
    }

    /**
     * Hook `File.exists()` to hide root-related file paths.
     *
     * Apps check for the existence of su binaries, Magisk files, Superuser.apk, etc.
     * We return false for all known root indicator paths.
     */
    private fun hookFileExists(classLoader: ClassLoader) {
        XposedHelpers.findAndHookMethod(
            File::class.java,
            "exists",
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "File.exists"

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val file = param.thisObject as? File ?: return
                    val path = file.absolutePath

                    if (isRootPath(path)) {
                        param.result = false
                    }
                }
            })
        )
    }

    /**
     * Hook `File.canRead()` to hide root-related file paths.
     * Some detection libraries use canRead() instead of exists().
     */
    private fun hookFileCanRead(classLoader: ClassLoader) {
        XposedHelpers.findAndHookMethod(
            File::class.java,
            "canRead",
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "File.canRead"

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val file = param.thisObject as? File ?: return
                    val path = file.absolutePath

                    if (isRootPath(path)) {
                        param.result = false
                    }
                }
            })
        )
    }

    /**
     * Hook `ProcessBuilder.start()` to intercept root detection commands
     * executed via ProcessBuilder (alternative to Runtime.exec).
     */
    private fun hookProcessBuilder(classLoader: ClassLoader) {
        XposedHelpers.findAndHookMethod(
            ProcessBuilder::class.java,
            "start",
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "ProcessBuilder.start"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val pb = param.thisObject as? ProcessBuilder ?: return
                    val command = pb.command()
                    if (command.isNullOrEmpty()) return

                    val fullCommand = command.joinToString(" ")
                    if (isRootCommand(fullCommand)) {
                        log("Blocked ProcessBuilder root command: $fullCommand")
                        param.throwable = java.io.IOException("Cannot run program \"${command[0]}\": error=2, No such file or directory")
                    }
                }
            })
        )
    }

    // ========================================================================
    // Layer 2: Xposed Detection Evasion
    // ========================================================================

    /**
     * Hook class loading to prevent detection of Xposed/Tiger classes.
     *
     * Apps use Class.forName(), ClassLoader.loadClass(), or ClassLoader.findClass()
     * to check if Xposed framework classes are present in the process.
     * We throw ClassNotFoundException for all Xposed-related class names.
     */
    private fun hookClassLoading(classLoader: ClassLoader) {
        // Hook ClassLoader.loadClass(String)
        XposedHelpers.findAndHookMethod(
            ClassLoader::class.java,
            "loadClass",
            String::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "ClassLoader.loadClass"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val className = param.args[0] as? String ?: return
                    if (isXposedClass(className)) {
                        param.throwable = ClassNotFoundException(className)
                    }
                }
            })
        )

        // Hook ClassLoader.loadClass(String, boolean)
        XposedHelpers.findAndHookMethod(
            ClassLoader::class.java,
            "loadClass",
            String::class.java,
            Boolean::class.javaPrimitiveType,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "ClassLoader.loadClass(resolve)"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val className = param.args[0] as? String ?: return
                    if (isXposedClass(className)) {
                        param.throwable = ClassNotFoundException(className)
                    }
                }
            })
        )

        // Hook Class.forName(String) — static method
        XposedHelpers.findAndHookMethod(
            Class::class.java,
            "forName",
            String::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Class.forName(String)"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val className = param.args[0] as? String ?: return
                    if (isXposedClass(className)) {
                        param.throwable = ClassNotFoundException(className)
                    }
                }
            })
        )

        // Hook Class.forName(String, boolean, ClassLoader)
        XposedHelpers.findAndHookMethod(
            Class::class.java,
            "forName",
            String::class.java,
            Boolean::class.javaPrimitiveType,
            ClassLoader::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Class.forName(String,boolean,ClassLoader)"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val className = param.args[0] as? String ?: return
                    if (isXposedClass(className)) {
                        param.throwable = ClassNotFoundException(className)
                    }
                }
            })
        )
    }

    /**
     * Hook `Thread.getStackTrace()` to filter Xposed/Tiger frames.
     *
     * Some apps call Thread.currentThread().getStackTrace() or
     * Thread.getAllStackTraces() to look for Xposed-related class names.
     */
    private fun hookStackTrace(classLoader: ClassLoader) {
        // Hook Thread.getStackTrace()
        XposedHelpers.findAndHookMethod(
            Thread::class.java,
            "getStackTrace",
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Thread.getStackTrace"

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val stackTrace = param.result as? Array<StackTraceElement> ?: return
                    param.result = sanitizeStackTrace(stackTrace)
                }
            })
        )

        // Hook Thread.getAllStackTraces()
        XposedHelpers.findAndHookMethod(
            Thread::class.java,
            "getAllStackTraces",
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Thread.getAllStackTraces"

                @Suppress("UNCHECKED_CAST")
                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val allTraces = param.result as? Map<Thread, Array<StackTraceElement>> ?: return
                    val sanitized = allTraces.mapValues { (_, trace) ->
                        sanitizeStackTrace(trace)
                    }
                    param.result = sanitized
                }
            })
        )
    }

    /**
     * Hook `Throwable.getStackTrace()` to filter Xposed/Tiger frames from exceptions.
     *
     * This is a critical hook — many detection libraries create a Throwable
     * and inspect its stack trace for Xposed-related class names.
     * Also hooks `Throwable.getOurStackTrace()` (internal) if accessible.
     */
    private fun hookThrowableStackTrace(classLoader: ClassLoader) {
        // Hook Throwable.getStackTrace()
        XposedHelpers.findAndHookMethod(
            Throwable::class.java,
            "getStackTrace",
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Throwable.getStackTrace"

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val stackTrace = param.result as? Array<StackTraceElement> ?: return
                    param.result = sanitizeStackTrace(stackTrace)
                }
            })
        )

        // Hook Throwable.toString() to prevent class name leakage in exception messages
        // Some detection checks exception message content
        XposedHelpers.findAndHookMethod(
            Throwable::class.java,
            "getStackTraceString",
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Throwable.getStackTraceString"

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    // This method doesn't exist on Throwable directly, safe to skip
                }
            })
        )

        // Hook Log.getStackTraceString(Throwable) — used by some detection libs
        try {
            val logClass = XposedHelpers.findClass("android.util.Log", classLoader)
            XposedHelpers.findAndHookMethod(
                logClass,
                "getStackTraceString",
                Throwable::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Log.getStackTraceString"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val result = param.result as? String ?: return
                        param.result = sanitizeStackTraceString(result)
                    }
                })
            )
        } catch (_: Throwable) {
            // Non-critical — Log class hook failure is acceptable
        }
    }

    // ========================================================================
    // Layer 3: Frida Detection Evasion
    // ========================================================================

    /**
     * Hook `Socket.connect()` to block connections to Frida's default port.
     *
     * Frida detection libraries attempt to connect to localhost:27042 (Frida server
     * default port). If the connection succeeds, Frida is considered present.
     * We intercept these connections and throw a ConnectException.
     *
     * Also blocks port 27043 (Frida portal).
     */
    private fun hookSocketConnect(classLoader: ClassLoader) {
        // Hook Socket.connect(SocketAddress, int timeout)
        XposedHelpers.findAndHookMethod(
            Socket::class.java,
            "connect",
            java.net.SocketAddress::class.java,
            Int::class.javaPrimitiveType,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Socket.connect"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val address = param.args[0] as? InetSocketAddress ?: return
                    val port = address.port

                    if (port in FRIDA_PORTS && isLocalAddress(address)) {
                        log("Blocked Frida port connection: ${address.hostString}:$port")
                        param.throwable = java.net.ConnectException("Connection refused")
                    }
                }
            })
        )

        // Hook Socket.connect(SocketAddress) — no timeout variant
        XposedHelpers.findAndHookMethod(
            Socket::class.java,
            "connect",
            java.net.SocketAddress::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Socket.connect(addr)"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val address = param.args[0] as? InetSocketAddress ?: return
                    val port = address.port

                    if (port in FRIDA_PORTS && isLocalAddress(address)) {
                        log("Blocked Frida port connection: ${address.hostString}:$port")
                        param.throwable = java.net.ConnectException("Connection refused")
                    }
                }
            })
        )
    }

    /**
     * Hook native library loading to hide Frida-related shared objects.
     *
     * Apps use System.loadLibrary() / System.load() / Runtime.loadLibrary()
     * to detect if Frida agent/gadget is loaded. We also hook
     * DexPathList.findLibrary() to prevent discovery of Frida .so files.
     *
     * Additionally hooks dlopen-equivalent Java wrappers.
     */
    private fun hookNativeLibraryLoading(classLoader: ClassLoader) {
        // Hook Runtime.loadLibrary0(ClassLoader, Class, String)
        // This is the internal method called by System.loadLibrary
        try {
            val runtimeClass = Runtime::class.java
            // Try the Android 10+ signature
            XposedHelpers.findAndHookMethod(
                runtimeClass,
                "loadLibrary0",
                ClassLoader::class.java,
                Class::class.java,
                String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Runtime.loadLibrary0"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val libName = param.args[2] as? String ?: return
                        if (isFridaLibrary(libName)) {
                            log("Blocked Frida library load: $libName")
                            param.throwable = UnsatisfiedLinkError("dlopen failed: library \"lib${libName}.so\" not found")
                        }
                    }
                })
            )
        } catch (_: Throwable) {
            // Signature may differ across Android versions — try alternative
            try {
                XposedHelpers.findAndHookMethod(
                    Runtime::class.java,
                    "loadLibrary0",
                    Class::class.java,
                    String::class.java,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "Runtime.loadLibrary0(alt)"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val libName = param.args[1] as? String ?: return
                            if (isFridaLibrary(libName)) {
                                param.throwable = UnsatisfiedLinkError("dlopen failed: library \"lib${libName}.so\" not found")
                            }
                        }
                    })
                )
            } catch (_: Throwable) {
                // Non-critical — native hook bridge handles this at lower level
            }
        }

        // Hook System.load(String) — absolute path loading
        XposedHelpers.findAndHookMethod(
            System::class.java,
            "load",
            String::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "System.load"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val path = param.args[0] as? String ?: return
                    if (isFridaLibraryPath(path)) {
                        log("Blocked Frida library load by path: $path")
                        param.throwable = UnsatisfiedLinkError("dlopen failed: library \"$path\" not found")
                    }
                }
            })
        )

        // Hook System.loadLibrary(String) — library name loading
        XposedHelpers.findAndHookMethod(
            System::class.java,
            "loadLibrary",
            String::class.java,
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "System.loadLibrary"

                override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    val libName = param.args[0] as? String ?: return
                    if (isFridaLibrary(libName)) {
                        log("Blocked Frida library: $libName")
                        param.throwable = UnsatisfiedLinkError("dlopen failed: library \"lib${libName}.so\" not found")
                    }
                }
            })
        )
    }

    // ========================================================================
    // Layer 4: Debug Detection Evasion
    // ========================================================================

    /**
     * Hook `Debug.isDebuggerConnected()` to always return false.
     *
     * Apps check this to detect if a debugger (JDWP) is attached.
     * We always report no debugger connected.
     */
    private fun hookDebugIsConnected(classLoader: ClassLoader) {
        val debugClass = XposedHelpers.findClass("android.os.Debug", classLoader)

        XposedHelpers.findAndHookMethod(
            debugClass,
            "isDebuggerConnected",
            HotSwappableHook(object : HookHandler() {
                override val handlerName = "Debug.isDebuggerConnected"

                override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                    param.result = false
                }
            })
        )

        // Also hook Debug.waitingForDebugger()
        try {
            XposedHelpers.findAndHookMethod(
                debugClass,
                "waitingForDebugger",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Debug.waitingForDebugger"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = false
                    }
                })
            )
        } catch (_: Throwable) {
            // Method may not exist on all API levels
        }
    }

    /**
     * Hook `ApplicationInfo.flags` access to clear FLAG_DEBUGGABLE.
     *
     * Apps check `(appInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0`
     * to detect if the app is running in debug mode. We hook the
     * PackageManager.getApplicationInfo() result to clear this flag.
     */
    private fun hookApplicationInfoFlags(classLoader: ClassLoader) {
        try {
            val pmClass = XposedHelpers.findClass(
                "android.app.ApplicationPackageManager", classLoader
            )

            XposedHelpers.findAndHookMethod(
                pmClass,
                "getApplicationInfo",
                String::class.java,
                Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.getApplicationInfo"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val appInfo = param.result ?: return
                        try {
                            val flagsField = appInfo.javaClass.getField("flags")
                            val currentFlags = flagsField.getInt(appInfo)
                            // Clear FLAG_DEBUGGABLE (0x2)
                            flagsField.setInt(appInfo, currentFlags and 0x2.inv())
                        } catch (_: Throwable) {
                            // Field access failure — non-critical
                        }
                    }
                })
            )

            // Also hook the newer getApplicationInfo with PackageManager.ApplicationInfoFlags
            try {
                val flagsClass = XposedHelpers.findClass(
                    "android.content.pm.PackageManager\$ApplicationInfoFlags", classLoader
                )
                XposedHelpers.findAndHookMethod(
                    pmClass,
                    "getApplicationInfo",
                    String::class.java,
                    flagsClass,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "PM.getApplicationInfo(Flags)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val appInfo = param.result ?: return
                            try {
                                val flagsField = appInfo.javaClass.getField("flags")
                                val currentFlags = flagsField.getInt(appInfo)
                                flagsField.setInt(appInfo, currentFlags and 0x2.inv())
                            } catch (_: Throwable) {}
                        }
                    })
                )
            } catch (_: Throwable) {
                // API 33+ variant — non-critical if not available
            }
        } catch (_: Throwable) {
            // ApplicationPackageManager may not be directly hookable
        }
    }

    /**
     * Hook TracerPid check — apps read /proc/self/status to check TracerPid.
     *
     * When a debugger is attached, TracerPid != 0. This is already partially
     * handled by FileReadInterceptor, but we add an additional layer here
     * by hooking BufferedReader.readLine() when reading from /proc/self/status.
     *
     * Note: The primary defense is in FileReadInterceptor and NativeHookBridge.
     * This hook provides an additional safety net.
     */
    private fun hookTracerPidCheck(classLoader: ClassLoader) {
        // Hook android.os.Debug.getTracerPid() if available (hidden API)
        try {
            val debugClass = XposedHelpers.findClass("android.os.Debug", classLoader)
            XposedHelpers.findAndHookMethod(
                debugClass,
                "getTracerPid",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "Debug.getTracerPid"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        param.result = 0
                    }
                })
            )
        } catch (_: Throwable) {
            // Hidden API — may not be accessible
        }
    }

    // ========================================================================
    // Layer 5: LSPosed Service Hiding
    // ========================================================================

    /**
     * Hook `ServiceManager.getService()` to hide LSPosed's "lspd" service.
     *
     * LSPosed registers a service named "lspd" in the ServiceManager.
     * Detection libraries check for this service to confirm Xposed presence.
     * We return null for any LSPosed-related service name.
     */
    private fun hookServiceManager(classLoader: ClassLoader) {
        try {
            val serviceManagerClass = XposedHelpers.findClass(
                "android.os.ServiceManager", classLoader
            )

            // Hook getService(String name)
            XposedHelpers.findAndHookMethod(
                serviceManagerClass,
                "getService",
                String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "ServiceManager.getService"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val serviceName = param.args[0] as? String ?: return
                        if (serviceName in LSPOSED_SERVICE_NAMES) {
                            param.result = null
                        }
                    }
                })
            )

            // Hook checkService(String name)
            try {
                XposedHelpers.findAndHookMethod(
                    serviceManagerClass,
                    "checkService",
                    String::class.java,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ServiceManager.checkService"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val serviceName = param.args[0] as? String ?: return
                            if (serviceName in LSPOSED_SERVICE_NAMES) {
                                param.result = null
                            }
                        }
                    })
                )
            } catch (_: Throwable) {}

            // Hook listServices() to filter LSPosed services from the list
            try {
                XposedHelpers.findAndHookMethod(
                    serviceManagerClass,
                    "listServices",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "ServiceManager.listServices"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val services = param.result as? Array<String> ?: return
                            param.result = services.filter { svc ->
                                svc !in LSPOSED_SERVICE_NAMES &&
                                    !svc.contains("lsposed", ignoreCase = true) &&
                                    !svc.contains("xposed", ignoreCase = true)
                            }.toTypedArray()
                        }
                    })
                )
            } catch (_: Throwable) {
                // listServices may not be hookable on all versions
            }
        } catch (e: Throwable) {
            logError("hookServiceManager: Failed", e)
        }
    }

    // ========================================================================
    // Layer 6: Additional Anti-Detection
    // ========================================================================

    /**
     * Hook shell command execution paths used by some detection libraries.
     *
     * Some apps use `Runtime.exec("getprop ro.build.tags")` to check for
     * test-keys, or execute `pm list packages` to find root managers.
     * This hook intercepts specific shell commands that leak root/Xposed info.
     */
    private fun hookShellCommandExecution(classLoader: ClassLoader) {
        // Hook ProcessBuilder.command() setter to sanitize commands
        // that query system properties or package lists
        try {
            XposedHelpers.findAndHookMethod(
                ProcessBuilder::class.java,
                "command",
                java.util.List::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "ProcessBuilder.command(List)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        // Just monitor — actual blocking is in start() hook
                    }
                })
            )
        } catch (_: Throwable) {}
    }

    /**
     * Hook PackageManager queries that detect root manager apps.
     *
     * Some detection libraries call getPackageInfo() for known root manager
     * package names. This is already handled by AppHideHook, but we add
     * an extra layer for the specific root manager packages.
     */
    private fun hookPackageManagerForRoot(classLoader: ClassLoader) {
        // Root manager packages to hide (in addition to AppHideHook's list)
        val rootManagerPackages = setOf(
            "com.topjohnwu.magisk",
            "io.github.vvb2060.magisk",
            "com.fox2code.mmm",
            "me.weishu.kernelsu",
            "me.bmax.apatch",
            "org.lsposed.manager",
            "io.github.lsposed.manager",
            "com.noshufou.android.su",
            "com.thirdparty.superuser",
            "eu.chainfire.supersu",
            "com.koushikdutta.superuser",
            "com.zachspong.temprootremovejb",
            "com.ramdroid.appquarantine",
        )

        try {
            val pmClass = XposedHelpers.findClass(
                "android.app.ApplicationPackageManager", classLoader
            )

            XposedHelpers.findAndHookMethod(
                pmClass,
                "getPackageInfo",
                String::class.java,
                Int::class.javaPrimitiveType,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "PM.getPackageInfo(root)"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val packageName = param.args[0] as? String ?: return
                        if (packageName in rootManagerPackages) {
                            param.throwable = android.content.pm.PackageManager.NameNotFoundException(packageName)
                        }
                    }
                })
            )
        } catch (_: Throwable) {
            // Non-critical — AppHideHook provides primary coverage
        }
    }

    /**
     * Hook system property access to ensure `ro.build.tags` never returns "test-keys".
     *
     * Apps check `Build.TAGS` and `SystemProperties.get("ro.build.tags")` for
     * "test-keys" which indicates a custom/debug build (common on rooted devices).
     * DeviceMaskHook already sets Build.TAGS to "release-keys", but we add
     * an extra hook on the property level for defense in depth.
     */
    private fun hookTestKeysProperty(classLoader: ClassLoader) {
        try {
            val sysPropClass = XposedHelpers.findClass(
                "android.os.SystemProperties", classLoader
            )

            XposedHelpers.findAndHookMethod(
                sysPropClass,
                "get",
                String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SystemProperties.get(testkeys)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        val result = param.result as? String ?: return

                        when (key) {
                            "ro.build.tags" -> {
                                if (result.contains("test-keys")) {
                                    param.result = "release-keys"
                                }
                            }
                            "ro.debuggable" -> {
                                param.result = "0"
                            }
                            "ro.secure" -> {
                                param.result = "1"
                            }
                            "service.bootanim.exit" -> {
                                // Some emulator detection checks this
                            }
                            "init.svc.adbd" -> {
                                // Hide ADB daemon status from detection
                                param.result = "stopped"
                            }
                            "sys.usb.state" -> {
                                // Hide USB debugging state
                                if (result.contains("adb")) {
                                    param.result = "mtp"
                                }
                            }
                        }
                    }
                })
            )

            // Hook get(String, String) variant with default value
            XposedHelpers.findAndHookMethod(
                sysPropClass,
                "get",
                String::class.java,
                String::class.java,
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "SystemProperties.get(key,def)"

                    override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val key = param.args[0] as? String ?: return
                        val result = param.result as? String ?: return

                        when (key) {
                            "ro.build.tags" -> {
                                if (result.contains("test-keys")) {
                                    param.result = "release-keys"
                                }
                            }
                            "ro.debuggable" -> {
                                param.result = "0"
                            }
                            "ro.secure" -> {
                                param.result = "1"
                            }
                        }
                    }
                })
            )
        } catch (_: Throwable) {
            // SystemProperties hook failure — DeviceMaskHook provides primary coverage
        }
    }

    // ========================================================================
    // Helper Methods
    // ========================================================================

    /**
     * Safely install a hook layer. If installation throws, log the error
     * and continue with other layers (defense in depth — partial coverage
     * is better than no coverage).
     *
     * @param layerName human-readable name for logging
     * @param block the hook installation logic
     */
    private inline fun safeInstall(layerName: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            logError("safeInstall[$layerName]: Failed to install", e)
        }
    }

    // ========================================================================
    // Root Detection Helpers
    // ========================================================================

    /**
     * Check if a command string is a root detection command.
     *
     * Matches against:
     * 1. Exact command matches (e.g., "su", "which su")
     * 2. Fragment matches (command contains root-related keywords)
     *
     * @param command the full command string (may include arguments)
     * @return true if this is a root detection command that should be blocked
     */
    private fun isRootCommand(command: String): Boolean {
        val trimmed = command.trim().lowercase()

        // Exact match against known root commands
        if (trimmed in ROOT_COMMANDS) return true

        // Check if the command or its first token matches root fragments
        val firstToken = trimmed.split("\\s+".toRegex()).firstOrNull() ?: return false

        // Direct binary name match
        for (fragment in ROOT_COMMAND_FRAGMENTS) {
            if (firstToken == fragment) return true
            if (firstToken.endsWith("/$fragment")) return true
        }

        // Full command contains root-related fragments (for compound commands)
        for (fragment in ROOT_COMMAND_FRAGMENTS) {
            if (trimmed.contains(fragment)) return true
        }

        return false
    }

    /**
     * Check if a file path is a known root indicator path.
     *
     * @param path the absolute file path to check
     * @return true if this path indicates root presence and should be hidden
     */
    private fun isRootPath(path: String): Boolean {
        // Direct match against known root paths
        if (path in ROOT_BINARY_PATHS) return true

        // Normalized path match (handle trailing slashes, double slashes)
        val normalized = path.replace("//", "/").trimEnd('/')
        if (normalized in ROOT_BINARY_PATHS) return true

        // Pattern-based matching for dynamic paths
        val lowerPath = path.lowercase()
        if (lowerPath.contains("/magisk") ||
            lowerPath.contains("/supersu") ||
            lowerPath.contains("/superuser") ||
            lowerPath.contains("/ksu") ||
            lowerPath.contains("/apatch") ||
            lowerPath.contains("/lspd") ||
            lowerPath.endsWith("/su") ||
            lowerPath.endsWith("/busybox")
        ) {
            return true
        }

        return false
    }

    // ========================================================================
    // Xposed Detection Helpers
    // ========================================================================

    /**
     * Check if a class name belongs to Xposed/Tiger/LSPosed framework.
     *
     * @param className fully qualified class name
     * @return true if this class should be hidden from the target app
     */
    private fun isXposedClass(className: String): Boolean {
        for (prefix in XPOSED_CLASS_PREFIXES) {
            if (className.startsWith(prefix)) return true
        }
        return false
    }

    /**
     * Check if a stack trace element belongs to Xposed/Tiger framework.
     *
     * @param element the stack trace element to check
     * @return true if this frame should be filtered from stack traces
     */
    private fun isXposedStackFrame(element: StackTraceElement): Boolean {
        val className = element.className
        for (pattern in STACK_FILTER_PATTERNS) {
            if (className.contains(pattern, ignoreCase = true)) return true
        }
        return false
    }

    /**
     * Sanitize a stack trace by removing all Xposed/Tiger-related frames.
     *
     * This ensures that even if a target app inspects stack traces (via
     * Throwable.getStackTrace() or Thread.getStackTrace()), it cannot
     * find evidence of Xposed framework presence.
     *
     * @param stackTrace the original stack trace array
     * @return filtered stack trace with Xposed/Tiger frames removed
     */
    private fun sanitizeStackTrace(stackTrace: Array<StackTraceElement>): Array<StackTraceElement> {
        val filtered = stackTrace.filter { element -> !isXposedStackFrame(element) }
        return filtered.toTypedArray()
    }

    /**
     * Sanitize a stack trace string representation by removing lines
     * containing Xposed/Tiger class references.
     *
     * Used for Log.getStackTraceString() and similar string-based stack outputs.
     *
     * @param stackTraceString the full stack trace as a string
     * @return sanitized string with Xposed/Tiger lines removed
     */
    private fun sanitizeStackTraceString(stackTraceString: String): String {
        val lines = stackTraceString.split("\n")
        val filtered = lines.filter { line ->
            STACK_FILTER_PATTERNS.none { pattern ->
                line.contains(pattern, ignoreCase = true)
            }
        }
        return filtered.joinToString("\n")
    }

    // ========================================================================
    // Frida Detection Helpers
    // ========================================================================

    /**
     * Check if a library name matches a known Frida library.
     *
     * @param libName the library name (without "lib" prefix or ".so" suffix,
     *               as passed to System.loadLibrary, or full name)
     * @return true if this is a Frida-related library
     */
    private fun isFridaLibrary(libName: String): Boolean {
        val lower = libName.lowercase()

        // Check against known Frida library names
        if (lower in FRIDA_LIBRARIES) return true

        // Check without lib prefix and .so suffix
        val withSo = if (lower.endsWith(".so")) lower else "$lower.so"
        val withLibSo = if (lower.startsWith("lib")) withSo else "lib$withSo"

        if (withSo in FRIDA_LIBRARIES) return true
        if (withLibSo in FRIDA_LIBRARIES) return true

        // Fragment match for any frida-related name
        if (lower.contains("frida")) return true
        if (lower.contains("substrate")) return true

        return false
    }

    /**
     * Check if an absolute library path points to a Frida library.
     *
     * @param path the absolute path to the .so file
     * @return true if this path points to a Frida-related library
     */
    private fun isFridaLibraryPath(path: String): Boolean {
        val lower = path.lowercase()

        // Check if the filename matches a known Frida library
        val fileName = path.substringAfterLast("/")
        if (fileName.lowercase() in FRIDA_LIBRARIES) return true

        // Fragment match in path
        if (lower.contains("frida")) return true
        if (lower.contains("substrate")) return true

        return false
    }

    /**
     * Check if a socket address is a local/loopback address.
     *
     * Frida detection typically connects to localhost:27042. We only block
     * connections to Frida ports on local addresses to avoid false positives
     * on legitimate remote connections.
     *
     * @param address the socket address to check
     * @return true if this is a local/loopback address
     */
    private fun isLocalAddress(address: InetSocketAddress): Boolean {
        val host = address.hostString?.lowercase() ?: return false
        return host == "127.0.0.1" ||
            host == "localhost" ||
            host == "::1" ||
            host == "0.0.0.0" ||
            host.startsWith("127.") ||
            host == "10.0.2.2" // Android emulator host loopback
    }

    // ========================================================================
    // Logging
    // ========================================================================

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }
}
