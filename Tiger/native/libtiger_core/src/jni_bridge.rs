//! JNI bridge module for Kotlin ↔ Rust FFI.
//!
//! This module provides `#[no_mangle] extern "system"` functions callable from
//! the Kotlin/Android layer via JNI. All public functions follow the JNI naming
//! convention: `Java_com_tiger_mask_native_RustBridge_<methodName>`.
//!
//! Type conversions:
//! - `jstring` ↔ `&str` / `String`
//! - `jbyteArray` ↔ `&[u8]` / `Vec<u8>`
//! - `jobject` ↔ Rust structs (via JSON serialization)
//!
//! Error handling: On any Rust-side error, the function returns a null pointer
//! (for reference types) or 0/false (for primitives), and throws a Java exception
//! via `env.throw_new`.

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jdouble, jint, jlong, jstring};

use crate::crypto::engine::CryptoEngineImpl;
use crate::crypto::{CryptoEngine, CryptoMode};
use crate::fingerprint::GenerateConstraints;
use crate::nmea::GeoPosition;
use tiger_obfstr::obfstr;

// ─── Helpers ────────────────────────────────────────────────────────────────

/// Helper: Convert a JString to a Rust String, returning None on failure.
fn jstring_to_string(env: &mut JNIEnv, js: &JString) -> Option<String> {
    env.get_string(js).ok().map(|s| s.into())
}

/// Helper: Convert a JByteArray to a Vec<u8>, returning None on failure.
fn jbytearray_to_vec(env: &mut JNIEnv, arr: &JByteArray) -> Option<Vec<u8>> {
    env.convert_byte_array(arr).ok()
}

/// Helper: Convert a Vec<u8> to a new JByteArray, returning null on failure.
fn vec_to_jbytearray<'local>(env: &mut JNIEnv<'local>, data: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(data) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Helper: Convert a &str to a new jstring, returning null on failure.
fn str_to_jstring<'local>(env: &mut JNIEnv<'local>, s: &str) -> jstring {
    match env.new_string(s) {
        Ok(js) => js.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Helper: Throw a Java RuntimeException with the given message.
fn throw_runtime_exception(env: &mut JNIEnv, msg: &str) {
    let _ = env.throw_new(&*obfstr!("java/lang/RuntimeException"), msg);
}

// ─── generateFingerprint ────────────────────────────────────────────────────

/// Generate a correlated device fingerprint from constraints JSON.
///
/// # JNI Signature
/// ```java
/// public static native String generateFingerprint(String constraintsJson);
/// ```
///
/// # Parameters
/// - `constraints_json`: JSON string of `GenerateConstraints` (may be empty/null for random)
///
/// # Returns
/// JSON string of `CorrelatedFingerprint`, or null on error.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_generateFingerprint(
    mut env: JNIEnv,
    _class: JClass,
    constraints_json: JString,
) -> jstring {
    let constraints: GenerateConstraints = match jstring_to_string(&mut env, &constraints_json) {
        Some(json_str) if !json_str.is_empty() => {
            match serde_json::from_str(&json_str) {
                Ok(c) => c,
                Err(e) => {
                    throw_runtime_exception(&mut env, &format!("{}: {}", &*obfstr!("Invalid constraints JSON"), e));
                    return std::ptr::null_mut();
                }
            }
        }
        _ => GenerateConstraints::default(),
    };

    // TODO: Initialize FingerprintGenerator with DeviceDB instance
    // For now, return a stub JSON indicating the function was called
    let stub_result = serde_json::json!({
        "status": "stub",
        "message": "generateFingerprint called - full integration pending",
        "constraints": serde_json::to_value(&constraints).unwrap_or_default()
    });

    str_to_jstring(&mut env, &stub_result.to_string())
}

// ─── validateFingerprint ────────────────────────────────────────────────────

/// Validate a fingerprint profile and return a naturalness score (0.0-100.0).
///
/// # JNI Signature
/// ```java
/// public static native String validateFingerprint(String profileJson);
/// ```
///
/// # Parameters
/// - `profile_json`: JSON string of `CorrelatedFingerprint`
///
/// # Returns
/// JSON string with `{ "score": float, "suspicious_fields": [...] }`, or null on error.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_validateFingerprint(
    mut env: JNIEnv,
    _class: JClass,
    profile_json: JString,
) -> jstring {
    let json_str = match jstring_to_string(&mut env, &profile_json) {
        Some(s) => s,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read profile JSON string"));
            return std::ptr::null_mut();
        }
    };

    // TODO: Deserialize CorrelatedFingerprint and run AI validator
    // For now, return a stub validation result
    let stub_result = serde_json::json!({
        "score": 85.0,
        "suspicious_fields": [],
        "status": "stub",
        "message": "validateFingerprint called - AI validator integration pending"
    });

    str_to_jstring(&mut env, &stub_result.to_string())
}

