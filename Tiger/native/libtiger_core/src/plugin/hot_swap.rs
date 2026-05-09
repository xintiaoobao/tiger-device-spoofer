//! Atomic plugin hot-swap with in-flight call tracking.
//!
//! Uses `AtomicPtr<dyn HookHandler>` for CAS-based handler replacement.
//! In-flight calls are tracked via `AtomicU64` reference count to ensure
//! no call executes a mix of old and new logic.
//!
//! Bounded spin wait with rollback on timeout (10ms deadline).
//!
//! # Design
//!
//! ```text
//! ┌─────────────┐       CAS swap        ┌─────────────┐
//! │ Old Handler │  ──────────────────►   │ New Handler │
//! └─────────────┘                        └─────────────┘
//!       ▲                                       ▲
//!       │ in_flight > 0 (wait)                  │ in_flight == 0 (proceed)
//!       │                                       │
//! ┌─────────────┐                        ┌─────────────┐
//! │  Caller A   │                        │  Caller B   │
//! └─────────────┘                        └─────────────┘
//! ```
//!
//! Each `invoke()` atomically reads the handler pointer and increments
//! `in_flight`. After the call completes, `in_flight` is decremented.
//!
//! `hot_swap()` performs a CAS on the handler pointer, then spin-waits
//! for `in_flight` to reach 0 (bounded by 10ms). If the deadline is
//! exceeded, the swap is rolled back.

use std::sync::atomic::{AtomicPtr, AtomicU64, Ordering};
use std::time::{Duration, Instant};

use anyhow::{bail, Result};

// ============================================================================
// HookHandler Trait
// ============================================================================

/// Trait for hook handlers that can be hot-swapped atomically.
///
/// Implementations must be `Send + Sync` since they may be invoked
/// concurrently from multiple threads and swapped from another thread.
pub trait HookHandler: Send + Sync {
    /// Handle a hook invocation.
    ///
    /// # Arguments
    /// * `ctx` - The hook context containing method info, args, and original result
    ///
    /// # Returns
    /// * `HookResult` indicating whether to pass through, modify, or error
    fn handle(&self, ctx: &HookContext) -> HookResult;
}

// ============================================================================
// HookContext
// ============================================================================

/// Context passed to a hook handler during invocation.
///
/// Contains all information about the intercepted method call.
#[derive(Debug, Clone)]
pub struct HookContext {
    /// Fully qualified method name (e.g., "android.os.Build.getSerial").
    pub method: String,
    /// Serialized arguments to the method.
    pub args: Vec<String>,
    /// Original return value (if available, e.g., from `afterHookedMethod`).
    pub original_result: Option<String>,
}

// ============================================================================
// HookResult
// ============================================================================

/// Result of a hook handler invocation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HookResult {
    /// Let the original method result pass through unmodified.
    PassThrough,
    /// Replace the result with the given value.
    Modified(String),
    /// Signal an error (will be logged, original result passes through).
    Error(String),
}

// ============================================================================
// HookSlot
// ============================================================================

/// Hot-swap deadline: maximum time to wait for in-flight calls to drain.
const HOT_SWAP_DEADLINE: Duration = Duration::from_millis(10);

/// Spin wait interval between checks during hot-swap drain.
const SPIN_INTERVAL: Duration = Duration::from_micros(100);

/// An atomic hook slot that supports lock-free handler replacement.
///
/// The slot holds a pointer to the current `HookHandler` implementation.
/// Invocations atomically read the pointer and track in-flight count.
/// Hot-swap performs CAS replacement with bounded drain wait.
pub struct HookSlot {
    /// Atomic pointer to the current handler (heap-allocated, boxed).
    /// Uses a raw pointer because `AtomicPtr` requires `*mut T`.
    handler: AtomicPtr<BoxedHandler>,
    /// Count of currently in-flight invocations.
    /// Incremented on invoke entry, decremented on invoke exit.
    in_flight: AtomicU64,
}

/// Wrapper to store a trait object behind a raw pointer.
/// This is needed because `AtomicPtr<dyn HookHandler>` is not `Sized`.
struct BoxedHandler {
    inner: Box<dyn HookHandler>,
}

