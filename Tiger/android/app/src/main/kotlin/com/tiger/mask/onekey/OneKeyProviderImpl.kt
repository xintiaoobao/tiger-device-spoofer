package com.tiger.mask.onekey

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.util.Log
import com.tiger.mask.config.MmkvConfigStore
import com.tiger.mask.native.RustBridge
import java.security.MessageDigest

/**
 * ContentProvider implementing the OneKey new device identity engine API.
 *
 * Authority: com.tiger.mask.onekey
 * Process: :boot (shared with ConfigProvider and OAID service)
 *
 * Supported methods via [call]:
 * - "generate" — Invoke Rust core fingerprint generation, return fingerprint JSON as byte array
 * - "apply"    — Apply a profile (store in MMKV, increment version, notify hook instances)
 *
 * Security model:
 * - Verifies caller's package signing certificate SHA-256 against the known Tiger APK hash
 * - Rejects calls from unauthorized packages to prevent external profile manipulation
 *
 * Communication flow:
 * 1. Flutter UI → MethodChannel → OneKeyProviderImpl.call("generate")
 * 2. OneKeyProviderImpl → RustBridge.generateFingerprint() → DeviceDB selection + correlated ID generation
 * 3. Flutter UI → MethodChannel → OneKeyProviderImpl.call("apply", profile bytes)
 * 4. OneKeyProviderImpl → MmkvConfigStore.setActiveProfile() → incrementProfileVersion()
 * 5. OneKeyProviderImpl → ContentResolver.notifyChange() → Xposed modules hot-reload
 *
 * Requirements: 2.7, 2.8, 2.9
 */
class OneKeyProviderImpl : ContentProvider() {

    companion object {
        private const val TAG = "Tiger.OneKeyProviderImpl"

        /** ContentProvider authority — matches manifest declaration */
        const val AUTHORITY = "com.tiger.mask.onekey"

        /** Method names */
        const val METHOD_GENERATE = "generate"
        const val METHOD_APPLY = "apply"

        /** Bundle keys for generate request */
        const val KEY_CONSTRAINTS = "constraints"
        const val KEY_MODEL = "model"

        /** Bundle keys for apply request */
        const val KEY_PROFILE = "profile"
        const val KEY_SEED = "seed"

        /** Bundle keys for response */
        const val KEY_SUCCESS = "success"
        const val KEY_ERROR = "error"
        const val KEY_FINGERPRINT = "fingerprint"

        /** URI for profile change notifications (observed by Xposed modules) */
        private val PROFILE_NOTIFY_URI: Uri =
            Uri.parse("content://com.tiger.mask.config/profile")

        /**
         * SHA-256 hash of the Tiger APK signing certificate.
         * Used to verify that only the Tiger app (or its components running
         * in other processes) can invoke generate/apply operations.
         *
         * Must be updated when the signing key changes.
         */
        internal const val TIGER_CERT_SHA256 =
            "placeholder_sha256_hash_of_tiger_signing_certificate"
    }

    override fun onCreate(): Boolean {
        Log.i(TAG, "OneKeyProviderImpl initialized (authority=$AUTHORITY)")
        return true
    }

    // ========================================================================
    // ContentProvider.call() — Main Entry Point
    // ========================================================================

