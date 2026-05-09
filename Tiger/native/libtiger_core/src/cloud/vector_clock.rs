//! Vector clock implementation for conflict detection in cloud sync.
//!
//! Each device maintains a counter. When a profile is modified, the local
//! counter is incremented. On sync, vector clocks are compared:
//! - If one dominates the other → no conflict, fast-forward merge
//! - If neither dominates → conflict, user must resolve
//!
//! # Ordering Rules
//! - Clock A **dominates** Clock B iff for every device_id in B,
//!   A[device_id] >= B[device_id], and at least one is strictly greater.
//! - Clocks **conflict** iff neither dominates the other (concurrent modifications).
//! - Clocks are **equal** iff they have identical entries.
//!
//! # Example
//! ```
//! use libtiger_core::cloud::vector_clock::VectorClock;
//!
//! let mut clock_a = VectorClock::new();
//! clock_a.increment("device_1");
//! clock_a.increment("device_1");
//!
//! let mut clock_b = VectorClock::new();
//! clock_b.increment("device_2");
//!
//! // Neither dominates → conflict
//! assert!(clock_a.conflicts_with(&clock_b));
//!
//! // Merge resolves by taking max of each entry
//! clock_a.merge(&clock_b);
//! assert!(clock_a.dominates(&clock_b));
//! ```

use std::collections::HashMap;

use serde::{Deserialize, Serialize};

/// A vector clock for tracking causal ordering of events across devices.
///
/// Each entry maps a device ID to a monotonically increasing counter.
/// The clock captures the "happens-before" relationship between modifications
/// made on different devices.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct VectorClock {
    /// Map of device_id → logical timestamp (counter).
    clocks: HashMap<String, u64>,
}

impl VectorClock {
    /// Create a new empty vector clock.
    pub fn new() -> Self {
        Self {
            clocks: HashMap::new(),
        }
    }

    /// Increment the counter for the given device.
    ///
    /// This should be called whenever the local device modifies the profile.
    /// If the device has no entry yet, it starts at 1.
    ///
    /// # Arguments
    /// - `device_id`: Unique identifier for the device making the modification
    pub fn increment(&mut self, device_id: &str) {
        let counter = self.clocks.entry(device_id.to_string()).or_insert(0);
        *counter += 1;
    }

    /// Merge another vector clock into this one (point-wise maximum).
    ///
    /// After merging, this clock dominates or equals the other clock.
    /// This is used after conflict resolution to create a unified state.
    ///
    /// # Arguments
    /// - `other`: The vector clock to merge into this one
    pub fn merge(&mut self, other: &VectorClock) {
        for (device_id, &other_count) in &other.clocks {
            let entry = self.clocks.entry(device_id.clone()).or_insert(0);
            if other_count > *entry {
                *entry = other_count;
            }
        }
    }

    /// Check if this clock strictly dominates another clock.
    ///
    /// Clock A dominates Clock B iff:
    /// - For every device_id in B: A[device_id] >= B[device_id]
    /// - There exists at least one device_id where A[device_id] > B[device_id]
    ///   OR A has entries that B does not have (with value > 0)
    ///
    /// This means A represents a strictly later state than B.
    ///
    /// # Arguments
    /// - `other`: The clock to compare against
    ///
    /// # Returns
    /// `true` if this clock strictly dominates `other`.
    pub fn dominates(&self, other: &VectorClock) -> bool {
        // Check that self >= other for all entries in other
        for (device_id, &other_count) in &other.clocks {
            let self_count = self.clocks.get(device_id).copied().unwrap_or(0);
            if self_count < other_count {
                return false;
            }
        }

        // Check that self is strictly greater in at least one dimension
        // Either self has a higher count for some device in other,
        // or self has entries that other doesn't have (with count > 0)
        let strictly_greater = self.clocks.iter().any(|(device_id, &self_count)| {
            let other_count = other.clocks.get(device_id).copied().unwrap_or(0);
            self_count > other_count
        });

        strictly_greater
    }