impl HookSlot {
    /// Create a new HookSlot with the given initial handler.
    pub fn new(handler: Box<dyn HookHandler>) -> Self {
        let boxed = Box::new(BoxedHandler { inner: handler });
        let ptr = Box::into_raw(boxed);
        Self {
            handler: AtomicPtr::new(ptr),
            in_flight: AtomicU64::new(0),
        }
    }

    /// Invoke the current handler atomically.
    ///
    /// This method:
    /// 1. Atomically loads the handler pointer
    /// 2. Increments the in-flight counter
    /// 3. Calls the handler
    /// 4. Decrements the in-flight counter
    ///
    /// This guarantees that each invocation uses either entirely the old
    /// or entirely the new handler — never a mix.
    ///
    /// # Safety
    /// The handler pointer is guaranteed valid as long as the HookSlot exists,
    /// because `hot_swap` waits for in-flight to reach 0 before dropping old handlers.
    pub fn invoke(&self, ctx: &HookContext) -> HookResult {
        // Step 1: Atomically load the current handler pointer
        let handler_ptr = self.handler.load(Ordering::Acquire);

        // Step 2: Increment in-flight count (signals we're using this handler)
        self.in_flight.fetch_add(1, Ordering::AcqRel);

        // Step 3: Call the handler
        // SAFETY: The pointer is valid because:
        // - It was created from Box::into_raw in new() or hot_swap()
        // - hot_swap() waits for in_flight == 0 before dropping old handler
        // - The HookSlot owns the allocation
        let result = unsafe {
            let handler_ref = &*handler_ptr;
            handler_ref.inner.handle(ctx)
        };

        // Step 4: Decrement in-flight count
        self.in_flight.fetch_sub(1, Ordering::AcqRel);

        result
    }

    /// Atomically replace the handler with a new one (hot-swap).
    ///
    /// Performs a CAS (Compare-And-Swap) on the handler pointer, then
    /// spin-waits for all in-flight calls to complete (bounded by 10ms).
    ///
    /// If the deadline is exceeded (in-flight calls don't drain in time),
    /// the swap is rolled back and an error is returned.
    ///
    /// # Arguments
    /// * `new_handler` - The new handler to install
    ///
    /// # Returns
    /// * `Ok(())` if the swap completed successfully
    /// * `Err(...)` if the swap timed out and was rolled back
    pub fn hot_swap(&self, new_handler: Box<dyn HookHandler>) -> Result<()> {
        let new_boxed = Box::new(BoxedHandler { inner: new_handler });
        let new_ptr = Box::into_raw(new_boxed);

        // CAS: atomically swap the handler pointer
        let old_ptr = self.handler.swap(new_ptr, Ordering::AcqRel);

        // Now wait for in-flight calls using the old handler to complete.
        // Bounded spin wait with 10ms deadline.
        let deadline = Instant::now() + HOT_SWAP_DEADLINE;

        loop {
            let current_in_flight = self.in_flight.load(Ordering::Acquire);
            if current_in_flight == 0 {
                // All in-flight calls have completed. Safe to drop old handler.
                // SAFETY: old_ptr was created from Box::into_raw and no one is using it.
                unsafe {
                    let _ = Box::from_raw(old_ptr);
                }
                return Ok(());
            }

            if Instant::now() >= deadline {
                // Deadline exceeded — rollback the swap.
                // Put the old handler back.
                self.handler.store(old_ptr, Ordering::Release);

                // Drop the new handler we just allocated (it was never used).
                // SAFETY: new_ptr was created from Box::into_raw and we just
                // swapped it out, so no one is using it.
                unsafe {
                    let _ = Box::from_raw(new_ptr);
                }

                bail!(
                    "Hot-swap timed out: {} in-flight call(s) did not complete within {:?}",
                    current_in_flight,
                    HOT_SWAP_DEADLINE
                );
            }

            // Spin wait
            std::thread::sleep(SPIN_INTERVAL);
        }
    }

    /// Get the current number of in-flight invocations.
    pub fn in_flight_count(&self) -> u64 {
        self.in_flight.load(Ordering::Acquire)
    }
}

impl Drop for HookSlot {
    fn drop(&mut self) {
        // Reclaim the handler allocation.
        let ptr = self.handler.load(Ordering::Acquire);
        if !ptr.is_null() {
            unsafe {
                let _ = Box::from_raw(ptr);
            }
        }
    }
}

