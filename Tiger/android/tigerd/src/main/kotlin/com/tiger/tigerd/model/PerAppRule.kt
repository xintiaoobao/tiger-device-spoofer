package com.tiger.tigerd.model

import kotlinx.serialization.Serializable

/**
 * Per-application spoofing rules.
 * Allows independent control of each spoofing category per target app.
 * Field-level overrides take precedence over profile-global defaults.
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
    val localeOverrideJson: String = "",    // Per-app locale override
    val deviceOverrideJson: String = "",    // Field-level device overrides
    val isWhitelisted: Boolean = false,     // If true, no hooks applied at all
)

@Serializable
enum class BiometricMode {
    OFF,
    PASS,
    FAIL,
}
