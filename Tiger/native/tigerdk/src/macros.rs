//! Declarative macros for Tiger plugin development.
//!
//! These macros simplify common plugin patterns:
//! - `tiger_plugin!` — Declare plugin metadata and entry point
//! - `tiger_hook!` — Register a hook on a Java method
//! - `tiger_field_hook!` — Register a hook on a Java field
//! - `tiger_log!` — Log a message at a specific level

/// Log levels for `tiger_log!` macro.
#[repr(u32)]
pub enum LogLevel {
    Trace = 0,
    Debug = 1,
    Info = 2,
    Warn = 3,
    Error = 4,
}

/// Declare the plugin entry point and metadata.
///
/// This macro generates the required `tiger_plugin_init` and `tiger_plugin_destroy`
/// exports that the Tiger runtime calls during plugin lifecycle.
///
/// # Example
/// ```rust,ignore
/// tiger_plugin! {
///     name: "my-imei-hook",
///     version: "1.0.0",
///     init: my_init_fn,
/// }
///
/// fn my_init_fn() -> i32 {
///     // Plugin initialization logic
///     0 // return 0 for success
/// }
/// ```
#[macro_export]
macro_rules! tiger_plugin {
    (
        name: $name:expr,
        version: $version:expr,
        init: $init_fn:ident $(,)?
    ) => {
        /// Plugin name constant (available for introspection).
        #[no_mangle]
        pub static TIGER_PLUGIN_NAME: &str = $name;

        /// Plugin version constant.
        #[no_mangle]
        pub static TIGER_PLUGIN_VERSION: &str = $version;

        /// Plugin entry point — called by Tiger runtime on load.
        #[no_mangle]
        pub extern "C" fn tiger_plugin_init() -> i32 {
            $init_fn()
        }

        /// Plugin cleanup — called by Tiger runtime on unload.
        #[no_mangle]
        pub extern "C" fn tiger_plugin_destroy() {
            // Default: no-op. Override by providing a destroy function.
        }
    };

    (
        name: $name:expr,
        version: $version:expr,
        init: $init_fn:ident,
        destroy: $destroy_fn:ident $(,)?
    ) => {
        /// Plugin name constant.
        #[no_mangle]
        pub static TIGER_PLUGIN_NAME: &str = $name;

        /// Plugin version constant.
        #[no_mangle]
        pub static TIGER_PLUGIN_VERSION: &str = $version;

        /// Plugin entry point — called by Tiger runtime on load.
        #[no_mangle]
        pub extern "C" fn tiger_plugin_init() -> i32 {
            $init_fn()
        }

        /// Plugin cleanup — called by Tiger runtime on unload.
        #[no_mangle]
        pub extern "C" fn tiger_plugin_destroy() {
            $destroy_fn()
        }
    };
}

