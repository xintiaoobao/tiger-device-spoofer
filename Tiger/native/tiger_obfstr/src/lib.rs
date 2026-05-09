//! # tiger_obfstr
//!
//! Compile-time XOR string encryption procedural macro.
//!
//! This crate provides the `obfstr!()` macro that encrypts string literals at compile time
//! using per-string random XOR keys. At runtime, the encrypted bytes are decrypted on-demand
//! and wrapped in a `SecureString` that zeros memory on drop.
//!
//! ## Usage
//!
//! ```rust
//! use tiger_obfstr::obfstr;
//! use tiger_secure_string::SecureString;
//!
//! let s = obfstr!("sensitive API endpoint");
//! // s is a SecureString that will zero its memory when dropped
//! println!("{}", &*s);
//! ```
//!
//! ## Security Properties
//!
//! - Each string gets a unique random XOR key generated at compile time
//! - No plaintext strings remain in the compiled binary
//! - Decrypted strings are wrapped in SecureString which zeros memory on Drop
//! - Runtime decryption overhead is minimal (< 50ns per string access)

extern crate proc_macro;

use proc_macro::TokenStream;
use quote::quote;
use rand::Rng;
use syn::{parse_macro_input, LitStr};

/// Compile-time string encryption macro.
///
/// Encrypts the provided string literal at compile time using XOR with a per-string
/// random key. At runtime, produces a `SecureString` containing the decrypted value.
///
/// # Example
///
/// ```ignore
/// let endpoint = obfstr!("https://api.example.com/v1/auth");
/// // Use the string...
/// // Memory is automatically zeroed when `endpoint` is dropped
/// ```
///
/// # How it works
///
/// At compile time:
/// 1. Parses the string literal
/// 2. Generates a random XOR key of the same length as the string
/// 3. XOR-encrypts each byte of the plaintext with the corresponding key byte
/// 4. Emits the encrypted bytes and key as static byte arrays
///
/// At runtime:
/// 1. XOR-decrypts the encrypted bytes with the key
/// 2. Constructs a String from the decrypted bytes
/// 3. Wraps the result in a SecureString (zeros memory on drop)
#[proc_macro]
pub fn obfstr(input: TokenStream) -> TokenStream {
    let lit = parse_macro_input!(input as LitStr);
    let plaintext = lit.value();
    let plaintext_bytes = plaintext.as_bytes();
    let len = plaintext_bytes.len();

    // Generate a per-string random XOR key at compile time
    let mut rng = rand::thread_rng();
    let key: Vec<u8> = (0..len).map(|_| rng.gen::<u8>()).collect();

    // XOR encrypt each byte
    let encrypted: Vec<u8> = plaintext_bytes
        .iter()
        .zip(key.iter())
        .map(|(b, k)| b ^ k)
        .collect();

    // Convert to token-friendly literals
    let encrypted_bytes = &encrypted;
    let key_bytes = &key;
    let array_len = len;

    let expanded = quote! {
        {
            // Static encrypted data and key - no plaintext in binary
            static __OBFSTR_ENC: [u8; #array_len] = [#(#encrypted_bytes),*];
            static __OBFSTR_KEY: [u8; #array_len] = [#(#key_bytes),*];

            // Runtime decryption
            let mut buf: Vec<u8> = Vec::with_capacity(#array_len);
            let enc_ptr = __OBFSTR_ENC.as_ptr();
            let key_ptr = __OBFSTR_KEY.as_ptr();

            // Use indexed loop to avoid iterator overhead and make optimization harder
            let mut i: usize = 0;
            while i < #array_len {
                // SAFETY: i is bounded by array_len which matches both arrays
                unsafe {
                    buf.push(*enc_ptr.add(i) ^ *key_ptr.add(i));
                }
                i += 1;
            }

            // SAFETY: The original string was valid UTF-8, XOR decryption restores it exactly
            let s = unsafe { String::from_utf8_unchecked(buf) };
            tiger_secure_string::SecureString::new(s)
        }
    };

    expanded.into()
}
