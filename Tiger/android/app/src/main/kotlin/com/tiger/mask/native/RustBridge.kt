package com.tiger.mask.native

/**
 * JNI bridge to libtiger_core.so (Rust native library).
 *
 * Provides access to:
 * - Fingerprint generation & validation
 * - Cryptography (AES-256-GCM / SM4-GCM / HMAC)
 * - WASM Plugin engine (load / unload / hot-swap)
 * - NMEA sentence generation
 * - DeviceDB search & update
 */
object RustBridge {

    init {
        System.loadLibrary("tiger_core")
    }

    // ========================================================================
    // Fingerprint Generation (Requirements 2.10, 10.1, 10.3, 10.5)
    // ========================================================================

    /**
     * Generate a correlated device fingerprint from the DeviceDB.
     *
     * @param constraintsJson JSON string with generation constraints
     *   (e.g. {"brand":"Samsung","model":"SM-S918B","sdk_int":34})
     * @return JSON string containing the full correlated fingerprint
     */
    external fun generateFingerprint(constraintsJson: String): String

    /**
     * Validate a fingerprint profile for internal consistency and naturalness.
     *
     * @param profileJson JSON string of the profile to validate
     * @return JSON string with validation result:
     *   {"score":85,"suspicious_fields":["security_patch"]}
     */
    external fun validateFingerprint(profileJson: String): String

    // ========================================================================
    // Cryptography (Requirements 9.1, 9.3, 9.5)
    // ========================================================================

    /**
     * Encrypt data using the current crypto mode (AES-256-GCM or SM4-GCM).
     * Key is derived from the hardware-bound root key internally.
     *
     * @param data plaintext bytes to encrypt
     * @return encrypted bytes (nonce prepended): [12-byte nonce | ciphertext | 16-byte tag]
     */
    external fun encrypt(data: ByteArray): ByteArray

    /**
     * Decrypt data using the current crypto mode.
     *
     * @param data ciphertext bytes (without nonce)
     * @param nonce 12-byte nonce used during encryption
     * @return decrypted plaintext bytes
     * @throws RuntimeException if decryption fails (tampered data or wrong key)
     */
    external fun decrypt(data: ByteArray, nonce: ByteArray): ByteArray

    /**
     * Compute HMAC over data using the current mode (HMAC-SHA256 or HMAC-SM3).
     *
     * @param data bytes to authenticate
     * @return 32-byte HMAC tag
     */
    external fun hmac(data: ByteArray): ByteArray

    /**
     * Compute HMAC-SHA256 over data using a caller-provided key.
     *
     * Unlike [hmac] which uses the internal hardware-bound key, this function
     * accepts an explicit key parameter. Used for deterministic OAID derivation
     * from a profile seed.
     *
     * @param key HMAC key bytes (e.g., profile seed)
     * @param data data bytes to authenticate (e.g., "oaid:huawei".toByteArray())
     * @return 32-byte HMAC-SHA256 tag
     * @throws RuntimeException if native computation fails
     */
    external fun hmacSha256WithKey(key: ByteArray, data: ByteArray): ByteArray

    // ========================================================================
    // Plugin Engine (Requirements 8.1, 8.2, 8.5, 30.1)
    // ========================================================================

    /**
     * Load a WASM plugin into the Wasmtime sandbox.
     *
     * @param wasmBytes compiled WASM module bytes
     * @param manifestJson JSON string of the plugin manifest (name, version,
     *   capabilities, hooks, signature)
     * @return plugin handle (positive Long) on success, -1 on failure
     */
    external fun loadPlugin(wasmBytes: ByteArray, manifestJson: String): Long

    /**
     * Unload a plugin, terminating its instance and releasing all resources.
     *
     * @param pluginId unique plugin identifier
     * @return true if successfully unloaded
     */
    external fun unloadPlugin(pluginId: String): Boolean

    /**
     * Hot-swap a running plugin with a new version atomically.
     * Uses CAS-based handler replacement — each in-flight hook call completes
     * with either the old or new logic, never a mix.
     *
     * @param pluginId plugin to replace
     * @param newWasmBytes new WASM module bytes
     * @return true if swap succeeded within the 10ms deadline
     */
    external fun hotSwapPlugin(pluginId: String, newWasmBytes: ByteArray): Boolean

    // ========================================================================
    // NMEA Generation (Requirement 6.3)
    // ========================================================================

    /**
     * Generate a complete set of NMEA sentences for the given position.
     * Includes: $GPGGA, $GPRMC, $GPGSV, $GPGSA, $GLGSV, $GNGGA
     * All sentences include valid XOR checksums.
     *
     * @param lat latitude in decimal degrees (-90 to 90)
     * @param lng longitude in decimal degrees (-180 to 180)
     * @param altitude altitude in meters above sea level
     * @param speed speed in knots
     * @param satelliteCount number of visible satellites (4-32)
     * @return newline-separated NMEA sentences
     */
    external fun generateNmea(
        lat: Double,
        lng: Double,
        altitude: Double,
        speed: Double,
        satelliteCount: Int
    ): String

    // ========================================================================
    // DeviceDB (Requirements 28.1, 28.2, 28.4, 28.6)
    // ========================================================================

    /**
     * Search the device fingerprint database using FTS5 full-text search.
     *
     * @param query search query (brand, model, year, screen size)
     * @param limit maximum number of results to return
     * @return JSON array of matching DeviceEntry objects
     */
    external fun searchDeviceDb(query: String, limit: Int): String

    /**
     * Apply a signed differential update to the DeviceDB.
     * Verifies Ed25519 signature before applying changes.
     *
     * @param deltaBytes differential update payload (added/modified/deleted entries)
     * @param signature Ed25519 signature over deltaBytes
     * @return true if signature verified and update applied successfully
     */
    external fun updateDeviceDb(deltaBytes: ByteArray, signature: ByteArray): Boolean

    // ========================================================================
    // Canvas Noise (Requirement 6.10 — Tiger-Panda-Parity)
    // ========================================================================

    /**
     * Apply per-profile deterministic Canvas noise to a raw pixel buffer.
     *
     * Delegates to the native `tiger_canvas_apply_noise` function (Req 6 FFI).
     * The Rust side reinterprets `seed: Long` as `u64` bit-for-bit.
     *
     * @param seed 64-bit profile seed
     * @param pixels RGBA pixel buffer (length must be multiple of 4)
     * @return mutated buffer (noise applied in-place and returned by value;
     *   length == input length on success, or an empty byte array on invalid args)
     */
    external fun canvasApplyNoise(seed: Long, pixels: ByteArray): ByteArray
}
