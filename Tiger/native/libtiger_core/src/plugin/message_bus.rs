//! Inter-plugin message bus.
//!
//! Provides controlled communication between plugins via serialized messages.
//! Plugins cannot directly read/write each other's memory — all communication
//! goes through this message bus with serialization boundaries.
//!
//! Uses `std::sync::mpsc` channels for message delivery.
//! Each plugin subscribes to receive messages targeted at its ID.

use std::collections::HashMap;
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::RwLock;

use anyhow::{bail, Result};

// ============================================================================
// Message Types
// ============================================================================

/// A message sent between plugins via the message bus.
#[derive(Debug, Clone)]
pub struct Message {
    /// Source plugin ID (sender).
    pub source: String,
    /// Target plugin ID (recipient).
    pub target: String,
    /// Serialized payload bytes (opaque to the bus).
    pub payload: Vec<u8>,
}

// ============================================================================
// MessageBus
// ============================================================================

/// Inter-plugin message bus for controlled communication.
///
/// Each plugin registers a subscription (channel) identified by its plugin ID.
/// Messages are routed by target ID. No direct memory access between plugins.
///
/// Thread-safe: the subscriber map is protected by `RwLock`.
pub struct MessageBus {
    /// Map of plugin_id → list of senders for that plugin's channel(s).
    /// A plugin may have multiple subscribers (e.g., multiple handler threads).
    subscribers: RwLock<HashMap<String, Vec<Sender<Message>>>>,
}

impl MessageBus {
    /// Create a new empty message bus.
    pub fn new() -> Self {
        Self {
            subscribers: RwLock::new(HashMap::new()),
        }
    }

    /// Send a message to the target plugin.
    ///
    /// The message is delivered to all subscribers registered under `msg.target`.
    /// If the target plugin has no subscribers, the message is dropped and an
    /// error is returned.
    ///
    /// # Arguments
    /// * `msg` - The message to send (contains source, target, and payload)
    ///
    /// # Returns
    /// * `Ok(())` if the message was delivered to at least one subscriber
    /// * `Err(...)` if the target has no subscribers or all channels are closed
    pub fn send_message(&self, msg: Message) -> Result<()> {
        let subscribers = self.subscribers.read().map_err(|e| {
            anyhow::anyhow!("Failed to acquire read lock on message bus: {}", e)
        })?;

        let senders = match subscribers.get(&msg.target) {
            Some(senders) if !senders.is_empty() => senders,
            _ => {
                bail!(
                    "No subscribers for target plugin '{}' (message from '{}')",
                    msg.target,
                    msg.source
                );
            }
        };

        let mut delivered = 0;
        for sender in senders {
            if sender.send(msg.clone()).is_ok() {
                delivered += 1;
            }
        }

        if delivered == 0 {
            bail!(
                "All channels closed for target plugin '{}' (message from '{}')",
                msg.target,
                msg.source
            );
        }

        Ok(())
    }

    /// Subscribe a plugin to receive messages.
    ///
    /// Creates a new mpsc channel and registers the sender under the given
    /// plugin ID. Returns the receiver end for the plugin to poll.
    ///
    /// A plugin can subscribe multiple times (multiple receivers).
    ///
    /// # Arguments
    /// * `plugin_id` - The plugin ID to subscribe under
    ///
    /// # Returns
    /// * `Receiver<Message>` - The receiving end of the channel
    pub fn subscribe(&self, plugin_id: &str) -> Receiver<Message> {
        let (tx, rx) = mpsc::channel();

        let mut subscribers = self
            .subscribers
            .write()
            .unwrap_or_else(|e| e.into_inner());

        subscribers
            .entry(plugin_id.to_string())
            .or_insert_with(Vec::new)
            .push(tx);

        rx
    }

    /// Remove all subscriptions for a plugin.
    ///
    /// Drops all sender handles for the given plugin ID, which will cause
    /// any pending receivers to get `RecvError` on their next read.
    ///
    /// # Arguments
    /// * `plugin_id` - The plugin ID to unsubscribe
    pub fn unsubscribe(&self, plugin_id: &str) {
        let mut subscribers = self
            .subscribers
            .write()
            .unwrap_or_else(|e| e.into_inner());

        subscribers.remove(plugin_id);
    }

