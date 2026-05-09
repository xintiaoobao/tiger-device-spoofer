//! # Security Module
//!
//! Anti-debug, anti-tamper, and string encryption facilities for Tiger native core.
//!
//! ## Components
//!
//! - **`error`**: Security error types (`SecurityError` enum)
//! - **`anti_debug`**: Runtime anti-debug guard with ptrace, TracerPid, Frida detection,
//!   CRC32 integrity verification, and security violation response
//!
//! ## String Encryption
//!
//! Use the `obfstr!()` macro to encrypt string literals at compile time:
//!
//! ```rust
//! use tiger_obfstr::obfstr;
//!
//! let endpoint = obfstr!("https://api.example.com/auth");
//! // endpoint is a SecureString - memory zeroed on drop
//! ```
//!
//! ## Re-exports
//!
//! This module re-exports `SecureString` from `tiger_secure_string` and the
//! `obfstr!()` macro from `tiger_obfstr` for convenient access.

pub mod error;
pub mod anti_debug;

// Re-export SecureString for use throughout the crate
pub use tiger_secure_string::SecureString;

// Re-export key types for convenient access
pub use error::SecurityError;
pub use anti_debug::AntiDebugGuard;

// Note: The obfstr! macro is re-exported at crate root via `pub use tiger_obfstr::obfstr;`
// Proc macros cannot be re-exported from submodules, only from crate root.