    /// Check if this clock conflicts with another clock (concurrent modifications).
    ///
    /// Two clocks conflict iff neither dominates the other and they are not equal.
    /// This indicates that both devices made independent modifications that need
    /// user resolution.
    ///
    /// # Arguments
    /// - `other`: The clock to compare against
    ///
    /// # Returns
    /// `true` if the clocks represent concurrent (conflicting) states.
    pub fn conflicts_with(&self, other: &VectorClock) -> bool {
        if self == other {
            return false;
        }
        !self.dominates(other) && !other.dominates(self)
    }

    /// Get the counter value for a specific device.
    ///
    /// Returns 0 if the device has no entry in this clock.
    pub fn get(&self, device_id: &str) -> u64 {
        self.clocks.get(device_id).copied().unwrap_or(0)
    }

    /// Get all device IDs tracked by this clock.
    pub fn device_ids(&self) -> Vec<&str> {
        self.clocks.keys().map(|s| s.as_str()).collect()
    }

    /// Get the total number of devices tracked.
    pub fn len(&self) -> usize {
        self.clocks.len()
    }

    /// Check if the clock is empty (no events recorded).
    pub fn is_empty(&self) -> bool {
        self.clocks.is_empty()
    }

    /// Check if this clock is equal to or dominates another (i.e., not behind).
    ///
    /// Returns `true` if this clock is at least as up-to-date as `other`.
    pub fn is_at_least(&self, other: &VectorClock) -> bool {
        for (device_id, &other_count) in &other.clocks {
            let self_count = self.clocks.get(device_id).copied().unwrap_or(0);
            if self_count < other_count {
                return false;
            }
        }
        true
    }
}

impl Default for VectorClock {
    fn default() -> Self {
        Self::new()
    }
}

