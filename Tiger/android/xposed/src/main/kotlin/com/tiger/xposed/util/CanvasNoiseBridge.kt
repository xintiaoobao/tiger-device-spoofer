package com.tiger.xposed.util

/**
 * Proxy bridge in the Xposed module for calling the Tiger_App's
 * RustBridge.canvasApplyNoise (Req 6 AC 10).
 *
 * Since Xposed modules and Tiger_App live in different classloaders,
 * direct access is not possible. Task 11.x (WebViewShieldHook) will
 * use this bridge to invoke the Rust noise function.
 *
 * For now this object is a placeholder — Task 11.1/11.2 will wire
 * the actual cross-process call (likely via reflection or a static
 * service lookup at runtime).
 */
object CanvasNoiseBridge {
    /**
     * Apply Canvas noise. This is a placeholder implementation that throws
     * UnsatisfiedLinkError by default — Task 11.x will replace with real
     * bridging via reflection onto com.tiger.mask.native.RustBridge.
     */
    fun apply(seed: Long, pixels: ByteArray): ByteArray {
        throw UnsatisfiedLinkError("CanvasNoiseBridge not yet wired — Task 11.x pending")
    }
}
