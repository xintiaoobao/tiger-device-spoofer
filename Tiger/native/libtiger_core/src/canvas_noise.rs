//! Canvas noise module — per-profile deterministic pixel-level noise for Canvas
//! fingerprinting defence (Tiger-Panda parity Req 6).
//!
//! # Design
//!
//! This module exposes `tiger_canvas_apply_noise`, a `#[no_mangle] extern "C"`
//! function that applies a deterministic ±3-per-channel perturbation to the
//! R/G/B components of every 4-byte RGBA pixel in an in-place buffer. The A
//! channel is left unchanged.
//!
//! The PRNG is [xoshiro256++](https://prng.di.unimi.it/xoshiro256plusplus.c)
//! (Blackman & Vigna, 2018), seeded by expanding the caller-provided 64-bit
//! `seed` into a 256-bit state via SplitMix64 (Vigna's recommended seeding
//! practice). The whole pipeline is **stateless**, **thread-local**, and
//! **byte-for-byte deterministic** across runs, processes, architectures and
//! OS versions: given the same `(seed, input_bytes)`, output is identical.
//!
//! # Safety
//!
//! The `tiger_canvas_apply_noise` function is `unsafe extern "C"` because it
//! dereferences a raw `*mut u8` pointer. Callers MUST guarantee:
//!
//! - `pixels` points to at least `len` bytes of writable memory.
//! - `len` is a multiple of 4 (RGBA layout) and non-zero.
//! - No other thread mutates or reads the buffer during the call.
//!
//! On invalid arguments (null pointer, `len == 0`, or `len % 4 != 0`), the
//! function returns `-1` without touching memory. On success, it returns `0`.
//!
//! # References
//!
//! - design.md §3.6 "WebViewShieldHook 扩展 — Canvas 指纹 Per-Profile 确定性噪声"
//! - Requirements 6.4, 6.5, 6.6, 6.10
//! - xoshiro256++ reference C implementation:
//!   <https://prng.di.unimi.it/xoshiro256plusplus.c>
//! - SplitMix64 constants from Vigna's `splitmix64.c`:
//!   <https://prng.di.unimi.it/splitmix64.c>

#![allow(clippy::needless_range_loop)]

// ─── SplitMix64 seed expansion ──────────────────────────────────────────────

/// Expand a single 64-bit seed into a 256-bit xoshiro256++ state using the
/// SplitMix64 algorithm. This matches Vigna's recommended seeding practice
/// for all xoshiro-family generators, ensuring that even degenerate seeds
/// (including `0`) produce a high-entropy initial state.
///
/// Constants:
/// - `0x9E3779B97F4A7C15` — golden ratio × 2^64 (SplitMix64 increment)
/// - `0xBF58476D1CE4E5B9` — SplitMix64 mix constant 1
/// - `0x94D049BB133111EB` — SplitMix64 mix constant 2
#[inline]
pub fn seed_xoshiro(seed64: u64) -> [u64; 4] {
    let mut s = seed64;
    let mut out = [0u64; 4];
    for i in 0..4 {
        s = s.wrapping_add(0x9E3779B97F4A7C15);
        let mut z = s;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58476D1CE4E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D049BB133111EB);
        out[i] = z ^ (z >> 31);
    }
    out
}

// ─── xoshiro256++ PRNG ──────────────────────────────────────────────────────

/// xoshiro256++ PRNG state. Byte-for-byte compatible with the reference
/// C implementation at <https://prng.di.unimi.it/xoshiro256plusplus.c>.
///
/// Period: 2^256 − 1. Output passes PractRand 32 TiB without bias.
#[derive(Clone, Debug)]
pub struct Xoshiro256pp {
    s: [u64; 4],
}

/// 64-bit rotate-left helper.
#[inline(always)]
fn rotl(x: u64, k: u32) -> u64 {
    (x << k) | (x >> (64 - k))
}

impl Xoshiro256pp {
    /// Construct a PRNG from a pre-expanded 256-bit state. Typically obtained
    /// via [`seed_xoshiro`].
    #[inline]
    pub fn from_state(state: [u64; 4]) -> Self {
        Self { s: state }
    }

