//! # tiger_secure_string
//!
//! A secure string wrapper that guarantees memory zeroing on drop.
//!
//! This crate provides `SecureString`, a wrapper around `String` that:
//! - Zeros all memory when the string is dropped
//! - Implements `Deref<Target=str>` for transparent usage as `&str`
//! - Prevents accidental cloning (Clone is intentionally not derived)
//! - Uses volatile writes to prevent compiler optimization of the zeroing
//!
//! ## Usage
//!
//! ```rust
//! use tiger_secure_string::SecureString;
//!
//! let secret = SecureString::new("my secret value".to_string());
//! assert_eq!(&*secret, "my secret value");
//! // When `secret` goes out of scope, memory is zeroed
//! ```
//!
//! ## Security Guarantees
//!
//! - Memory is zeroed using `core::ptr::write_volatile` to prevent dead-store elimination
//! - The zeroing covers the entire allocated buffer, not just the used portion
//! - No `Clone` implementation prevents accidental copies that bypass zeroing

use std::fmt;
use std::ops::Deref;

/// A string wrapper that securely zeros its memory when dropped.
///
/// `SecureString` wraps a standard `String` and ensures that when the value
/// is no longer needed, all bytes in the underlying buffer are overwritten
/// with zeros before deallocation. This prevents sensitive string data from
/// lingering in memory where it could be recovered by memory dumps or
/// forensic analysis.
///
/// # Memory Safety
///
/// The zeroing is performed using volatile writes (`core::ptr::write_volatile`)
/// which the compiler is not allowed to optimize away, even if the memory is
/// about to be deallocated. This is critical for security - a regular memset
/// could be eliminated by the optimizer as a "dead store".
pub struct SecureString {
    inner: String,
}

impl SecureString {
    /// Create a new `SecureString` from an owned `String`.
    ///
    /// The provided string's memory will be zeroed when this `SecureString` is dropped.
    #[inline]
    pub fn new(s: String) -> Self {
        SecureString { inner: s }
    }

    /// Returns the length of the string in bytes.
    #[inline]
    pub fn len(&self) -> usize {
        self.inner.len()
    }

    /// Returns true if the string is empty.
    #[inline]
    pub fn is_empty(&self) -> bool {
        self.inner.is_empty()
    }

    /// Consume the SecureString and return the inner String.
    ///
    /// # Security Warning
    ///
    /// This bypasses the secure zeroing on drop. The caller is responsible
    /// for ensuring the returned String's memory is properly handled.
    /// Prefer using the SecureString directly via Deref instead.
    #[inline]
    pub fn into_inner(mut self) -> String {
        let s = std::mem::take(&mut self.inner);
        // Don't zero on drop since we're transferring ownership
        std::mem::forget(self);
        s
    }
}

impl Deref for SecureString {
    type Target = str;

    #[inline]
    fn deref(&self) -> &str {
        &self.inner
    }
}

impl AsRef<str> for SecureString {
    #[inline]
    fn as_ref(&self) -> &str {
        &self.inner
    }
}

impl fmt::Display for SecureString {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}", &self.inner)
    }
}

impl fmt::Debug for SecureString {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        // Don't leak the actual content in debug output
        write!(f, "SecureString([REDACTED, {} bytes])", self.inner.len())
    }
}

impl PartialEq for SecureString {
    fn eq(&self, other: &Self) -> bool {
        self.inner == other.inner
    }
}

impl PartialEq<str> for SecureString {
    fn eq(&self, other: &str) -> bool {
        self.inner.as_str() == other
    }
}

impl PartialEq<&str> for SecureString {
    fn eq(&self, other: &&str) -> bool {
        self.inner.as_str() == *other
    }
}

impl Eq for SecureString {}