/// Register a hook on a Java method.
///
/// This macro constructs the hook definition JSON and calls `tiger_register_hook`
/// to register the handler with the Tiger runtime.
///
/// # Example
/// ```rust,ignore
/// tiger_hook! {
///     class = "android.telephony.TelephonyManager",
///     method = "getImei",
///     params = ["int"],
///     handler = my_imei_handler,
/// };
/// ```
///
/// The handler function must have the signature:
/// ```rust,ignore
/// extern "C" fn handler(
///     method_name_ptr: *const u8, method_name_len: u32,
///     args_ptr: *const u8, args_len: u32,
///     out_ptr: *mut u8, out_len: *mut u32,
/// ) -> i32;
/// ```
#[macro_export]
macro_rules! tiger_hook {
    (
        class = $class:expr,
        method = $method:expr,
        params = [$($param:expr),* $(,)?],
        handler = $handler:ident $(,)?
    ) => {{
        // Build hook definition as a simple JSON byte string.
        // Format: {"type":"method","class":"...","method":"...","params":["..."]}
        const CLASS: &str = $class;
        const METHOD: &str = $method;

        // We build a static hook definition string at compile time.
        // For no_std, we use a fixed-size buffer approach.
        let mut buf = [0u8; 512];
        let mut pos = 0usize;

        // Write: {"type":"method","class":"
        let prefix = b"{\"type\":\"method\",\"class\":\"";
        let mut i = 0;
        while i < prefix.len() && pos < buf.len() {
            buf[pos] = prefix[i];
            pos += 1;
            i += 1;
        }

        // Write class name
        let class_bytes = CLASS.as_bytes();
        i = 0;
        while i < class_bytes.len() && pos < buf.len() {
            buf[pos] = class_bytes[i];
            pos += 1;
            i += 1;
        }

        // Write: ","method":"
        let mid = b"\",\"method\":\"";
        i = 0;
        while i < mid.len() && pos < buf.len() {
            buf[pos] = mid[i];
            pos += 1;
            i += 1;
        }

        // Write method name
        let method_bytes = METHOD.as_bytes();
        i = 0;
        while i < method_bytes.len() && pos < buf.len() {
            buf[pos] = method_bytes[i];
            pos += 1;
            i += 1;
        }

        // Write: ","params":[
        let params_prefix = b"\",\"params\":[";
        i = 0;
        while i < params_prefix.len() && pos < buf.len() {
            buf[pos] = params_prefix[i];
            pos += 1;
            i += 1;
        }

        // Write params
        let params: &[&str] = &[$($param),*];
        let mut p = 0;
        while p < params.len() {
            if p > 0 && pos < buf.len() {
                buf[pos] = b',';
                pos += 1;
            }
            if pos < buf.len() {
                buf[pos] = b'"';
                pos += 1;
            }
            let param_bytes = params[p].as_bytes();
            i = 0;
            while i < param_bytes.len() && pos < buf.len() {
                buf[pos] = param_bytes[i];
                pos += 1;
                i += 1;
            }
            if pos < buf.len() {
                buf[pos] = b'"';
                pos += 1;
            }
            p += 1;
        }

        // Write: ]}
        let suffix = b"]}";
        i = 0;
        while i < suffix.len() && pos < buf.len() {
            buf[pos] = suffix[i];
            pos += 1;
            i += 1;
        }

        // Register the hook with the runtime
        // The handler function index is obtained via a function pointer cast.
        // In WASM, function references are table indices.
        $crate::tiger_hook_register(&buf[..pos], $handler as u32)
    }};
}

/// Register a hook on a Java static field (read interception).
///
/// # Example
/// ```rust,ignore
/// tiger_field_hook! {
///     class = "android.os.Build",
///     field = "MODEL",
///     handler = my_model_handler,
/// };
/// ```
#[macro_export]
macro_rules! tiger_field_hook {
    (
        class = $class:expr,
        field = $field:expr,
        handler = $handler:ident $(,)?
    ) => {{
        const CLASS: &str = $class;
        const FIELD: &str = $field;

        let mut buf = [0u8; 512];
        let mut pos = 0usize;

        // Write: {"type":"field","class":"
        let prefix = b"{\"type\":\"field\",\"class\":\"";
        let mut i = 0;
        while i < prefix.len() && pos < buf.len() {
            buf[pos] = prefix[i];
            pos += 1;
            i += 1;
        }

        // Write class name
        let class_bytes = CLASS.as_bytes();
        i = 0;
        while i < class_bytes.len() && pos < buf.len() {
            buf[pos] = class_bytes[i];
            pos += 1;
            i += 1;
        }

        // Write: ","field":"
        let mid = b"\",\"field\":\"";
        i = 0;
        while i < mid.len() && pos < buf.len() {
            buf[pos] = mid[i];
            pos += 1;
            i += 1;
        }

        // Write field name
        let field_bytes = FIELD.as_bytes();
        i = 0;
        while i < field_bytes.len() && pos < buf.len() {
            buf[pos] = field_bytes[i];
            pos += 1;
            i += 1;
        }

        // Write: "}
        let suffix = b"\"}";
        i = 0;
        while i < suffix.len() && pos < buf.len() {
            buf[pos] = suffix[i];
            pos += 1;
            i += 1;
        }

        $crate::tiger_hook_register(&buf[..pos], $handler as u32)
    }};
}

/// Log a message to the Tiger log system.
///
/// # Example
/// ```rust,ignore
/// tiger_log!(Info, "Plugin initialized successfully");
/// tiger_log!(Warn, "Unexpected value encountered");
/// tiger_log!(Error, "Failed to register hook");
/// ```
#[macro_export]
macro_rules! tiger_log {
    ($level:ident, $msg:expr) => {
        $crate::tiger_log_msg(
            $crate::macros::LogLevel::$level as u32,
            $msg.as_bytes(),
        )
    };
}
