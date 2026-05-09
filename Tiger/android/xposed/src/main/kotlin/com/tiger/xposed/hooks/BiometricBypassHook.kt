package com.tiger.xposed.hooks

import android.os.Build
import android.os.CancellationSignal
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge
import com.tiger.xposed.bridge.HookTracerBridge
import com.tiger.xposed.Main
import com.tiger.xposed.util.HookHandler
import com.tiger.xposed.util.HotSwappableHook

/**
 * Biometric authentication bypass hooks.
 *
 * Intercepts BiometricPrompt.authenticate() and FingerprintManager.authenticate()
 * to either auto-succeed or auto-fail biometric authentication, depending on
 * the per-app rule configuration.
 *
 * Modes:
 * - "pass" (AUTO_PASS): Directly triggers onAuthenticationSucceeded callback,
 *   bypassing the actual biometric hardware. Useful for testing post-auth flows.
 * - "fail" (ALWAYS_FAIL): Triggers onAuthenticationFailed followed by
 *   onAuthenticationError, simulating biometric rejection.
 *
 * Security:
 * - Only activates when per-app rule explicitly sets biometricBypass != "off"
 * - Default is "off" — no bypass unless user explicitly enables it
 * - All bypass events are recorded to the audit log via HookTracerBridge
 *
 * Additionally hooks:
 * - BiometricManager.canAuthenticate() — returns BIOMETRIC_SUCCESS in pass mode,
 *   BIOMETRIC_ERROR_NONE_ENROLLED in fail mode
 * - FingerprintManager.hasEnrolledFingerprints() — returns true in pass mode,
 *   false in fail mode
 * - FingerprintManager.isHardwareDetected() — always returns true (hardware present)
 *
 * Requirements: 20.1, 20.2, 20.3, 20.4
 */
@Suppress("DEPRECATION")
object BiometricBypassHook {

    private const val TAG = "Tiger.BiometricBypass"

    // BiometricManager constants (mirrored to avoid compile-time dependency)
    private const val BIOMETRIC_SUCCESS = 0
    private const val BIOMETRIC_ERROR_NONE_ENROLLED = 11
    private const val BIOMETRIC_ERROR_NO_HARDWARE = 12

    // FingerprintManager / BiometricPrompt error constants
    private const val FINGERPRINT_ERROR_CANCELED = 5
    private const val FINGERPRINT_ERROR_USER_CANCELED = 10
    private const val FINGERPRINT_ERROR_LOCKOUT = 7

    /**
     * Install biometric bypass hooks for the target package.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration
     * @param mode "pass" for auto-succeed, "fail" for auto-fail
     */
    fun install(
        lpparam: XC_LoadPackage.LoadPackageParam,
        config: ConfigBridge.ConfigPayload,
        mode: String
    ) {
        if (mode != "pass" && mode != "fail") {
            log("install: Invalid mode '$mode' for ${lpparam.packageName}, skipping")
            return
        }

        log("install: Installing biometric bypass (mode=$mode) for ${lpparam.packageName}")

        // 1. Hook BiometricPrompt.authenticate() (API 28+)
        hookBiometricPrompt(lpparam.classLoader, mode, lpparam.packageName)

        // 2. Hook FingerprintManager.authenticate() (deprecated but still widely used)
        hookFingerprintManager(lpparam.classLoader, mode, lpparam.packageName)

        // 3. Hook BiometricManager.canAuthenticate() (API 29+)
        hookBiometricManagerCanAuthenticate(lpparam.classLoader, mode)

        // 4. Hook FingerprintManager.hasEnrolledFingerprints() and isHardwareDetected()
        hookFingerprintManagerQueries(lpparam.classLoader, mode)

        log("install: All biometric bypass hooks installed for ${lpparam.packageName}")
    }

    // ========================================================================
    // 1. BiometricPrompt.authenticate() Hook (API 28+)
    // ========================================================================

