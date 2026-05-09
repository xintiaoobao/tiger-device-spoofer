package com.tiger.xposed.hooks

import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.tiger.xposed.bridge.ConfigBridge

/**
 * Hardware peripheral spoofing hooks — Camera, Bluetooth, NFC, Audio.
 *
 * This hook module covers all hardware enumeration surfaces that target apps
 * can use to fingerprint the device via peripheral hardware info:
 *
 * 1. **Camera** — CameraManager.getCameraIdList(), getCameraCharacteristics()
 *    → return spoofed camera specs (sensor size, focal length, aperture, max resolution)
 *
 * 2. **Bluetooth** — BluetoothAdapter.getBondedDevices(), startLeScan(), startScan(),
 *    getName(), getAddress(), getState(), isEnabled()
 *    → return spoofed BT devices and adapter info
 *
 * 3. **NFC** — NfcAdapter.isEnabled(), isSecureNfcEnabled(), getDefaultAdapter()
 *    → return spoofed NFC state per Profile
 *
 * 4. **Audio** — AudioManager.getProperty(PROPERTY_OUTPUT_SAMPLE_RATE) and other
 *    audio hardware properties → return values consistent with spoofed device model
 *
 * All spoofed values come from the active Profile via [ConfigBridge.ConfigPayload].
 *
 * Requirements: 19.1, 19.2, 19.3, 19.4, 19.5
 */
object HardwareMaskHook {

    private const val TAG = "Tiger.HardwareMask"

    /**
     * Install all hardware peripheral hooks for the target package.
     *
     * Delegates to four sub-installers, each handling a specific hardware category.
     * Each sub-installer is independent and failure-isolated — if one fails,
     * the others still install successfully.
     *
     * @param lpparam the loaded package parameters from Xposed framework
     * @param config the active profile configuration containing all spoof values
     */
    fun install(lpparam: XC_LoadPackage.LoadPackageParam, config: ConfigBridge.ConfigPayload) {
        // Sub-installer 1: Camera hooks
        try {
            CameraMaskHook.install(lpparam, config)
        } catch (e: Throwable) {
            logError("Camera sub-installer failed", e)
        }

        // Sub-installer 2: Bluetooth hooks
        try {
            BluetoothMaskHook.install(lpparam, config)
        } catch (e: Throwable) {
            logError("Bluetooth sub-installer failed", e)
        }

        // Sub-installer 3: NFC hooks
        try {
            NfcMaskHook.install(lpparam, config)
        } catch (e: Throwable) {
            logError("NFC sub-installer failed", e)
        }

        // Sub-installer 4: Audio hooks
        try {
            AudioMaskHook.install(lpparam, config)
        } catch (e: Throwable) {
            logError("Audio sub-installer failed", e)
        }

        log("install: All hardware hooks installed for ${lpparam.packageName}")
    }

    private fun log(message: String) {
        XposedBridge.log("[$TAG] $message")
    }

    private fun logError(message: String, e: Throwable) {
        XposedBridge.log("[$TAG] ERROR: $message: ${e.message}")
        XposedBridge.log(e)
    }
}
