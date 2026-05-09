//! Hook context and result types for Tiger plugin hook handlers.
//!
//! When the Tiger runtime invokes a plugin's hook handler, it provides
//! a `HookContext` containing information about the intercepted call.
//! The handler returns a `HookResult` indicating what to do with the call.

/// The type of hook being invoked.
#[derive(Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum HookType {
    /// Hook on a Java method call (before execution).
    MethodBefore = 0,
    /// Hook on a Java method call (after execution, can modify return value).
    MethodAfter = 1,
    /// Hook on a Java static field read.
    FieldRead = 2,
    /// Hook on a Java static field write.
    FieldWrite = 3,
}

impl HookType {
    /// Convert from raw u8 value.
    pub fn from_u8(value: u8) -> Option<Self> {
        match value {
            0 => Some(Self::MethodBefore),
            1 => Some(Self::MethodAfter),
            2 => Some(Self::FieldRead),
            3 => Some(Self::FieldWrite),
            _ => None,
        }
    }
}

/// Context provided to a hook handler when invoked.
///
/// Contains information about the intercepted Java method/field access.
/// All data is provided as raw byte slices since we're in `#![no_std]`.
pub struct HookContext {
    /// The type of hook being invoked.
    pub hook_type: HookType,

    /// Fully qualified class name (e.g., "android.os.Build").
    /// Stored as raw bytes for no_std compatibility.
    pub class_name: [u8; 256],
    /// Length of valid data in `class_name`.
    pub class_name_len: u32,

    /// Method or field name (e.g., "getImei" or "MODEL").
    pub member_name: [u8; 128],
    /// Length of valid data in `member_name`.
    pub member_name_len: u32,

    /// Serialized method arguments (JSON array) or field value.
    /// For MethodBefore/MethodAfter: JSON array of argument values.
    /// For FieldRead: empty (the current field value).
    /// For FieldWrite: the value being written.
    pub args: [u8; 4096],
    /// Length of valid data in `args`.
    pub args_len: u32,

    /// The original return value (only valid for MethodAfter hooks).
    pub original_result: [u8; 4096],
    /// Length of valid data in `original_result`.
    pub original_result_len: u32,

    /// The calling package name (target app).
    pub caller_package: [u8; 256],
    /// Length of valid data in `caller_package`.
    pub caller_package_len: u32,
}

impl HookContext {
    /// Create an empty HookContext.
    pub const fn empty() -> Self {
        Self {
            hook_type: HookType::MethodBefore,
            class_name: [0u8; 256],
            class_name_len: 0,
            member_name: [0u8; 128],
            member_name_len: 0,
            args: [0u8; 4096],
            args_len: 0,
            original_result: [0u8; 4096],
            original_result_len: 0,
            caller_package: [0u8; 256],
            caller_package_len: 0,
        }
    }

    /// Get the class name as a string slice.
    pub fn class_name_str(&self) -> Option<&str> {
        core::str::from_utf8(&self.class_name[..self.class_name_len as usize]).ok()
    }

    /// Get the member (method/field) name as a string slice.
    pub fn member_name_str(&self) -> Option<&str> {
        core::str::from_utf8(&self.member_name[..self.member_name_len as usize]).ok()
    }

    /// Get the arguments as a byte slice.
    pub fn args_bytes(&self) -> &[u8] {
        &self.args[..self.args_len as usize]
    }

    /// Get the original result as a byte slice (only valid for MethodAfter).
    pub fn original_result_bytes(&self) -> &[u8] {
        &self.original_result[..self.original_result_len as usize]
    }

    /// Get the caller package name as a string slice.
    pub fn caller_package_str(&self) -> Option<&str> {
        core::str::from_utf8(&self.caller_package[..self.caller_package_len as usize]).ok()
    }
}

/// Result returned by a hook handler, indicating what action to take.
#[derive(Clone, Copy)]
pub enum HookResult {
    /// Pass through — don't modify the original behavior.
    /// The original method executes normally (or field returns its real value).
    Passthrough,

    /// Replace the return value with custom bytes.
    /// For MethodBefore: prevents the original method from executing.
    /// For MethodAfter: replaces the return value.
    /// For FieldRead: returns this value instead of the real field value.
    Replace {
        /// Pointer to the replacement value data.
        /// Must point to valid memory within the WASM linear memory.
        data_ptr: *const u8,
        /// Length of the replacement value.
        data_len: u32,
    },

    /// Skip the hook (equivalent to Passthrough but semantically different).
    /// Used when the hook handler determines it shouldn't apply to this call.
    Skip,

    /// Throw an exception in the target method.
    /// The `data_ptr` points to the exception message.
    ThrowException {
        /// Pointer to exception message.
        msg_ptr: *const u8,
        /// Length of exception message.
        msg_len: u32,
    },
}

impl HookResult {
    /// Create a Replace result from a static byte slice.
    ///
    /// # Safety
    /// The byte slice must remain valid for the duration of the hook call.
    pub fn replace(data: &[u8]) -> Self {
        Self::Replace {
            data_ptr: data.as_ptr(),
            data_len: data.len() as u32,
        }
    }

    /// Create a ThrowException result from a static message.
    pub fn throw(msg: &[u8]) -> Self {
        Self::ThrowException {
            msg_ptr: msg.as_ptr(),
            msg_len: msg.len() as u32,
        }
    }

    /// Convert the HookResult to a status code for the runtime.
    ///
    /// - 0: Passthrough / Skip
    /// - 1: Replace (data written via tiger_set_result)
    /// - 2: ThrowException
    pub fn status_code(&self) -> i32 {
        match self {
            Self::Passthrough | Self::Skip => 0,
            Self::Replace { .. } => 1,
            Self::ThrowException { .. } => 2,
        }
    }
}

/// Type alias for a hook handler function.
///
/// This is the function signature that plugin hook handlers must implement.
/// The raw FFI version is used for WASM function table registration.
///
/// # Parameters
/// - `method_name_ptr`: Pointer to the method/field name (UTF-8)
/// - `method_name_len`: Length of the name
/// - `args_ptr`: Pointer to serialized arguments (JSON)
/// - `args_len`: Length of arguments
/// - `out_ptr`: Pointer to output buffer for the replacement value
/// - `out_len`: Pointer to u32 receiving the output length
///
/// # Returns
/// - 0: Passthrough (don't modify)
/// - 1: Replace (output written to out_ptr/out_len)
/// - 2: Throw exception (message written to out_ptr/out_len)
pub type RawHookHandler = extern "C" fn(
    method_name_ptr: *const u8,
    method_name_len: u32,
    args_ptr: *const u8,
    args_len: u32,
    out_ptr: *mut u8,
    out_len: *mut u32,
) -> i32;