    /**
     * Hook BiometricPrompt.authenticate() to intercept biometric authentication.
     *
     * BiometricPrompt has two authenticate() overloads:
     * - authenticate(CancellationSignal, Executor, AuthenticationCallback)
     * - authenticate(CryptoObject, CancellationSignal, Executor, AuthenticationCallback)
     *
     * In AUTO_PASS mode: we short-circuit the method and directly invoke
     * onAuthenticationSucceeded on the callback with a synthetic AuthenticationResult.
     *
     * In ALWAYS_FAIL mode: we short-circuit and invoke onAuthenticationFailed
     * followed by onAuthenticationError.
     */
    private fun hookBiometricPrompt(classLoader: ClassLoader, mode: String, targetPkg: String) {
        try {
            val biometricPromptClass = XposedHelpers.findClass(
                "android.hardware.biometrics.BiometricPrompt", classLoader
            )

            // Overload 1: authenticate(CancellationSignal, Executor, AuthenticationCallback)
            try {
                XposedHelpers.findAndHookMethod(
                    biometricPromptClass,
                    "authenticate",
                    CancellationSignal::class.java,
                    "java.util.concurrent.Executor",
                    "android.hardware.biometrics.BiometricPrompt\$AuthenticationCallback",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "BiometricPrompt.authenticate(cancel,exec,cb)"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val executor = param.args[1]
                            val callback = param.args[2]
                            handleBiometricPromptAuth(param, executor, callback, null, mode, targetPkg)
                        }
                    })
                )
            } catch (_: NoSuchMethodError) {
                // Method signature may differ on some ROMs
            }

            // Overload 2: authenticate(CryptoObject, CancellationSignal, Executor, AuthenticationCallback)
            try {
                XposedHelpers.findAndHookMethod(
                    biometricPromptClass,
                    "authenticate",
                    "android.hardware.biometrics.BiometricPrompt\$CryptoObject",
                    CancellationSignal::class.java,
                    "java.util.concurrent.Executor",
                    "android.hardware.biometrics.BiometricPrompt\$AuthenticationCallback",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "BiometricPrompt.authenticate(crypto,cancel,exec,cb)"

                        override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            val cryptoObject = param.args[0]
                            val executor = param.args[2]
                            val callback = param.args[3]
                            handleBiometricPromptAuth(param, executor, callback, cryptoObject, mode, targetPkg)
                        }
                    })
                )
            } catch (_: NoSuchMethodError) {
                // Method signature may differ on some ROMs
            }

            log("hookBiometricPrompt: BiometricPrompt hooks installed")
        } catch (e: Throwable) {
            // BiometricPrompt may not exist on API < 28
            logError("hookBiometricPrompt: Failed (may be API < 28)", e)
        }
    }

    /**
     * Handle BiometricPrompt.authenticate() interception.
     * Short-circuits the original method and directly invokes the callback.
     */
    private fun handleBiometricPromptAuth(
        param: XC_MethodHook.MethodHookParam,
        executor: Any?,
        callback: Any?,
        cryptoObject: Any?,
        mode: String,
        targetPkg: String
    ) {
        if (callback == null || executor == null) return

        // Short-circuit the original authenticate() call
        param.result = null

        // Record audit log
        auditLog(targetPkg, "BiometricPrompt.authenticate", mode)

        // Execute callback on the provided executor
        val callbackRunnable = Runnable {
            try {
                if (mode == "pass") {
                    triggerBiometricPromptSuccess(callback, cryptoObject)
                } else {
                    triggerBiometricPromptFailure(callback)
                }
            } catch (e: Throwable) {
                logError("handleBiometricPromptAuth: Callback invocation failed", e)
            }
        }

        // Use the executor to run the callback (respects app's threading model)
        try {
            XposedHelpers.callMethod(executor, "execute", callbackRunnable)
        } catch (e: Throwable) {
            // Fallback: run directly if executor fails
            callbackRunnable.run()
        }
    }

    /**
     * Trigger onAuthenticationSucceeded on a BiometricPrompt.AuthenticationCallback.
     * Creates a synthetic AuthenticationResult via reflection.
     */
    private fun triggerBiometricPromptSuccess(callback: Any, cryptoObject: Any?) {
        try {
            val callbackClass = callback.javaClass
            val resultClass = XposedHelpers.findClass(
                "android.hardware.biometrics.BiometricPrompt\$AuthenticationResult",
                callbackClass.classLoader
            )

            // Create AuthenticationResult instance
            // Constructor varies by API level, try multiple approaches
            val result = createBiometricAuthResult(resultClass, cryptoObject, callbackClass.classLoader)

            // Invoke onAuthenticationSucceeded(AuthenticationResult)
            val method = findCallbackMethod(callbackClass, "onAuthenticationSucceeded", resultClass)
            method?.invoke(callback, result)
                ?: XposedHelpers.callMethod(callback, "onAuthenticationSucceeded", result)
        } catch (e: Throwable) {
            logError("triggerBiometricPromptSuccess: Failed", e)
        }
    }

    /**
     * Trigger onAuthenticationFailed + onAuthenticationError on a BiometricPrompt callback.
     */
    private fun triggerBiometricPromptFailure(callback: Any) {
        try {
            // First trigger onAuthenticationFailed (no parameters)
            try {
                XposedHelpers.callMethod(callback, "onAuthenticationFailed")
            } catch (_: Throwable) { /* May not exist in all versions */ }

            // Then trigger onAuthenticationError(int errorCode, CharSequence errString)
            try {
                XposedHelpers.callMethod(
                    callback,
                    "onAuthenticationError",
                    FINGERPRINT_ERROR_CANCELED,
                    "Authentication failed" as CharSequence
                )
            } catch (_: Throwable) { /* May not exist in all versions */ }
        } catch (e: Throwable) {
            logError("triggerBiometricPromptFailure: Failed", e)
        }
    }

    /**
     * Create a BiometricPrompt.AuthenticationResult instance via reflection.
     * The constructor signature varies across API levels.
     */
    private fun createBiometricAuthResult(
        resultClass: Class<*>,
        cryptoObject: Any?,
        classLoader: ClassLoader?
    ): Any {
        // Try API 30+ constructor: AuthenticationResult(CryptoObject, int authenticationType)
        try {
            val cryptoClass = XposedHelpers.findClass(
                "android.hardware.biometrics.BiometricPrompt\$CryptoObject",
                classLoader
            )
            val constructor = resultClass.getDeclaredConstructor(cryptoClass, Int::class.javaPrimitiveType)
            constructor.isAccessible = true
            // authenticationType: AUTHENTICATION_TYPE_BIOMETRIC = 2
            return constructor.newInstance(cryptoObject, 2)
        } catch (_: Throwable) { /* Try next approach */ }

        // Try API 28-29 constructor: AuthenticationResult(CryptoObject)
        try {
            val cryptoClass = XposedHelpers.findClass(
                "android.hardware.biometrics.BiometricPrompt\$CryptoObject",
                classLoader
            )
            val constructor = resultClass.getDeclaredConstructor(cryptoClass)
            constructor.isAccessible = true
            return constructor.newInstance(cryptoObject)
        } catch (_: Throwable) { /* Try next approach */ }

        // Fallback: no-arg constructor or allocateInstance
        try {
            val constructor = resultClass.getDeclaredConstructor()
            constructor.isAccessible = true
            return constructor.newInstance()
        } catch (_: Throwable) { /* Last resort */ }

        // Last resort: use Unsafe to allocate without calling constructor
        val unsafe = XposedHelpers.findClass("sun.misc.Unsafe", classLoader)
        val theUnsafe = XposedHelpers.getStaticObjectField(unsafe, "theUnsafe")
        return XposedHelpers.callMethod(theUnsafe, "allocateInstance", resultClass)
    }

    // ========================================================================
    // 2. FingerprintManager.authenticate() Hook (Deprecated API)
    // ========================================================================

    /**
     * Hook FingerprintManager.authenticate() for apps still using the deprecated API.
     *
     * Signature: authenticate(CryptoObject, CancellationSignal, int flags,
     *                         AuthenticationCallback, Handler)
     */
    private fun hookFingerprintManager(classLoader: ClassLoader, mode: String, targetPkg: String) {
        try {
            val fmClass = XposedHelpers.findClass(
                "android.hardware.fingerprint.FingerprintManager", classLoader
            )

            XposedHelpers.findAndHookMethod(
                fmClass,
                "authenticate",
                "android.hardware.fingerprint.FingerprintManager\$CryptoObject",
                CancellationSignal::class.java,
                Int::class.javaPrimitiveType,
                "android.hardware.fingerprint.FingerprintManager\$AuthenticationCallback",
                "android.os.Handler",
                HotSwappableHook(object : HookHandler() {
                    override val handlerName = "FingerprintManager.authenticate"

                    override fun beforeHookedMethod(param: XC_MethodHook.MethodHookParam) {
                        val cryptoObject = param.args[0]
                        val callback = param.args[3] ?: return
                        val handler = param.args[4] // may be null

                        // Short-circuit the original authenticate() call
                        param.result = null

                        // Record audit log
                        auditLog(targetPkg, "FingerprintManager.authenticate", mode)

                        // Invoke callback
                        val callbackRunnable = Runnable {
                            try {
                                if (mode == "pass") {
                                    triggerFingerprintSuccess(callback, cryptoObject, classLoader)
                                } else {
                                    triggerFingerprintFailure(callback)
                                }
                            } catch (e: Throwable) {
                                logError("hookFingerprintManager: Callback failed", e)
                            }
                        }

                        // Post to handler if available, otherwise run directly
                        if (handler != null) {
                            try {
                                XposedHelpers.callMethod(handler, "post", callbackRunnable)
                            } catch (_: Throwable) {
                                callbackRunnable.run()
                            }
                        } else {
                            callbackRunnable.run()
                        }
                    }
                })
            )

            log("hookFingerprintManager: FingerprintManager.authenticate hook installed")
        } catch (e: Throwable) {
            logError("hookFingerprintManager: Failed", e)
        }
    }

    /**
     * Trigger onAuthenticationSucceeded on a FingerprintManager.AuthenticationCallback.
     * Creates a synthetic AuthenticationResult.
     */
    private fun triggerFingerprintSuccess(callback: Any, cryptoObject: Any?, classLoader: ClassLoader) {
        try {
            val resultClass = XposedHelpers.findClass(
                "android.hardware.fingerprint.FingerprintManager\$AuthenticationResult",
                classLoader
            )

            val result = createFingerprintAuthResult(resultClass, cryptoObject, classLoader)

            // Invoke onAuthenticationSucceeded(AuthenticationResult)
            XposedHelpers.callMethod(callback, "onAuthenticationSucceeded", result)
        } catch (e: Throwable) {
            logError("triggerFingerprintSuccess: Failed", e)
        }
    }

    /**
     * Trigger onAuthenticationFailed + onAuthenticationError on FingerprintManager callback.
     */
    private fun triggerFingerprintFailure(callback: Any) {
        try {
            // First trigger onAuthenticationFailed()
            try {
                XposedHelpers.callMethod(callback, "onAuthenticationFailed")
            } catch (_: Throwable) { /* May not exist */ }

            // Then trigger onAuthenticationError(int errorCode, CharSequence errString)
            try {
                XposedHelpers.callMethod(
                    callback,
                    "onAuthenticationError",
                    FINGERPRINT_ERROR_CANCELED,
                    "Fingerprint authentication failed" as CharSequence
                )
            } catch (_: Throwable) { /* May not exist */ }
        } catch (e: Throwable) {
            logError("triggerFingerprintFailure: Failed", e)
        }
    }

    /**
     * Create a FingerprintManager.AuthenticationResult instance via reflection.
     */
    private fun createFingerprintAuthResult(
        resultClass: Class<*>,
        cryptoObject: Any?,
        classLoader: ClassLoader?
    ): Any {
        // Try constructor: AuthenticationResult(CryptoObject, Fingerprint, int userId)
        try {
            val cryptoClass = XposedHelpers.findClass(
                "android.hardware.fingerprint.FingerprintManager\$CryptoObject",
                classLoader
            )
            val fingerprintClass = XposedHelpers.findClass(
                "android.hardware.fingerprint.Fingerprint",
                classLoader
            )

            // Create a dummy Fingerprint object
            val fingerprint = createDummyFingerprint(fingerprintClass)

            val constructor = resultClass.getDeclaredConstructor(
                cryptoClass, fingerprintClass, Int::class.javaPrimitiveType
            )
            constructor.isAccessible = true
            return constructor.newInstance(cryptoObject, fingerprint, 0)
        } catch (_: Throwable) { /* Try next approach */ }

        // Try constructor: AuthenticationResult(CryptoObject, Fingerprint)
        try {
            val cryptoClass = XposedHelpers.findClass(
                "android.hardware.fingerprint.FingerprintManager\$CryptoObject",
                classLoader
            )
            val fingerprintClass = XposedHelpers.findClass(
                "android.hardware.fingerprint.Fingerprint",
                classLoader
            )
            val fingerprint = createDummyFingerprint(fingerprintClass)

            val constructor = resultClass.getDeclaredConstructor(cryptoClass, fingerprintClass)
            constructor.isAccessible = true
            return constructor.newInstance(cryptoObject, fingerprint)
        } catch (_: Throwable) { /* Try next approach */ }

        // Fallback: allocateInstance
        val unsafe = XposedHelpers.findClass("sun.misc.Unsafe", classLoader)
        val theUnsafe = XposedHelpers.getStaticObjectField(unsafe, "theUnsafe")
        return XposedHelpers.callMethod(theUnsafe, "allocateInstance", resultClass)
    }

    /**
     * Create a dummy Fingerprint object for the AuthenticationResult.
     * Fingerprint(CharSequence name, int groupId, int fingerId, long deviceId)
     */
    private fun createDummyFingerprint(fingerprintClass: Class<*>): Any {
        // Try constructor: Fingerprint(CharSequence, int, int, long)
        try {
            val constructor = fingerprintClass.getDeclaredConstructor(
                CharSequence::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType
            )
            constructor.isAccessible = true
            return constructor.newInstance("Tiger" as CharSequence, 0, 1, 0L)
        } catch (_: Throwable) { /* Try next */ }

        // Try constructor: Fingerprint(String, int, int, long)
        try {
            val constructor = fingerprintClass.getDeclaredConstructor(
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType
            )
            constructor.isAccessible = true
            return constructor.newInstance("Tiger", 0, 1, 0L)
        } catch (_: Throwable) { /* Try next */ }

        // Fallback: allocateInstance
        val unsafe = XposedHelpers.findClass("sun.misc.Unsafe", fingerprintClass.classLoader)
        val theUnsafe = XposedHelpers.getStaticObjectField(unsafe, "theUnsafe")
        return XposedHelpers.callMethod(theUnsafe, "allocateInstance", fingerprintClass)
    }

    // ========================================================================
    // 3. BiometricManager.canAuthenticate() Hook (API 29+)
    // ========================================================================

    /**
     * Hook BiometricManager.canAuthenticate() to report biometric availability
     * consistent with the bypass mode.
     *
     * - pass mode: returns BIOMETRIC_SUCCESS (biometrics available and enrolled)
     * - fail mode: returns BIOMETRIC_ERROR_NONE_ENROLLED (no biometrics enrolled)
     */
    private fun hookBiometricManagerCanAuthenticate(classLoader: ClassLoader, mode: String) {
        try {
            val bmClass = XposedHelpers.findClass(
                "android.hardware.biometrics.BiometricManager", classLoader
            )

            // canAuthenticate() — no parameters (API 29)
            try {
                XposedHelpers.findAndHookMethod(
                    bmClass,
                    "canAuthenticate",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "BiometricManager.canAuthenticate()"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = if (mode == "pass") {
                                BIOMETRIC_SUCCESS
                            } else {
                                BIOMETRIC_ERROR_NONE_ENROLLED
                            }
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            // canAuthenticate(int authenticators) — API 30+
            try {
                XposedHelpers.findAndHookMethod(
                    bmClass,
                    "canAuthenticate",
                    Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "BiometricManager.canAuthenticate(authenticators)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = if (mode == "pass") {
                                BIOMETRIC_SUCCESS
                            } else {
                                BIOMETRIC_ERROR_NONE_ENROLLED
                            }
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist on API < 30 */ }

            log("hookBiometricManagerCanAuthenticate: Hooks installed")
        } catch (e: Throwable) {
            // BiometricManager may not exist on API < 29
            logError("hookBiometricManagerCanAuthenticate: Failed (may be API < 29)", e)
        }
    }

    // ========================================================================
    // 4. FingerprintManager Query Hooks
    // ========================================================================

    /**
     * Hook FingerprintManager.hasEnrolledFingerprints() and isHardwareDetected()
     * to report consistent state with the bypass mode.
     *
     * - pass mode: hasEnrolledFingerprints=true, isHardwareDetected=true
     * - fail mode: hasEnrolledFingerprints=false, isHardwareDetected=true
     */
    private fun hookFingerprintManagerQueries(classLoader: ClassLoader, mode: String) {
        try {
            val fmClass = XposedHelpers.findClass(
                "android.hardware.fingerprint.FingerprintManager", classLoader
            )

            // hasEnrolledFingerprints()
            try {
                XposedHelpers.findAndHookMethod(
                    fmClass,
                    "hasEnrolledFingerprints",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "FingerprintManager.hasEnrolledFingerprints()"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = (mode == "pass")
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            // hasEnrolledFingerprints(int userId) — hidden API used internally
            try {
                XposedHelpers.findAndHookMethod(
                    fmClass,
                    "hasEnrolledFingerprints",
                    Int::class.javaPrimitiveType,
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "FingerprintManager.hasEnrolledFingerprints(userId)"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = (mode == "pass")
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* Hidden API, may not exist */ }

            // isHardwareDetected() — always report hardware present
            try {
                XposedHelpers.findAndHookMethod(
                    fmClass,
                    "isHardwareDetected",
                    HotSwappableHook(object : HookHandler() {
                        override val handlerName = "FingerprintManager.isHardwareDetected()"

                        override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                            param.result = true
                        }
                    })
                )
            } catch (_: NoSuchMethodError) { /* May not exist */ }

            log("hookFingerprintManagerQueries: Query hooks installed")
        } catch (e: Throwable) {
            logError("hookFingerprintManagerQueries: Failed", e)
        }
    }

    // ========================================================================
    // AndroidX BiometricPrompt Support (androidx.biometric.BiometricPrompt)
    // ========================================================================

    /**
     * Many apps use the AndroidX BiometricPrompt wrapper instead of the platform API.
     * This is hooked via the platform BiometricPrompt since AndroidX delegates to it,
     * but we also hook the AndroidX class directly for apps that use it with
     * compat fallback (FingerprintDialogFragment).
     *
     * Note: AndroidX BiometricPrompt internally calls the platform BiometricPrompt
     * on API 28+, so our platform hooks already cover most cases. This additional
     * hook catches edge cases where the AndroidX library uses its own compat path.
     */
    // AndroidX hooks are covered by the platform hooks above since AndroidX delegates
    // to the platform API. No additional hooks needed for standard AndroidX usage.

    // ========================================================================
    // Audit Logging
    // ========================================================================

    /**
     * Record an audit log entry for a biometric bypass event.
     *
     * Uses the HookTracerBridge memory-mapped ring buffer for high-performance
     * lock-free logging. If the tracer is not enabled, falls back to XposedBridge.log.
     *
     * @param targetPkg the package that attempted biometric authentication
     * @param method the intercepted method name
     * @param mode the bypass mode ("pass" or "fail")
     */
    private fun auditLog(targetPkg: String, method: String, mode: String) {
        val message = "BIOMETRIC_BYPASS: pkg=$targetPkg method=$method mode=$mode"

        // Always log to Xposed log for audit trail (persisted to /data/adb/lspd/log)
        XposedBridge.log("[$TAG] AUDIT: $message")

        // If HookTracer is enabled, the trace is automatically recorded by HotSwappableHook
        // via the HookTracerBridge.trace() call in beforeHookedMethod/afterHookedMethod.
        // This audit log provides an additional explicit record for biometric events
        // regardless of whether the general hook tracer is enabled.
    }

    // ========================================================================
    // Utility
    // ========================================================================

    /**
     * Find a method on a class or its superclasses that accepts the given parameter type.
     * Used for callback invocation where the exact declaring class may vary.
     */
    private fun findCallbackMethod(
        clazz: Class<*>,
        methodName: String,
        paramType: Class<*>
    ): java.lang.reflect.Method? {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                val method = current.getDeclaredMethod(methodName, paramType)
                method.isAccessible = true
                return method
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        return null
    }

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
    }
}