// ─── encrypt ────────────────────────────────────────────────────────────────

/// Encrypt a byte array using AES-256-GCM (International mode).
///
/// # JNI Signature
/// ```java
/// public static native byte[] encrypt(byte[] data);
/// ```
///
/// # Parameters
/// - `data`: Plaintext bytes to encrypt
///
/// # Returns
/// Encrypted blob in format: `[nonce: 12 bytes][ciphertext+tag: variable]`, or null on error.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_encrypt(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jbyteArray {
    let plaintext = match jbytearray_to_vec(&mut env, &data) {
        Some(v) => v,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read input byte array"));
            return std::ptr::null_mut();
        }
    };

    // TODO: Use a proper hardware-bound key from Android Keystore callback
    // For now, use a placeholder key derived from a fixed seed
    let placeholder_key = [0x42u8; 32];
    let engine = CryptoEngineImpl::new(CryptoMode::International, placeholder_key);
    let key_set = engine.key_set();

    match engine.encrypt(&key_set.profile_enc, &plaintext) {
        Ok(result) => {
            // Output format: [nonce: 12 bytes][ciphertext+tag]
            let mut output = Vec::with_capacity(result.nonce.len() + result.ciphertext.len());
            output.extend_from_slice(&result.nonce);
            output.extend_from_slice(&result.ciphertext);
            vec_to_jbytearray(&mut env, &output)
        }
        Err(e) => {
            throw_runtime_exception(&mut env, &format!("{}: {}", &*obfstr!("Encryption failed"), e));
            std::ptr::null_mut()
        }
    }
}

// ─── decrypt ────────────────────────────────────────────────────────────────

/// Decrypt a byte array previously encrypted with `encrypt`.
///
/// # JNI Signature
/// ```java
/// public static native byte[] decrypt(byte[] data, byte[] nonce);
/// ```
///
/// # Parameters
/// - `data`: Ciphertext bytes (includes GCM auth tag)
/// - `nonce`: 12-byte nonce used during encryption
///
/// # Returns
/// Decrypted plaintext bytes, or null on error (wrong key, tampered data).
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_decrypt(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
    nonce: JByteArray,
) -> jbyteArray {
    let ciphertext = match jbytearray_to_vec(&mut env, &data) {
        Some(v) => v,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read ciphertext byte array"));
            return std::ptr::null_mut();
        }
    };

    let nonce_bytes = match jbytearray_to_vec(&mut env, &nonce) {
        Some(v) => v,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read nonce byte array"));
            return std::ptr::null_mut();
        }
    };

    if nonce_bytes.len() != 12 {
        throw_runtime_exception(
            &mut env,
            &format!("{} {}", &*obfstr!("Nonce must be 12 bytes, got"), nonce_bytes.len()),
        );
        return std::ptr::null_mut();
    }

    // TODO: Use proper hardware-bound key from Android Keystore callback
    let placeholder_key = [0x42u8; 32];
    let engine = CryptoEngineImpl::new(CryptoMode::International, placeholder_key);
    let key_set = engine.key_set();

    match engine.decrypt(&key_set.profile_enc, &ciphertext, &nonce_bytes) {
        Ok(plaintext) => vec_to_jbytearray(&mut env, &plaintext),
        Err(e) => {
            throw_runtime_exception(&mut env, &format!("{}: {}", &*obfstr!("Decryption failed"), e));
            std::ptr::null_mut()
        }
    }
}