    /// Advance the PRNG and return the next 64 pseudo-random bits.
    ///
    /// This is a faithful port of the reference C implementation; each
    /// statement corresponds 1:1 to its C counterpart.
    #[inline]
    pub fn next_u64(&mut self) -> u64 {
        let result = rotl(self.s[0].wrapping_add(self.s[3]), 23).wrapping_add(self.s[0]);

        let t = self.s[1] << 17;

        self.s[2] ^= self.s[0];
        self.s[3] ^= self.s[1];
        self.s[1] ^= self.s[2];
        self.s[0] ^= self.s[3];

        self.s[2] ^= t;

        self.s[3] = rotl(self.s[3], 45);

        result
    }
}

// ─── Noise application core ─────────────────────────────────────────────────

/// Apply per-profile deterministic noise to a `&mut [u8]` RGBA pixel slice.
///
/// For every 4-byte chunk `(R, G, B, A)`:
/// - One `Xoshiro256pp::next_u64()` call yields three independent 8-bit lanes
///   via byte shifts `u & 0xFF`, `(u >> 8) & 0xFF`, `(u >> 16) & 0xFF`.
/// - Each lane is reduced `% 7` and offset by `-3` to produce a perturbation
///   in the set `{-3, -2, -1, 0, 1, 2, 3}` (seven discrete values).
/// - The perturbation is added via `saturating_add_signed`, clamping to
///   `[0, 255]` on overflow / underflow.
/// - The A channel (index 3) is left unchanged.
///
/// # Determinism (Req 6.5)
///
/// This is a pure function. Its output is a deterministic function of
/// `(seed, pixels_input_bytes)`; there is no global state, no TLS, no
/// timing, no allocation. Same inputs → same bytes, always.
///
/// # Preconditions
///
/// - `pixels.len() % 4 == 0`. Any trailing bytes that don't form a full RGBA
///   quad are left untouched (defensive; callers should enforce this, but
///   not panicking on ragged input is safer in FFI contexts).
///
/// # Safety
///
/// This function is marked `unsafe` because callers from FFI hand in a raw
/// pointer that this module cannot fully validate. When called from safe
/// Rust with a well-formed `&mut [u8]`, it exhibits no unsafe behaviour.
pub unsafe fn apply_inner(seed: u64, pixels: &mut [u8]) {
    let state = seed_xoshiro(seed);
    let mut rng = Xoshiro256pp::from_state(state);

    let mut i = 0;
    while i + 4 <= pixels.len() {
        let u = rng.next_u64();

        // Each channel uses a distinct 8-bit window of the same u64, then
        // `% 7 - 3` maps {0..6} to {-3..3}. The unsigned `%` avoids the
        // signed-modulo artifact that would occur if we cast to i8 first.
        let dr = (((u) & 0xFF) % 7) as i8 - 3;
        let dg = (((u >> 8) & 0xFF) % 7) as i8 - 3;
        let db = (((u >> 16) & 0xFF) % 7) as i8 - 3;

        pixels[i] = pixels[i].saturating_add_signed(dr);
        pixels[i + 1] = pixels[i + 1].saturating_add_signed(dg);
        pixels[i + 2] = pixels[i + 2].saturating_add_signed(db);
        // pixels[i + 3] = A channel, unchanged.

        i += 4;
    }
}

// ─── C ABI export ───────────────────────────────────────────────────────────

/// Apply per-profile deterministic Canvas noise to a raw pixel buffer.
///
/// # Arguments
/// - `seed` — 64-bit profile seed. Same seed → same output bytes.
/// - `pixels` — pointer to a writable RGBA buffer of length `len` bytes.
/// - `len` — buffer length in bytes. Must be a positive multiple of 4.
///
/// # Returns
/// - `0` on success (buffer has been modified in place).
/// - `-1` on invalid arguments (null pointer, `len == 0`, `len % 4 != 0`).
///
/// # Safety
/// The caller must guarantee that `pixels` points to at least `len` bytes
/// of writable memory that is not concurrently accessed for the duration
/// of the call. Violating this is undefined behaviour.
#[no_mangle]
pub unsafe extern "C" fn tiger_canvas_apply_noise(
    seed: u64,
    pixels: *mut u8,
    len: usize,
) -> i32 {
    if pixels.is_null() || len == 0 || len % 4 != 0 {
        return -1;
    }

    // SAFETY: The caller contract (documented above) guarantees `pixels` is
    // valid for `len` bytes of exclusive mutable access. `len` is non-zero
    // and is a multiple of 4 (checked above).
    let buf = std::slice::from_raw_parts_mut(pixels, len);
    apply_inner(seed, buf);
    0
}

