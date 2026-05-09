//! Integration tests for the obfstr! macro.
//!
//! These tests verify that:
//! 1. The macro compiles and produces correct decrypted output
//! 2. Various string types (ASCII, empty, long) work correctly
//! 3. The returned type is SecureString with proper behavior

use tiger_obfstr::obfstr;
use tiger_secure_string::SecureString;

#[test]
fn test_basic_string_encryption_decryption() {
    let s = obfstr!("hello world");
    assert_eq!(&*s, "hello world");
}

#[test]
fn test_empty_string() {
    let s = obfstr!("");
    assert_eq!(&*s, "");
    assert!(s.is_empty());
}

#[test]
fn test_single_character() {
    let s = obfstr!("x");
    assert_eq!(&*s, "x");
    assert_eq!(s.len(), 1);
}

#[test]
fn test_special_characters() {
    let s = obfstr!("https://api.example.com/v1/auth?token=abc123&user=test");
    assert_eq!(&*s, "https://api.example.com/v1/auth?token=abc123&user=test");
}

#[test]
fn test_jni_method_signature() {
    let s = obfstr!("(Ljava/lang/String;)V");
    assert_eq!(&*s, "(Ljava/lang/String;)V");
}

#[test]
fn test_unicode_string() {
    let s = obfstr!("Tiger 设备伪装器");
    assert_eq!(&*s, "Tiger 设备伪装器");
}

#[test]
fn test_long_string() {
    let long = obfstr!("This is a longer string that tests the macro's ability to handle strings of significant length without any issues in the XOR encryption and decryption process.");
    assert_eq!(&*long, "This is a longer string that tests the macro's ability to handle strings of significant length without any issues in the XOR encryption and decryption process.");
}

#[test]
fn test_returns_secure_string_type() {
    let s = obfstr!("type check");
    // Verify it's a SecureString by using SecureString-specific methods
    let _: &SecureString = &s;
    assert_eq!(s.len(), 10);
}

#[test]
fn test_multiple_invocations_independent() {
    // Each invocation should have its own independent key
    let s1 = obfstr!("same string");
    let s2 = obfstr!("same string");
    // Both should decrypt to the same value
    assert_eq!(&*s1, "same string");
    assert_eq!(&*s2, "same string");
    assert_eq!(s1, s2);
}

#[test]
fn test_string_with_null_bytes_in_content() {
    // Strings with escape sequences
    let s = obfstr!("line1\nline2\ttab");
    assert_eq!(&*s, "line1\nline2\ttab");
}

#[test]
fn test_numeric_string() {
    let s = obfstr!("1234567890");
    assert_eq!(&*s, "1234567890");
}

#[test]
fn test_path_string() {
    let s = obfstr!("/proc/self/maps");
    assert_eq!(&*s, "/proc/self/maps");
}