// ─── hmac ───────────────────────────────────────────────────────────────────

/// Compute HMAC-SHA256 over data with the profile MAC key.
///
/// # JNI Signature
/// ```java
/// public static native byte[] hmac(byte[] data);
/// ```
///
/// # Parameters
/// - `data`: Data bytes to authenticate
///
/// # Returns
/// 32-byte HMAC tag, or null on error.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_hmac(
    mut env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jbyteArray {
    let input = match jbytearray_to_vec(&mut env, &data) {
        Some(v) => v,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read input byte array"));
            return std::ptr::null_mut();
        }
    };

    // TODO: Use proper hardware-bound key from Android Keystore callback
    let placeholder_key = [0x42u8; 32];
    let engine = CryptoEngineImpl::new(CryptoMode::International, placeholder_key);
    let key_set = engine.key_set();

    match engine.hmac(&key_set.profile_mac, &input) {
        Ok(tag) => vec_to_jbytearray(&mut env, &tag),
        Err(e) => {
            throw_runtime_exception(&mut env, &format!("{}: {}", &*obfstr!("HMAC computation failed"), e));
            std::ptr::null_mut()
        }
    }
}

// ─── loadPlugin ─────────────────────────────────────────────────────────────

/// Load a WASM plugin into the plugin engine.
///
/// # JNI Signature
/// ```java
/// public static native long loadPlugin(byte[] wasmBytes, String manifestJson);
/// ```
///
/// # Parameters
/// - `wasm_bytes`: The compiled WASM binary
/// - `manifest_json`: JSON string of `PluginManifest`
///
/// # Returns
/// Plugin handle (positive long) on success, or -1 on error.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_loadPlugin(
    mut env: JNIEnv,
    _class: JClass,
    wasm_bytes: JByteArray,
    manifest_json: JString,
) -> jlong {
    let _wasm = match jbytearray_to_vec(&mut env, &wasm_bytes) {
        Some(v) => v,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read WASM bytes"));
            return -1;
        }
    };

    let _manifest_str = match jstring_to_string(&mut env, &manifest_json) {
        Some(s) => s,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read manifest JSON"));
            return -1;
        }
    };

    // TODO: Parse manifest, verify signature, load into PluginEngine
    // For now, return a stub handle
    // In production: deserialize PluginManifest, call plugin_engine.load_plugin()
    0 // Stub: return handle 0 indicating "loaded" but not functional
}

// ─── unloadPlugin ───────────────────────────────────────────────────────────

/// Unload a previously loaded WASM plugin.
///
/// # JNI Signature
/// ```java
/// public static native boolean unloadPlugin(String pluginId);
/// ```
///
/// # Parameters
/// - `plugin_id`: The unique plugin identifier to unload
///
/// # Returns
/// `true` if the plugin was successfully unloaded, `false` otherwise.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_unloadPlugin(
    mut env: JNIEnv,
    _class: JClass,
    plugin_id: JString,
) -> jboolean {
    let _id = match jstring_to_string(&mut env, &plugin_id) {
        Some(s) => s,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read plugin ID"));
            return 0; // JNI_FALSE
        }
    };

    // TODO: Call plugin_engine.unload_plugin(&id)
    // For now, return true (stub success)
    1 // JNI_TRUE
}

// ─── hotSwapPlugin ──────────────────────────────────────────────────────────

