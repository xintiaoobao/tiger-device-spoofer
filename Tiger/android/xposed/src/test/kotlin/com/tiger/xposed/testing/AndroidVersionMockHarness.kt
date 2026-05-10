package com.tiger.xposed.testing

import de.robv.android.xposed.XposedHelpers
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic

/**
 * Test harness that simulates different Android versions / classloader
 * states by controlling what `XposedHelpers.findClass(...)` returns for
 * specific fully-qualified class names.
 *
 * Used by tiger-panda-parity integration tests that exercise
 * cross-version behavior — e.g. Android 11 (only `SubscriptionController`
 * is present) vs Android 13+ (only `SubscriptionManagerService` +
 * `ISubscriptionManagerServiceWrapper` are present).
 *
 * Validates tasks.md §22.1.
 *
 * Usage:
 * ```
 * val harness = AndroidVersionMockHarness()
 * harness.setClassPresent("com.android.internal.telephony.SubscriptionController")
 * harness.setClassAbsent("com.android.internal.telephony.subscription.SubscriptionManagerService")
 * harness.install()  // begins mockking XposedHelpers.findClass
 *
 * try {
 *     // run SubscriptionTripleHook.install(...) with mocked classloader
 * } finally {
 *     harness.uninstall()
 * }
 * ```
 */
class AndroidVersionMockHarness {
    private val presentClasses: MutableMap<String, Class<*>> = mutableMapOf()
    private val absentClasses: MutableSet<String> = mutableSetOf()
    private var installed: Boolean = false

    /**
     * Declare that [fqn] should resolve to [clazz] (or `Any::class.java`
     * if no specific class is provided).
     */
    fun setClassPresent(fqn: String, clazz: Class<*> = Any::class.java) {
        presentClasses[fqn] = clazz
        absentClasses.remove(fqn)
    }

    /**
     * Declare that [fqn] should throw `XposedHelpers.ClassNotFoundError`
     * when looked up.
     */
    fun setClassAbsent(fqn: String) {
        absentClasses.add(fqn)
        presentClasses.remove(fqn)
    }

    /**
     * Activate the mock — subsequent `XposedHelpers.findClass(fqn, cl)`
     * calls will be routed through the declared present/absent tables.
     *
     * Throws if called twice without an intervening [uninstall].
     */
    fun install() {
        check(!installed) { "AndroidVersionMockHarness already installed" }
        mockkStatic(XposedHelpers::class)
        every { XposedHelpers.findClass(any(), any()) } answers {
            val fqn = firstArg<String>()
            when {
                fqn in absentClasses ->
                    throw XposedHelpers.ClassNotFoundError("mocked absent: $fqn", null)
                fqn in presentClasses ->
                    presentClasses[fqn]!!
                else ->
                    throw XposedHelpers.ClassNotFoundError("mocked unknown: $fqn", null)
            }
        }
        installed = true
    }

    /**
     * Restore the real `XposedHelpers.findClass` implementation. Safe to
     * call from a `@AfterTest` / `finally` block.
     */
    fun uninstall() {
        if (!installed) return
        unmockkStatic(XposedHelpers::class)
        installed = false
    }
}
