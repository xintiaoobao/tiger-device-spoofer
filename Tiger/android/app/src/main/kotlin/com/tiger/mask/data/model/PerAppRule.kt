package com.tiger.mask.data.model

import kotlinx.serialization.Serializable

/**
 * Per-application spoofing rules allowing field-level overrides
 * and category-level enable/disable for each target app.
 */
@Serializable
data class PerAppRule(
    val packageName: String,
    val deviceEnabled: Boolean = true,
    val simEnabled: Boolean = true,
    val locationEnabled: Boolean = true,
    val appHideEnabled: Boolean = true,
    val webviewEnabled: Boolean = true,
    val batteryEnabled: Boolean = true,
    val cpuEnabled: Boolean = true,
    val memoryEnabled: Boolean = true,
    val storageEnabled: Boolean = true,
    val cameraEnabled: Boolean = true,
    val bluetoothEnabled: Boolean = true,
    val biometricBypass: BiometricMode = BiometricMode.OFF,
    val localeOverrideJson: String = "",    // Locale override as JSON
    val deviceOverrideJson: String = "",    // Field-level device overrides as JSON
)

@Serializable
enum class BiometricMode {
    OFF,
    PASS,
    FAIL
}