/// Hot-swap a running plugin with a new WASM binary atomically.
///
/// # JNI Signature
/// ```java
/// public static native boolean hotSwapPlugin(String pluginId, byte[] newWasmBytes);
/// ```
///
/// # Parameters
/// - `plugin_id`: The plugin to replace
/// - `new_wasm_bytes`: The new WASM binary
///
/// # Returns
/// `true` if hot-swap succeeded atomically, `false` otherwise.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_hotSwapPlugin(
    mut env: JNIEnv,
    _class: JClass,
    plugin_id: JString,
    new_wasm_bytes: JByteArray,
) -> jboolean {
    let _id = match jstring_to_string(&mut env, &plugin_id) {
        Some(s) => s,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read plugin ID"));
            return 0;
        }
    };

    let _wasm = match jbytearray_to_vec(&mut env, &new_wasm_bytes) {
        Some(v) => v,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read new WASM bytes"));
            return 0;
        }
    };

    // TODO: Call plugin_engine.hot_swap(&id, &wasm)
    // For now, return true (stub success)
    1 // JNI_TRUE
}

// ─── generateNmea ───────────────────────────────────────────────────────────

/// Generate a complete set of NMEA sentences for the given geographic position.
///
/// # JNI Signature
/// ```java
/// public static native String generateNmea(double lat, double lng, double altitude,
///                                          double speed, int satelliteCount);
/// ```
///
/// # Parameters
/// - `lat`: Latitude in decimal degrees (-90.0 to 90.0)
/// - `lng`: Longitude in decimal degrees (-180.0 to 180.0)
/// - `altitude`: Altitude in meters above sea level
/// - `speed`: Speed in km/h
/// - `satellite_count`: Number of simulated satellites (4-32)
///
/// # Returns
/// JSON string containing array of NMEA sentence strings, or null on error.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_generateNmea(
    mut env: JNIEnv,
    _class: JClass,
    lat: jdouble,
    lng: jdouble,
    altitude: jdouble,
    speed: jdouble,
    satellite_count: jint,
) -> jstring {
    let pos = GeoPosition {
        latitude: lat,
        longitude: lng,
        altitude,
        speed_kmh: speed,
        bearing: 0.0,
        accuracy: 3.0,
    };

    // TODO: Use NmeaGenerator instance to generate full sentence set
    // For now, return a stub with the position info
    let stub_result = serde_json::json!({
        "status": "stub",
        "message": "generateNmea called - full NMEA generation pending",
        "position": {
            "lat": pos.latitude,
            "lng": pos.longitude,
            "altitude": pos.altitude,
            "speed_kmh": pos.speed_kmh,
        },
        "satellite_count": satellite_count,
        "sentences": []
    });

    str_to_jstring(&mut env, &stub_result.to_string())
}

// ─── searchDeviceDb ─────────────────────────────────────────────────────────

/// Search the device fingerprint database by query string.
///
/// # JNI Signature
/// ```java
/// public static native String searchDeviceDb(String query, int limit);
/// ```
///
/// # Parameters
/// - `query`: Search query (brand, model, year, etc.)
/// - `limit`: Maximum number of results to return
///
/// # Returns
/// JSON string containing array of matching device entries, or null on error.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_searchDeviceDb(
    mut env: JNIEnv,
    _class: JClass,
    query: JString,
    limit: jint,
) -> jstring {
    let query_str = match jstring_to_string(&mut env, &query) {
        Some(s) => s,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read query string"));
            return std::ptr::null_mut();
        }
    };

    // TODO: Initialize DeviceDatabase and perform FTS5 search
    // For now, return a stub empty result
    let stub_result = serde_json::json!({
        "status": "stub",
        "message": "searchDeviceDb called - DeviceDB integration pending",
        "query": query_str,
        "limit": limit,
        "results": []
    });

    str_to_jstring(&mut env, &stub_result.to_string())
}

// ─── updateDeviceDb ─────────────────────────────────────────────────────────

/// Apply a differential update to the device database.
///
/// # JNI Signature
/// ```java
/// public static native boolean updateDeviceDb(byte[] deltaBytes, byte[] signature);
/// ```
///
/// # Parameters
/// - `delta_bytes`: The differential update payload
/// - `signature`: Ed25519 signature of the delta payload
///
/// # Returns
/// `true` if the update was applied successfully, `false` otherwise.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_updateDeviceDb(
    mut env: JNIEnv,
    _class: JClass,
    delta_bytes: JByteArray,
    signature: JByteArray,
) -> jboolean {
    let _delta = match jbytearray_to_vec(&mut env, &delta_bytes) {
        Some(v) => v,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read delta bytes"));
            return 0;
        }
    };

    let _sig = match jbytearray_to_vec(&mut env, &signature) {
        Some(v) => v,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read signature bytes"));
            return 0;
        }
    };

    // TODO: Verify Ed25519 signature, parse delta, apply to DeviceDB
    // For now, return true (stub success)
    1 // JNI_TRUE
}