    /**
     * Handle method calls for fingerprint generation and profile application.
     *
     * @param method "generate" or "apply"
     * @param arg optional string argument (unused currently, reserved for future use)
     * @param extras Bundle containing method-specific parameters
     * @return Bundle with operation result, or error bundle if caller is unauthorized
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        // Security: verify caller signature before processing any request
        if (!verifyCallerSignature()) {
            Log.w(
                TAG,
                "Rejected call from unauthorized caller (UID=${Binder.getCallingUid()}, method=$method)"
            )
            return errorBundle("Caller signature verification failed. Only Tiger app is authorized.")
        }

        return when (method) {
            METHOD_GENERATE -> handleGenerate(arg, extras)
            METHOD_APPLY -> handleApply(arg, extras)
            else -> {
                Log.w(TAG, "Unknown method: $method")
                errorBundle("Unknown method: $method. Supported: generate, apply")
            }
        }
    }

    // ========================================================================
    // Method Handlers
    // ========================================================================

    /**
     * Handle "generate" — invoke Rust core to generate a complete device fingerprint.
     *
     * Accepts optional constraints in extras:
     * - "model": Specific device model to target (e.g., "SM-S918B")
     * - "constraints": Full JSON constraints string (brand, sdk_int, etc.)
     *
     * Returns a Bundle containing:
     * - "fingerprint": byte array of the generated fingerprint JSON
     * - "success": true
     *
     * On failure:
     * - "success": false
     * - "error": description of what went wrong
     *
     * Requirements: 2.7, 2.8
     */
    private fun handleGenerate(arg: String?, extras: Bundle?): Bundle {
        return try {
            // Build constraints JSON from extras
            val constraintsJson = buildConstraintsJson(arg, extras)

            Log.d(TAG, "Generating fingerprint with constraints: $constraintsJson")

            // Invoke Rust core fingerprint generation
            val fingerprintJson = RustBridge.generateFingerprint(constraintsJson)

            if (fingerprintJson.isNullOrEmpty()) {
                return errorBundle("Rust core returned empty fingerprint")
            }

            val fingerprintBytes = fingerprintJson.toByteArray(Charsets.UTF_8)

            Log.i(TAG, "Fingerprint generated successfully (${fingerprintBytes.size} bytes)")

            Bundle().apply {
                putByteArray(KEY_FINGERPRINT, fingerprintBytes)
                putBoolean(KEY_SUCCESS, true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fingerprint generation failed", e)
            errorBundle("Generation failed: ${e.message}")
        }
    }

    /**
     * Handle "apply" — store the profile in MMKV, increment version, notify hooks.
     *
     * Expects in extras:
     * - "profile": byte array of the profile JSON to apply
     * - "seed": (optional) byte array of the cryptographic seed for deterministic ID derivation.
     *           If not provided, a seed is derived from the profile content via HMAC.
     *
     * On success:
     * 1. Stores profile JSON in MmkvConfigStore
     * 2. Increments profile version (signals Xposed modules to refresh)
     * 3. Notifies ContentResolver observers (triggers hot-reload in hook instances)
     *
     * Requirements: 2.7, 2.9
     */
    private fun handleApply(arg: String?, extras: Bundle?): Bundle {
        if (extras == null) {
            return errorBundle("Extras bundle is required for 'apply' method")
        }

        val profileBytes = extras.getByteArray(KEY_PROFILE)
        if (profileBytes == null || profileBytes.isEmpty()) {
            return errorBundle("Missing or empty 'profile' byte array in extras")
        }

        return try {
            val profileJson = String(profileBytes, Charsets.UTF_8)

            // Get or derive the seed
            val seed = extras.getByteArray(KEY_SEED) ?: deriveSeedFromProfile(profileBytes)

            Log.d(TAG, "Applying profile (${profileBytes.size} bytes, seed=${seed.size} bytes)")

            // Store in MMKV (atomically updates profile + seed + increments version)
            MmkvConfigStore.setActiveProfile(profileJson, seed)

            // Notify all ContentObservers (Xposed hook instances) to hot-reload
            notifyProfileChanged()

            Log.i(TAG, "Profile applied successfully, version=${MmkvConfigStore.getProfileVersion()}")

            Bundle().apply {
                putBoolean(KEY_SUCCESS, true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Profile apply failed", e)
            errorBundle("Apply failed: ${e.message}")
        }
    }

    // ========================================================================
    // Internal Helpers
    // ========================================================================

    /**
     * Build a constraints JSON string from the method arguments and extras.
     *
     * Priority:
     * 1. If extras contains "constraints" key → use as-is (full JSON)
     * 2. If extras contains "model" key → wrap in {"model":"<value>"}
     * 3. If arg is non-null → treat as model name → {"model":"<arg>"}
     * 4. Otherwise → empty constraints "{}" (fully random generation)
     */
    private fun buildConstraintsJson(arg: String?, extras: Bundle?): String {
        // Full constraints JSON takes priority
        val fullConstraints = extras?.getString(KEY_CONSTRAINTS)
        if (!fullConstraints.isNullOrBlank()) {
            return fullConstraints
        }

        // Model-only constraint from extras
        val model = extras?.getString(KEY_MODEL)
        if (!model.isNullOrBlank()) {
            return """{"model":"$model"}"""
        }

        // Model from arg parameter
        if (!arg.isNullOrBlank()) {
            return """{"model":"$arg"}"""
        }

        // No constraints — fully random generation from DeviceDB
        return "{}"
    }

    /**
     * Derive a cryptographic seed from profile content when no explicit seed is provided.
     * Uses HMAC-SHA256 with a fixed domain separation key to produce a deterministic
     * 32-byte seed from the profile bytes.
     */
    private fun deriveSeedFromProfile(profileBytes: ByteArray): ByteArray {
        val domainKey = "tiger:onekey:seed:v1".toByteArray(Charsets.UTF_8)
        return RustBridge.hmacSha256WithKey(domainKey, profileBytes)
    }

    /**
     * Notify all hook instances that the active profile has changed.
     *
     * Uses two mechanisms for maximum reliability:
     * 1. MMKV profile version increment (already done in setActiveProfile)
     *    — Xposed modules poll this on each hook invocation
     * 2. ContentResolver.notifyChange on the config profile URI
     *    — Xposed modules with registered ContentObservers get immediate callback
     */
    private fun notifyProfileChanged() {
        val ctx = context ?: run {
            Log.w(TAG, "Context unavailable, cannot send ContentResolver notification")
            return
        }

        ctx.contentResolver.notifyChange(PROFILE_NOTIFY_URI, null)
        Log.d(TAG, "ContentResolver notification sent for profile change")
    }

    /**
     * Create an error response Bundle.
     */
    private fun errorBundle(message: String): Bundle = Bundle().apply {
        putBoolean(KEY_SUCCESS, false)
        putString(KEY_ERROR, message)
    }

    // ========================================================================
    // Security: Caller Signature Verification
    // ========================================================================

    /**
     * Verify that the calling process is signed with the Tiger APK certificate.
     *
     * Verification logic:
     * 1. If caller UID matches our own UID → allow (same app, different process)
     * 2. Otherwise, resolve caller's package(s) and check signing certificate SHA-256
     *
     * This prevents external apps from invoking generate/apply to manipulate
     * the device identity without authorization.
     *
     * @return true if the caller is authorized (Tiger app or same-signed package)
     */
    internal fun verifyCallerSignature(): Boolean {
        val callingUid = Binder.getCallingUid()

        // Fast path: same UID means same app (e.g., main process calling :boot process provider)
        if (callingUid == android.os.Process.myUid()) {
            return true
        }

        val ctx = context ?: return false

        return try {
            val pm = ctx.packageManager
            val packages = pm.getPackagesForUid(callingUid) ?: return false

            for (packageName in packages) {
                val certHash = getPackageCertSha256(ctx, packageName)
                if (certHash != null && certHash.equals(TIGER_CERT_SHA256, ignoreCase = true)) {
                    return true
                }
            }

            Log.d(TAG, "Caller UID $callingUid failed signature verification")
            false
        } catch (e: Exception) {
            Log.e(TAG, "Error during caller signature verification", e)
            false
        }
    }

    /**
     * Compute the SHA-256 hash of a package's signing certificate.
     *
     * Uses PackageManager.GET_SIGNATURES (deprecated but widely compatible)
     * to retrieve the first signing certificate and compute its SHA-256 digest.
     *
     * @param context application context
     * @param packageName the package to inspect
     * @return lowercase hex-encoded SHA-256 hash, or null on failure
     */
    @Suppress("DEPRECATION")
    private fun getPackageCertSha256(context: Context, packageName: String): String? {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(
                packageName,
                PackageManager.GET_SIGNATURES
            )
            val signatures = packageInfo.signatures
            if (signatures.isNullOrEmpty()) return null

            val certBytes = signatures[0].toByteArray()
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(certBytes)
            hash.joinToString("") { "%02x".format(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to get cert hash for $packageName: ${e.message}")
            null
        }
    }

    // ========================================================================
    // ContentProvider required overrides (stubs — not used for this provider)
    // ========================================================================

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
