package com.tiger.mask.profile

import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Derives a deterministic 64-bit Canvas fingerprint noise seed from a Profile ID.
 *
 * The derivation is:
 * 1. Compute `SHA-256(profileId.utf8Bytes)` → 32 raw bytes.
 * 2. Take the first 8 bytes as a big-endian [Long].
 *
 * ## Properties guaranteed
 *
 * - **Determinism**: `deriveCanvasNoiseSeed(id) == deriveCanvasNoiseSeed(id)` holds across
 *   processes, restarts, and architectures. SHA-256 is a pure function and
 *   [ByteBuffer.getLong] is defined to read big-endian, so the output is bit-stable.
 *   (Validates Requirement 6.2 — "Profile 首次激活且其 `canvas_noise_seed` 未设置" 时 Tiger_App
 *   "基于 Profile ID 通过稳定 hash（SHA-256 截断）生成 64-bit Canvas_Noise_Seed".)
 *
 * - **Well-distribution**: SHA-256's avalanche property ensures that distinct profile
 *   IDs produce seeds that differ in roughly 50% of their bits on average, giving
 *   birthday-bound collision probability of ~2⁻³² across 2⁶⁴-seed space.
 *   This is what drives Requirement 6.5 — two different seeds yield ≥1% pixel
 *   divergence from the downstream xoshiro256++ PRNG (see `tiger_canvas_apply_noise` in
 *   `libtiger_core`).
 *
 * ## Downstream contract
 *
 * The returned `Long` is passed as the `seed: u64` argument to
 * `Java_com_tiger_mask_native_RustBridge_canvasApplyNoise` (see task 9.2). The Rust
 * side reinterprets the i64 as u64 bit-for-bit (`jlong as u64`), so negative return
 * values from this function (which are common — any first byte ≥ 0x80 sets the sign
 * bit) still feed correctly into the PRNG without losing entropy.
 *
 * **Validates: Requirements 6.1, 6.2, 6.8**
 */
object CanvasNoiseSeedDerivation {

    /**
     * Derive a stable 64-bit seed from a profile identifier.
     *
     * @param profileId the profile's UUID (or any non-empty identifier). Empty strings
     *   are rejected because an empty seed would collide across all profiles with no
     *   canvas config — caller must ensure the profile has been created and has an ID.
     * @return a 64-bit value suitable for use as the PRNG seed of the
     *   [com.tiger.mask.native.RustBridge] canvas noise path.
     */
    fun deriveCanvasNoiseSeed(profileId: String): Long {
        require(profileId.isNotEmpty()) { "profileId must not be empty" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(profileId.toByteArray(Charsets.UTF_8))
        // Big-endian Long from the first 8 bytes of the digest.
        // ByteBuffer defaults to BIG_ENDIAN so no explicit .order() call is needed;
        // asserting this makes the guarantee visible.
        return ByteBuffer.wrap(digest, 0, 8).long
    }
}

// ---------------------------------------------------------------------------
// Integration TODO (intentionally left as a doc marker — not wired in 10.1)
// ---------------------------------------------------------------------------
//
// The natural wiring point is `com.tiger.mask.data.ProfileRepository.activate`:
//
//     suspend fun activate(profileId: String): Boolean = withContext(Dispatchers.IO) {
//         val target = profileDao.getById(profileId) ?: return@withContext false
//         // ... deactivateAll / activate in DAO ...
//         // 👉 If the decrypted profile's canvas noise seed is blank, derive from id
//         //    and persist an updated profile via `update(profileId, newConfigJson)`.
//         deliveryCoordinator?.onProfileActivated(profileId)
//         true
//     }
//
// The blocker for 10.1 is a **schema question, not a plumbing question**:
//
//   • Current `TigerProfile.webview.canvasNoiseSeed` is declared as `String`
//     ("Base64 encoded 32 bytes") — see WebViewConfig.kt.
//   • The Rust FFI path (task 9) consumes a `Long`, and task 11.3 specifies it
//     should be parsed as "十进制 u64" from that string.
//   • There is therefore a to-be-resolved contract mismatch between the stored
//     seed string format (Base64 32 bytes, from pre-parity schema) and the new
//     contract used by the `rust_xoshiro` backend (decimal u64).
//
// Wiring `deriveCanvasNoiseSeed` into `ProfileRepository.activate` requires
// first picking a canonical string encoding for `canvasNoiseSeed`:
//
//   (a) keep "Base64 32 bytes" and have WebViewShieldHook derive a 64-bit seed
//       from the first 8 bytes on the Xposed side, or
//   (b) redefine `canvasNoiseSeed` as a decimal-u64 string (what task 11.3
//       currently assumes), persist `deriveCanvasNoiseSeed(profileId).toString()`
//       when blank, or
//   (c) introduce a new field `canvasNoiseSeed64: Long?` on the profile.
//
// That decision cuts across data-model, Xposed consumer, Rust FFI, and Flutter
// UI — it belongs to a separate task (likely part of 11.3 or a new schema
// alignment task), not 10.1. The helper above is the contract task 10.1
// promises; integration is deferred until the schema question is resolved.