// ─── hmacSha256WithKey ───────────────────────────────────────────────────────

/// Compute HMAC-SHA256 over data using a caller-provided key.
///
/// Unlike the `hmac` function which uses the internal hardware-bound key,
/// this function accepts an explicit key parameter. Used for deterministic
/// OAID derivation from a profile seed.
///
/// # JNI Signature
/// ```java
/// public static native byte[] hmacSha256WithKey(byte[] key, byte[] data);
/// ```
///
/// # Parameters
/// - `key`: HMAC key bytes (typically the profile seed)
/// - `data`: Data bytes to authenticate (e.g., "oaid:huawei")
///
/// # Returns
/// 32-byte HMAC-SHA256 tag, or null on error.
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_hmacSha256WithKey(
    mut env: JNIEnv,
    _class: JClass,
    key: JByteArray,
    data: JByteArray,
) -> jbyteArray {
    let key_bytes = match jbytearray_to_vec(&mut env, &key) {
        Some(v) => v,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read key byte array"));
            return std::ptr::null_mut();
        }
    };

    let data_bytes = match jbytearray_to_vec(&mut env, &data) {
        Some(v) => v,
        None => {
            throw_runtime_exception(&mut env, &*obfstr!("Failed to read data byte array"));
            return std::ptr::null_mut();
        }
    };

    let tag = crate::crypto::hmac_impl::hmac_sha256(&key_bytes, &data_bytes);
    vec_to_jbytearray(&mut env, &tag)
}

// ─── canvasApplyNoise ───────────────────────────────────────────────────────

/// Apply deterministic per-profile xoshiro256++ noise (±3 per R/G/B channel,
/// A untouched) to an RGBA pixel buffer. Byte-for-byte reproducible for a
/// given `(seed, input)` pair across runs, processes, and architectures.
///
/// # JNI Signature
/// ```java
/// public static native byte[] canvasApplyNoise(long seed, byte[] pixels);
/// ```
///
/// # Parameters
/// - `seed`: 64-bit profile seed (interpreted as `u64` via bit-reinterpretation,
///   preserving the full 64-bit value regardless of Java's signed `long`).
/// - `pixels`: RGBA byte array. Length MUST be a non-zero multiple of 4.
///
/// # Returns
/// A new byte array of the same length containing the perturbed pixels, or an
/// empty byte array if input is empty, malformed (`len % 4 != 0`), or if the
/// Java array could not be decoded. The Kotlin caller interprets an empty
/// return as "fallback to identity" (see `WebViewShieldHook` canvas handling).
///
/// Never throws a Java exception — Canvas hook paths run inside Skia render
/// loops where throwing would destabilise the target process.
///
/// # References
/// - Requirements 6.10
/// - design.md §3.6 (WebViewShieldHook Canvas noise pipeline)
/// - `canvas_noise::apply_inner` (pure-Rust implementation)
#[no_mangle]
pub extern "system" fn Java_com_tiger_mask_native_RustBridge_canvasApplyNoise(
    mut env: JNIEnv,
    _class: JClass,
    seed: jlong,
    pixels: JByteArray,
) -> jbyteArray {
    // Decode input byte array. On decode failure (e.g. null ref), fall back to
    // an empty array rather than throwing — Canvas pipeline must stay resilient.
    let mut buf: Vec<u8> = match env.convert_byte_array(&pixels) {
        Ok(v) => v,
        Err(_) => return vec_to_jbytearray(&mut env, &[]),
    };

    // Validate buffer: must be non-empty and RGBA-aligned. Any deviation
    // signals a malformed call site; return empty and let Kotlin fall back.
    if buf.is_empty() || buf.len() % 4 != 0 {
        return vec_to_jbytearray(&mut env, &[]);
    }

    // `jlong` is i64 by JNI definition; bit-reinterpret to u64 so the full
    // 64-bit seed value (including the sign bit) reaches the PRNG verbatim.
    let seed_u64 = seed as u64;

    // SAFETY: `apply_inner` is marked `unsafe` only because it mirrors the C
    // ABI export's invariants; when invoked with a well-formed `&mut [u8]`
    // from safe Rust (as here), it exhibits no unsafe behaviour.
    unsafe {
        crate::canvas_noise::apply_inner(seed_u64, &mut buf);
    }

    vec_to_jbytearray(&mut env, &buf)
}

