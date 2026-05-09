//! Security error types for the anti-debug and anti-tamper subsystem.

use std::time::Duration;
use thiserror::Error;

/// Errors raised by the security module when a violation is detected.
#[derive(Debug, Error)]
pub enum SecurityError {
    /// A debugger (ptrace, gdb, lldb) was detected attached to this process.
    #[error("debugger detected: {0}")]
    DebuggerDetected(&'static str),

    /// Frida instrumentation framework artifacts were found in the process.
    #[error("frida detected: {0}")]
    FridaDetected(String),

    /// Binary integrity check failed — .text section has been modified.
    #[error("tamper detected: {0}")]
    TamperDetected(String),

    /// Failed to read /proc/self/status or /proc/self/maps.
    #[error("failed to read proc filesystem")]
    ProcReadFailed,

    /// Execution timing anomaly detected — possible single-step debugging.
    #[error("timing anomaly: measured {0:?} exceeds threshold")]
    TimingAnomaly(Duration),
}