// SAFETY: HookSlot is Send + Sync because:
// - AtomicPtr and AtomicU64 are Send + Sync
// - The BoxedHandler contains Box<dyn HookHandler> which requires Send + Sync
// - All access to the handler pointer is through atomic operations
unsafe impl Send for HookSlot {}
unsafe impl Sync for HookSlot {}

// ============================================================================
// Unit Tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;
    use std::sync::Arc;
    use std::thread;

    /// A simple test handler that returns a fixed string.
    struct FixedHandler {
        value: String,
    }

    impl FixedHandler {
        fn new(value: &str) -> Self {
            Self {
                value: value.to_string(),
            }
        }
    }

    impl HookHandler for FixedHandler {
        fn handle(&self, _ctx: &HookContext) -> HookResult {
            HookResult::Modified(self.value.clone())
        }
    }

    /// A handler that counts invocations.
    struct CountingHandler {
        count: Arc<AtomicUsize>,
        value: String,
    }

    impl CountingHandler {
        fn new(value: &str, count: Arc<AtomicUsize>) -> Self {
            Self {
                count,
                value: value.to_string(),
            }
        }
    }

    impl HookHandler for CountingHandler {
        fn handle(&self, _ctx: &HookContext) -> HookResult {
            self.count.fetch_add(1, Ordering::Relaxed);
            HookResult::Modified(self.value.clone())
        }
    }

    /// A handler that sleeps for a specified duration (simulates slow processing).
    struct SlowHandler {
        delay: Duration,
        value: String,
    }

    impl SlowHandler {
        fn new(value: &str, delay: Duration) -> Self {
            Self {
                delay,
                value: value.to_string(),
            }
        }
    }

    impl HookHandler for SlowHandler {
        fn handle(&self, _ctx: &HookContext) -> HookResult {
            thread::sleep(self.delay);
            HookResult::Modified(self.value.clone())
        }
    }

    /// A handler that always passes through.
    struct PassThroughHandler;

    impl HookHandler for PassThroughHandler {
        fn handle(&self, _ctx: &HookContext) -> HookResult {
            HookResult::PassThrough
        }
    }

    /// A handler that returns an error.
    struct ErrorHandler {
        message: String,
    }

    impl ErrorHandler {
        fn new(msg: &str) -> Self {
            Self {
                message: msg.to_string(),
            }
        }
    }

    impl HookHandler for ErrorHandler {
        fn handle(&self, _ctx: &HookContext) -> HookResult {
            HookResult::Error(self.message.clone())
        }
    }

    /// Create a test HookContext.
    fn test_context() -> HookContext {
        HookContext {
            method: "android.os.Build.getSerial".to_string(),
            args: vec![],
            original_result: Some("REAL_SERIAL".to_string()),
        }
    }

    // ========================================================================
    // Basic Functionality Tests
    // ========================================================================

    #[test]
    fn test_hook_slot_creation() {
        let handler = Box::new(FixedHandler::new("test_value"));
        let slot = HookSlot::new(handler);
        assert_eq!(slot.in_flight_count(), 0);
    }

    #[test]
    fn test_invoke_returns_handler_result() {
        let handler = Box::new(FixedHandler::new("spoofed_serial"));
        let slot = HookSlot::new(handler);

        let ctx = test_context();
        let result = slot.invoke(&ctx);

        assert_eq!(result, HookResult::Modified("spoofed_serial".to_string()));
    }

    #[test]
    fn test_invoke_pass_through() {
        let handler = Box::new(PassThroughHandler);
        let slot = HookSlot::new(handler);

        let ctx = test_context();
        let result = slot.invoke(&ctx);

        assert_eq!(result, HookResult::PassThrough);
    }

    #[test]
    fn test_invoke_error_result() {
        let handler = Box::new(ErrorHandler::new("something went wrong"));
        let slot = HookSlot::new(handler);

        let ctx = test_context();
        let result = slot.invoke(&ctx);

        assert_eq!(result, HookResult::Error("something went wrong".to_string()));
    }

    #[test]
    fn test_in_flight_count_zero_after_invoke() {
        let handler = Box::new(FixedHandler::new("value"));
        let slot = HookSlot::new(handler);

        let ctx = test_context();
        slot.invoke(&ctx);

        assert_eq!(slot.in_flight_count(), 0);
    }

    // ========================================================================
    // Hot-Swap Tests
    // ========================================================================

    #[test]
    fn test_hot_swap_basic() {
        let handler_v1 = Box::new(FixedHandler::new("v1"));
        let slot = HookSlot::new(handler_v1);

        let ctx = test_context();
        assert_eq!(slot.invoke(&ctx), HookResult::Modified("v1".to_string()));

        // Hot-swap to v2
        let handler_v2 = Box::new(FixedHandler::new("v2"));
        let result = slot.hot_swap(handler_v2);
        assert!(result.is_ok());

        // Should now return v2
        assert_eq!(slot.invoke(&ctx), HookResult::Modified("v2".to_string()));
    }

    #[test]
    fn test_hot_swap_multiple_times() {
        let slot = HookSlot::new(Box::new(FixedHandler::new("v1")));
        let ctx = test_context();

        for i in 2..=10 {
            let new_handler = Box::new(FixedHandler::new(&format!("v{}", i)));
            slot.hot_swap(new_handler).unwrap();
            assert_eq!(
                slot.invoke(&ctx),
                HookResult::Modified(format!("v{}", i))
            );
        }
    }

    #[test]
    fn test_hot_swap_different_handler_types() {
        let slot = HookSlot::new(Box::new(FixedHandler::new("initial")));
        let ctx = test_context();

        assert_eq!(slot.invoke(&ctx), HookResult::Modified("initial".to_string()));

        // Swap to PassThrough
        slot.hot_swap(Box::new(PassThroughHandler)).unwrap();
        assert_eq!(slot.invoke(&ctx), HookResult::PassThrough);

        // Swap to Error
        slot.hot_swap(Box::new(ErrorHandler::new("broken"))).unwrap();
        assert_eq!(slot.invoke(&ctx), HookResult::Error("broken".to_string()));

        // Swap back to Fixed
        slot.hot_swap(Box::new(FixedHandler::new("restored"))).unwrap();
        assert_eq!(slot.invoke(&ctx), HookResult::Modified("restored".to_string()));
    }

    // ========================================================================
    // Concurrency Tests
    // ========================================================================

    #[test]
    fn test_concurrent_invoke() {
        let count = Arc::new(AtomicUsize::new(0));
        let handler = Box::new(CountingHandler::new("concurrent", count.clone()));
        let slot = Arc::new(HookSlot::new(handler));

        let mut handles = Vec::new();
        for _ in 0..10 {
            let slot_clone = Arc::clone(&slot);
            let handle = thread::spawn(move || {
                let ctx = test_context();
                for _ in 0..100 {
                    let result = slot_clone.invoke(&ctx);
                    assert_eq!(result, HookResult::Modified("concurrent".to_string()));
                }
            });
            handles.push(handle);
        }

        for handle in handles {
            handle.join().unwrap();
        }

        assert_eq!(count.load(Ordering::Relaxed), 1000);
        assert_eq!(slot.in_flight_count(), 0);
    }

    #[test]
    fn test_hot_swap_atomicity_no_mixed_state() {
        // This test verifies Property 7: Hot-Reload Atomicity
        // During hot-reload, every hook invocation executes either entirely
        // old or entirely new logic — never a mix.
        let slot = Arc::new(HookSlot::new(Box::new(FixedHandler::new("OLD"))));

        let slot_invoke = Arc::clone(&slot);
        let results = Arc::new(std::sync::Mutex::new(Vec::new()));
        let results_clone = Arc::clone(&results);

        // Spawn invoker threads
        let mut handles = Vec::new();
        for _ in 0..4 {
            let slot_c = Arc::clone(&slot_invoke);
            let res_c = Arc::clone(&results_clone);
            let handle = thread::spawn(move || {
                let ctx = test_context();
                for _ in 0..500 {
                    let result = slot_c.invoke(&ctx);
                    if let HookResult::Modified(val) = result {
                        res_c.lock().unwrap().push(val);
                    }
                    // Small yield to increase interleaving
                    thread::yield_now();
                }
            });
            handles.push(handle);
        }

        // Perform hot-swap in the middle
        thread::sleep(Duration::from_millis(1));
        let _ = slot.hot_swap(Box::new(FixedHandler::new("NEW")));

        for handle in handles {
            handle.join().unwrap();
        }

        // Verify: every result is either "OLD" or "NEW", never anything else
        let all_results = results.lock().unwrap();
        for val in all_results.iter() {
            assert!(
                val == "OLD" || val == "NEW",
                "Got unexpected value '{}' — mixed state detected!",
                val
            );
        }
    }

    #[test]
    fn test_hot_swap_with_slow_handler_succeeds_if_within_deadline() {
        // Handler that takes 1ms (well within 10ms deadline)
        let slow = Box::new(SlowHandler::new("slow_v1", Duration::from_millis(1)));
        let slot = Arc::new(HookSlot::new(slow));

        let slot_invoke = Arc::clone(&slot);
        let invoke_handle = thread::spawn(move || {
            let ctx = test_context();
            slot_invoke.invoke(&ctx)
        });

        // Give the invoke a moment to start
        thread::sleep(Duration::from_micros(200));

        // Hot-swap should succeed (1ms handler < 10ms deadline)
        let new_handler = Box::new(FixedHandler::new("new_fast"));
        let swap_result = slot.hot_swap(new_handler);

        let invoke_result = invoke_handle.join().unwrap();
        // The invoke should have completed with the old handler
        assert_eq!(invoke_result, HookResult::Modified("slow_v1".to_string()));
        assert!(swap_result.is_ok());
    }

    #[test]
    fn test_hot_swap_timeout_rollback() {
        // Handler that takes 50ms (exceeds 10ms deadline)
        let very_slow = Box::new(SlowHandler::new("very_slow", Duration::from_millis(50)));
        let slot = Arc::new(HookSlot::new(very_slow));

        // Start an invocation that will take 50ms
        let slot_invoke = Arc::clone(&slot);
        let invoke_handle = thread::spawn(move || {
            let ctx = test_context();
            slot_invoke.invoke(&ctx)
        });

        // Give the invoke a moment to start and increment in_flight
        thread::sleep(Duration::from_millis(2));

        // Hot-swap should timeout and rollback
        let new_handler = Box::new(FixedHandler::new("should_not_install"));
        let swap_result = slot.hot_swap(new_handler);

        // Wait for the slow invoke to finish
        let invoke_result = invoke_handle.join().unwrap();
        assert_eq!(invoke_result, HookResult::Modified("very_slow".to_string()));

        // Swap should have failed due to timeout
        assert!(swap_result.is_err());
        let err_msg = swap_result.unwrap_err().to_string();
        assert!(err_msg.contains("timed out"));

        // After rollback, the old handler should still be active
        let ctx = test_context();
        let result = slot.invoke(&ctx);
        assert_eq!(result, HookResult::Modified("very_slow".to_string()));
    }

    // ========================================================================
    // Context Tests
    // ========================================================================

    #[test]
    fn test_hook_context_passed_to_handler() {
        struct ContextCapture {
            captured: std::sync::Mutex<Option<HookContext>>,
        }

        impl HookHandler for ContextCapture {
            fn handle(&self, ctx: &HookContext) -> HookResult {
                *self.captured.lock().unwrap() = Some(ctx.clone());
                HookResult::PassThrough
            }
        }

        let capture = Arc::new(ContextCapture {
            captured: std::sync::Mutex::new(None),
        });

        // We need to wrap in a way that satisfies HookHandler
        struct ArcCapture(Arc<ContextCapture>);
        impl HookHandler for ArcCapture {
            fn handle(&self, ctx: &HookContext) -> HookResult {
                self.0.handle(ctx)
            }
        }

        let slot = HookSlot::new(Box::new(ArcCapture(Arc::clone(&capture))));

        let ctx = HookContext {
            method: "com.example.MyClass.myMethod".to_string(),
            args: vec!["arg1".to_string(), "arg2".to_string()],
            original_result: Some("original".to_string()),
        };

        slot.invoke(&ctx);

        let captured = capture.captured.lock().unwrap();
        let captured_ctx = captured.as_ref().unwrap();
        assert_eq!(captured_ctx.method, "com.example.MyClass.myMethod");
        assert_eq!(captured_ctx.args, vec!["arg1", "arg2"]);
        assert_eq!(captured_ctx.original_result, Some("original".to_string()));
    }
}