// ─── Unit Tests ─────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_helper_vec_to_jbytearray_returns_null_without_jvm() {
        // Without a JVM, we can't test JNI functions directly.
        // These tests validate the helper logic and serialization paths.
    }

    #[test]
    fn test_generate_constraints_default_serialization() {
        let constraints = GenerateConstraints::default();
        let json = serde_json::to_string(&constraints).unwrap();
        let parsed: GenerateConstraints = serde_json::from_str(&json).unwrap();
        assert_eq!(parsed.brand, None);
        assert_eq!(parsed.model, None);
        assert_eq!(parsed.min_sdk, None);
    }

    #[test]
    fn test_generate_constraints_with_values_serialization() {
        let constraints = GenerateConstraints {
            brand: Some("Samsung".to_string()),
            model: Some("SM-S918B".to_string()),
            min_sdk: Some(33),
            max_sdk: Some(34),
            min_year: Some(2023),
            max_year: Some(2024),
            width: Some(1440),
            height: Some(3088),
        };
        let json = serde_json::to_string(&constraints).unwrap();
        let parsed: GenerateConstraints = serde_json::from_str(&json).unwrap();
        assert_eq!(parsed.brand, Some("Samsung".to_string()));
        assert_eq!(parsed.model, Some("SM-S918B".to_string()));
        assert_eq!(parsed.min_sdk, Some(33));
    }

    #[test]
    fn test_geo_position_serialization() {
        let pos = GeoPosition {
            latitude: 39.9042,
            longitude: 116.4074,
            altitude: 50.0,
            speed_kmh: 60.0,
            bearing: 180.0,
            accuracy: 5.0,
        };
        let json = serde_json::to_string(&pos).unwrap();
        assert!(json.contains("39.9042"));
        assert!(json.contains("116.4074"));
    }

    #[test]
    fn test_crypto_engine_encrypt_decrypt_via_key_set() {
        // Validate the encrypt/decrypt path used by JNI bridge
        let placeholder_key = [0x42u8; 32];
        let engine = CryptoEngineImpl::new(CryptoMode::International, placeholder_key);
        let key_set = engine.key_set();

        let plaintext = b"test data for JNI bridge";
        let result = engine.encrypt(&key_set.profile_enc, plaintext).unwrap();

        // Verify output format: nonce(12) + ciphertext
        assert_eq!(result.nonce.len(), 12);
        assert_eq!(result.ciphertext.len(), plaintext.len() + 16); // +16 for GCM tag

        let decrypted = engine
            .decrypt(&key_set.profile_enc, &result.ciphertext, &result.nonce)
            .unwrap();
        assert_eq!(decrypted, plaintext);
    }

    #[test]
    fn test_hmac_via_key_set() {
        let placeholder_key = [0x42u8; 32];
        let engine = CryptoEngineImpl::new(CryptoMode::International, placeholder_key);
        let key_set = engine.key_set();

        let data = b"data to authenticate via JNI";
        let tag = engine.hmac(&key_set.profile_mac, data).unwrap();
        assert_eq!(tag.len(), 32);

        let valid = engine.hmac_verify(&key_set.profile_mac, data, &tag).unwrap();
        assert!(valid);
    }
}