// ─── Unit tests ─────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seed_expansion_is_deterministic() {
        assert_eq!(seed_xoshiro(0), seed_xoshiro(0));
        assert_eq!(
            seed_xoshiro(0x1234_5678_9ABC_DEF0),
            seed_xoshiro(0x1234_5678_9ABC_DEF0)
        );
    }

    #[test]
    fn seed_expansion_zero_is_not_all_zero() {
        // SplitMix64 must turn a zero seed into a non-trivial state, otherwise
        // xoshiro256++ would be stuck in its fixed point forever.
        let state = seed_xoshiro(0);
        assert!(state.iter().any(|&w| w != 0));
    }

    #[test]
    fn xoshiro_advances_state() {
        let mut rng = Xoshiro256pp::from_state(seed_xoshiro(42));
        let a = rng.next_u64();
        let b = rng.next_u64();
        // Two consecutive outputs from a non-degenerate state should differ
        // with overwhelming probability.
        assert_ne!(a, b);
    }

    #[test]
    fn apply_inner_is_deterministic_across_calls() {
        let input = vec![128u8; 64];
        let mut a = input.clone();
        let mut b = input.clone();
        unsafe {
            apply_inner(0xDEAD_BEEF_1337_C0DE, &mut a);
            apply_inner(0xDEAD_BEEF_1337_C0DE, &mut b);
        }
        assert_eq!(a, b);
    }

    #[test]
    fn apply_inner_leaves_alpha_unchanged() {
        // Fill RGB with 128 and A with a distinctive marker (0xAB) per pixel.
        let mut buf = vec![0u8; 16];
        for i in (0..16).step_by(4) {
            buf[i] = 128;
            buf[i + 1] = 128;
            buf[i + 2] = 128;
            buf[i + 3] = 0xAB;
        }
        unsafe { apply_inner(0x1234, &mut buf) };
        for i in (3..16).step_by(4) {
            assert_eq!(buf[i], 0xAB, "alpha channel must be untouched at index {i}");
        }
    }

    #[test]
    fn apply_inner_perturbation_within_plus_minus_three() {
        let input = vec![128u8; 4096];
        let mut out = input.clone();
        unsafe { apply_inner(0xABCD, &mut out) };

        for i in 0..input.len() {
            if i % 4 == 3 {
                // Alpha: must be equal.
                assert_eq!(input[i], out[i]);
                continue;
            }
            let delta = out[i] as i32 - input[i] as i32;
            assert!(
                (-3..=3).contains(&delta),
                "channel delta {delta} out of [-3, 3] at byte {i}"
            );
        }
    }

    #[test]
    fn different_seeds_produce_different_outputs() {
        let input = vec![128u8; 4096];
        let mut a = input.clone();
        let mut b = input.clone();
        unsafe {
            apply_inner(0x1, &mut a);
            apply_inner(0x2, &mut b);
        }
        assert_ne!(a, b);
    }

    #[test]
    fn ffi_rejects_null_pointer() {
        let rc = unsafe { tiger_canvas_apply_noise(0, std::ptr::null_mut(), 16) };
        assert_eq!(rc, -1);
    }

    #[test]
    fn ffi_rejects_zero_length() {
        let mut buf = [0u8; 4];
        let rc = unsafe { tiger_canvas_apply_noise(0, buf.as_mut_ptr(), 0) };
        assert_eq!(rc, -1);
    }

    #[test]
    fn ffi_rejects_non_multiple_of_four() {
        let mut buf = [0u8; 7];
        let rc = unsafe { tiger_canvas_apply_noise(0, buf.as_mut_ptr(), 7) };
        assert_eq!(rc, -1);
    }

    #[test]
    fn ffi_success_modifies_buffer() {
        let mut buf = vec![128u8; 64];
        let rc = unsafe { tiger_canvas_apply_noise(0xCAFEBABE, buf.as_mut_ptr(), buf.len()) };
        assert_eq!(rc, 0);
        // Buffer should now differ from the uniform input (overwhelming prob).
        assert!(buf.iter().any(|&b| b != 128));
    }
}