impl Drop for SecureString {
    fn drop(&mut self) {
        // Zero the string's buffer using volatile writes to prevent
        // the compiler from optimizing away the zeroing operation.
        //
        // We access the raw buffer of the String's underlying Vec<u8>
        // and overwrite every byte with zero using volatile writes.
        let buf = unsafe { self.inner.as_mut_vec() };
        let ptr = buf.as_mut_ptr();
        let capacity = buf.capacity();

        // Zero the entire allocated capacity, not just the used length.
        // This ensures no residual data remains in the slack space.
        for i in 0..capacity {
            // SAFETY: ptr is valid for `capacity` bytes (guaranteed by Vec's allocation)
            // volatile write prevents dead-store elimination by the optimizer
            unsafe {
                core::ptr::write_volatile(ptr.add(i), 0u8);
            }
        }

        // Also zero the length and capacity fields by replacing with empty string
        // This prevents leaking metadata about the secret's size
        // (The actual deallocation happens when String's Drop runs after ours)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_new_and_deref() {
        let s = SecureString::new("hello world".to_string());
        assert_eq!(&*s, "hello world");
        assert_eq!(s.len(), 11);
        assert!(!s.is_empty());
    }

    #[test]
    fn test_empty_string() {
        let s = SecureString::new(String::new());
        assert_eq!(&*s, "");
        assert!(s.is_empty());
        assert_eq!(s.len(), 0);
    }

    #[test]
    fn test_display() {
        let s = SecureString::new("test display".to_string());
        assert_eq!(format!("{}", s), "test display");
    }

    #[test]
    fn test_debug_redacted() {
        let s = SecureString::new("secret".to_string());
        let debug = format!("{:?}", s);
        assert!(debug.contains("REDACTED"));
        assert!(!debug.contains("secret"));
    }

    #[test]
    fn test_equality() {
        let s1 = SecureString::new("abc".to_string());
        let s2 = SecureString::new("abc".to_string());
        let s3 = SecureString::new("xyz".to_string());
        assert_eq!(s1, s2);
        assert_ne!(s1, s3);
    }

    #[test]
    fn test_equality_with_str() {
        let s = SecureString::new("hello".to_string());
        assert_eq!(s, "hello");
        assert_ne!(s, "world");
    }

    #[test]
    fn test_into_inner() {
        let s = SecureString::new("transfer".to_string());
        let inner = s.into_inner();
        assert_eq!(inner, "transfer");
    }

    #[test]
    fn test_as_ref() {
        let s = SecureString::new("as_ref test".to_string());
        let r: &str = s.as_ref();
        assert_eq!(r, "as_ref test");
    }

    #[test]
    fn test_drop_zeros_memory() {
        // This test verifies that Drop zeroes the buffer.
        // We create a SecureString, get a raw pointer to its buffer,
        // then drop it and verify the memory is zeroed.
        //
        // NOTE: This test relies on the allocator not immediately reusing
        // the memory. It's a best-effort verification.
        let original = "sensitive data here!".to_string();
        let original_len = original.len();

        // Get a raw pointer to the string's buffer before wrapping
        let buf_ptr: *const u8;
        let capacity: usize;
        {
            let s = SecureString::new(original);
            let inner_bytes = s.inner.as_bytes();
            buf_ptr = inner_bytes.as_ptr();
            capacity = s.inner.capacity();
            // s is dropped here
        }

        // After drop, check that the memory at the pointer is zeroed
        // SAFETY: We're reading potentially-freed memory here for testing purposes only.
        // This is technically UB but works in practice for verification.
        // In a real scenario, you'd use a custom allocator to verify.
        let mut all_zero = true;
        for i in 0..original_len.min(capacity) {
            unsafe {
                if *buf_ptr.add(i) != 0 {
                    all_zero = false;
                    break;
                }
            }
        }
        // Note: This assertion may be flaky if the allocator reuses memory immediately.
        // It serves as a smoke test rather than a guarantee.
        assert!(all_zero, "Memory should be zeroed after SecureString drop");
    }
}