// ─── Unit Tests ─────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_new_creates_empty_clock() {
        let clock = VectorClock::new();
        assert!(clock.is_empty());
        assert_eq!(clock.len(), 0);
        assert_eq!(clock.get("any_device"), 0);
    }

    #[test]
    fn test_increment_creates_entry() {
        let mut clock = VectorClock::new();
        clock.increment("device_1");
        assert_eq!(clock.get("device_1"), 1);
        assert_eq!(clock.len(), 1);
    }

    #[test]
    fn test_increment_increases_counter() {
        let mut clock = VectorClock::new();
        clock.increment("device_1");
        clock.increment("device_1");
        clock.increment("device_1");
        assert_eq!(clock.get("device_1"), 3);
    }

    #[test]
    fn test_increment_multiple_devices() {
        let mut clock = VectorClock::new();
        clock.increment("device_1");
        clock.increment("device_2");
        clock.increment("device_1");
        assert_eq!(clock.get("device_1"), 2);
        assert_eq!(clock.get("device_2"), 1);
        assert_eq!(clock.len(), 2);
    }

    #[test]
    fn test_merge_takes_pointwise_maximum() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");
        clock_a.increment("device_1"); // device_1: 2

        let mut clock_b = VectorClock::new();
        clock_b.increment("device_1"); // device_1: 1
        clock_b.increment("device_2"); // device_2: 1

        clock_a.merge(&clock_b);
        assert_eq!(clock_a.get("device_1"), 2); // max(2, 1) = 2
        assert_eq!(clock_a.get("device_2"), 1); // max(0, 1) = 1
    }

    #[test]
    fn test_merge_with_empty_clock() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");

        let clock_b = VectorClock::new();
        clock_a.merge(&clock_b);

        assert_eq!(clock_a.get("device_1"), 1);
        assert_eq!(clock_a.len(), 1);
    }

    #[test]
    fn test_dominates_simple_case() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");
        clock_a.increment("device_1");

        let mut clock_b = VectorClock::new();
        clock_b.increment("device_1");

        assert!(clock_a.dominates(&clock_b));
        assert!(!clock_b.dominates(&clock_a));
    }

    #[test]
    fn test_dominates_with_extra_device() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");
        clock_a.increment("device_2");

        let mut clock_b = VectorClock::new();
        clock_b.increment("device_1");

        // A has device_2 that B doesn't → A dominates B
        assert!(clock_a.dominates(&clock_b));
        assert!(!clock_b.dominates(&clock_a));
    }

    #[test]
    fn test_dominates_equal_clocks_returns_false() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");

        let mut clock_b = VectorClock::new();
        clock_b.increment("device_1");

        // Equal clocks: neither dominates
        assert!(!clock_a.dominates(&clock_b));
        assert!(!clock_b.dominates(&clock_a));
    }

    #[test]
    fn test_dominates_empty_clock() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");

        let clock_b = VectorClock::new();

        // Non-empty dominates empty
        assert!(clock_a.dominates(&clock_b));
        // Empty does not dominate non-empty
        assert!(!clock_b.dominates(&clock_a));
    }

    #[test]
    fn test_empty_does_not_dominate_empty() {
        let clock_a = VectorClock::new();
        let clock_b = VectorClock::new();
        // Two empty clocks are equal, neither dominates
        assert!(!clock_a.dominates(&clock_b));
        assert!(!clock_b.dominates(&clock_a));
    }

    #[test]
    fn test_conflicts_with_concurrent_modifications() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");

        let mut clock_b = VectorClock::new();
        clock_b.increment("device_2");

        // Neither dominates → conflict
        assert!(clock_a.conflicts_with(&clock_b));
        assert!(clock_b.conflicts_with(&clock_a));
    }

    #[test]
    fn test_conflicts_with_no_conflict_when_dominated() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");
        clock_a.increment("device_1");

        let mut clock_b = VectorClock::new();
        clock_b.increment("device_1");

        // A dominates B → no conflict
        assert!(!clock_a.conflicts_with(&clock_b));
        assert!(!clock_b.conflicts_with(&clock_a));
    }

    #[test]
    fn test_conflicts_with_equal_clocks_no_conflict() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");

        let mut clock_b = VectorClock::new();
        clock_b.increment("device_1");

        // Equal → no conflict
        assert!(!clock_a.conflicts_with(&clock_b));
    }

    #[test]
    fn test_conflicts_with_complex_case() {
        // Device 1 modified on A, device 2 modified on B
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");
        clock_a.increment("device_1");
        clock_a.increment("device_2");

        let mut clock_b = VectorClock::new();
        clock_b.increment("device_1");
        clock_b.increment("device_2");
        clock_b.increment("device_2");

        // A: {d1:2, d2:1}, B: {d1:1, d2:2}
        // A has d1>B.d1, B has d2>A.d2 → conflict
        assert!(clock_a.conflicts_with(&clock_b));
    }

    #[test]
    fn test_merge_resolves_conflict() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");

        let mut clock_b = VectorClock::new();
        clock_b.increment("device_2");

        // Before merge: conflict
        assert!(clock_a.conflicts_with(&clock_b));

        // After merge: A dominates B
        clock_a.merge(&clock_b);
        assert!(clock_a.dominates(&clock_b));
        assert!(!clock_a.conflicts_with(&clock_b));
    }

    #[test]
    fn test_is_at_least() {
        let mut clock_a = VectorClock::new();
        clock_a.increment("device_1");
        clock_a.increment("device_1");

        let mut clock_b = VectorClock::new();
        clock_b.increment("device_1");

        assert!(clock_a.is_at_least(&clock_b));
        assert!(!clock_b.is_at_least(&clock_a));
    }

    #[test]
    fn test_serialization_roundtrip() {
        let mut clock = VectorClock::new();
        clock.increment("device_1");
        clock.increment("device_2");
        clock.increment("device_1");

        let json = serde_json::to_string(&clock).unwrap();
        let deserialized: VectorClock = serde_json::from_str(&json).unwrap();

        assert_eq!(clock, deserialized);
        assert_eq!(deserialized.get("device_1"), 2);
        assert_eq!(deserialized.get("device_2"), 1);
    }

    #[test]
    fn test_device_ids() {
        let mut clock = VectorClock::new();
        clock.increment("alpha");
        clock.increment("beta");
        clock.increment("gamma");

        let mut ids: Vec<&str> = clock.device_ids();
        ids.sort();
        assert_eq!(ids, vec!["alpha", "beta", "gamma"]);
    }
}