    /// Get the number of registered subscriber plugin IDs.
    pub fn subscriber_count(&self) -> usize {
        let subscribers = self
            .subscribers
            .read()
            .unwrap_or_else(|e| e.into_inner());
        subscribers.len()
    }

    /// Check if a specific plugin has active subscribers.
    pub fn has_subscriber(&self, plugin_id: &str) -> bool {
        let subscribers = self
            .subscribers
            .read()
            .unwrap_or_else(|e| e.into_inner());
        subscribers.contains_key(plugin_id)
    }
}

impl Default for MessageBus {
    fn default() -> Self {
        Self::new()
    }
}

// ============================================================================
// Unit Tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use std::thread;
    use std::time::Duration;

    #[test]
    fn test_message_bus_creation() {
        let bus = MessageBus::new();
        assert_eq!(bus.subscriber_count(), 0);
    }

    #[test]
    fn test_subscribe_creates_channel() {
        let bus = MessageBus::new();
        let _rx = bus.subscribe("plugin-a");
        assert_eq!(bus.subscriber_count(), 1);
        assert!(bus.has_subscriber("plugin-a"));
    }

    #[test]
    fn test_subscribe_multiple_plugins() {
        let bus = MessageBus::new();
        let _rx_a = bus.subscribe("plugin-a");
        let _rx_b = bus.subscribe("plugin-b");
        let _rx_c = bus.subscribe("plugin-c");
        assert_eq!(bus.subscriber_count(), 3);
    }

    #[test]
    fn test_send_message_to_subscriber() {
        let bus = MessageBus::new();
        let rx = bus.subscribe("target-plugin");

        let msg = Message {
            source: "sender-plugin".to_string(),
            target: "target-plugin".to_string(),
            payload: b"hello world".to_vec(),
        };

        let result = bus.send_message(msg);
        assert!(result.is_ok());

        // Receiver should get the message
        let received = rx.recv_timeout(Duration::from_millis(100));
        assert!(received.is_ok());
        let received_msg = received.unwrap();
        assert_eq!(received_msg.source, "sender-plugin");
        assert_eq!(received_msg.target, "target-plugin");
        assert_eq!(received_msg.payload, b"hello world");
    }

    #[test]
    fn test_send_message_no_subscriber() {
        let bus = MessageBus::new();

        let msg = Message {
            source: "sender".to_string(),
            target: "nonexistent".to_string(),
            payload: vec![1, 2, 3],
        };

        let result = bus.send_message(msg);
        assert!(result.is_err());
        assert!(result.unwrap_err().to_string().contains("No subscribers"));
    }

    #[test]
    fn test_send_multiple_messages() {
        let bus = MessageBus::new();
        let rx = bus.subscribe("receiver");

        for i in 0..5 {
            let msg = Message {
                source: "sender".to_string(),
                target: "receiver".to_string(),
                payload: vec![i as u8],
            };
            bus.send_message(msg).unwrap();
        }

        // All messages should be received in order
        for i in 0..5 {
            let received = rx.recv_timeout(Duration::from_millis(100)).unwrap();
            assert_eq!(received.payload, vec![i as u8]);
        }
    }

    #[test]
    fn test_unsubscribe_removes_plugin() {
        let bus = MessageBus::new();
        let _rx = bus.subscribe("plugin-a");
        assert!(bus.has_subscriber("plugin-a"));

        bus.unsubscribe("plugin-a");
        assert!(!bus.has_subscriber("plugin-a"));
        assert_eq!(bus.subscriber_count(), 0);
    }

    #[test]
    fn test_unsubscribe_nonexistent_is_noop() {
        let bus = MessageBus::new();
        bus.unsubscribe("nonexistent"); // Should not panic
        assert_eq!(bus.subscriber_count(), 0);
    }

    #[test]
    fn test_send_after_unsubscribe_fails() {
        let bus = MessageBus::new();
        let _rx = bus.subscribe("plugin-a");
        bus.unsubscribe("plugin-a");

        let msg = Message {
            source: "sender".to_string(),
            target: "plugin-a".to_string(),
            payload: vec![],
        };

        let result = bus.send_message(msg);
        assert!(result.is_err());
    }

    #[test]
    fn test_multiple_subscribers_same_plugin() {
        let bus = MessageBus::new();
        let rx1 = bus.subscribe("plugin-a");
        let rx2 = bus.subscribe("plugin-a");

        let msg = Message {
            source: "sender".to_string(),
            target: "plugin-a".to_string(),
            payload: b"broadcast".to_vec(),
        };

        bus.send_message(msg).unwrap();

        // Both receivers should get the message
        let m1 = rx1.recv_timeout(Duration::from_millis(100)).unwrap();
        let m2 = rx2.recv_timeout(Duration::from_millis(100)).unwrap();
        assert_eq!(m1.payload, b"broadcast");
        assert_eq!(m2.payload, b"broadcast");
    }

    #[test]
    fn test_message_isolation_between_plugins() {
        let bus = MessageBus::new();
        let rx_a = bus.subscribe("plugin-a");
        let rx_b = bus.subscribe("plugin-b");

        let msg = Message {
            source: "sender".to_string(),
            target: "plugin-a".to_string(),
            payload: b"only for A".to_vec(),
        };

        bus.send_message(msg).unwrap();

        // plugin-a should receive it
        let received = rx_a.recv_timeout(Duration::from_millis(100));
        assert!(received.is_ok());

        // plugin-b should NOT receive it
        let not_received = rx_b.recv_timeout(Duration::from_millis(50));
        assert!(not_received.is_err()); // Timeout = no message
    }

    #[test]
    fn test_dropped_receiver_channel_closed() {
        let bus = MessageBus::new();
        let rx = bus.subscribe("plugin-a");

        // Drop the receiver
        drop(rx);

        // Sending should fail (channel closed)
        let msg = Message {
            source: "sender".to_string(),
            target: "plugin-a".to_string(),
            payload: vec![],
        };

        let result = bus.send_message(msg);
        assert!(result.is_err());
        assert!(result.unwrap_err().to_string().contains("All channels closed"));
    }

    #[test]
    fn test_concurrent_send_receive() {
        let bus = Arc::new(MessageBus::new());
        let rx = bus.subscribe("worker");

        let bus_clone = Arc::clone(&bus);
        let sender_thread = thread::spawn(move || {
            for i in 0..100 {
                let msg = Message {
                    source: "producer".to_string(),
                    target: "worker".to_string(),
                    payload: vec![i as u8],
                };
                bus_clone.send_message(msg).unwrap();
            }
        });

        let receiver_thread = thread::spawn(move || {
            let mut received = Vec::new();
            for _ in 0..100 {
                match rx.recv_timeout(Duration::from_secs(2)) {
                    Ok(msg) => received.push(msg.payload[0]),
                    Err(_) => break,
                }
            }
            received
        });

        sender_thread.join().unwrap();
        let received = receiver_thread.join().unwrap();
        assert_eq!(received.len(), 100);

        // Messages should arrive in order (mpsc guarantees FIFO)
        for (i, &val) in received.iter().enumerate() {
            assert_eq!(val, i as u8);
        }
    }

    #[test]
    fn test_large_payload() {
        let bus = MessageBus::new();
        let rx = bus.subscribe("big-data");

        let large_payload = vec![0xAB; 1024 * 1024]; // 1 MB payload
        let msg = Message {
            source: "sender".to_string(),
            target: "big-data".to_string(),
            payload: large_payload.clone(),
        };

        bus.send_message(msg).unwrap();

        let received = rx.recv_timeout(Duration::from_millis(100)).unwrap();
        assert_eq!(received.payload.len(), 1024 * 1024);
        assert_eq!(received.payload, large_payload);
    }

    #[test]
    fn test_empty_payload() {
        let bus = MessageBus::new();
        let rx = bus.subscribe("empty");

        let msg = Message {
            source: "sender".to_string(),
            target: "empty".to_string(),
            payload: vec![],
        };

        bus.send_message(msg).unwrap();

        let received = rx.recv_timeout(Duration::from_millis(100)).unwrap();
        assert!(received.payload.is_empty());
    }
}
