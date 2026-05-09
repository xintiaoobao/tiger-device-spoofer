//! Random user data generation module.
//!
//! Generates realistic fake user data for populating device profiles with
//! believable usage traces. Supports:
//! - **Contacts**: Chinese name templates with categories (家人/同事/客户/快递员)
//! - **Phone numbers**: Valid Chinese mobile numbers (130-189 segments, 11 digits)
//! - **SMS messages**: Template-based (验证码/快递通知/账单提醒/营销短信/订单确认)
//! - **Call logs**: Correlated with contacts, realistic duration/type/timestamps
//!
//! # Design Principles
//! - All generated phone numbers are consistent across contacts, SMS, and call logs
//! - Timestamps are distributed naturally within the past 30 days
//! - Templates produce varied but realistic content
//! - Categories reflect real Chinese mobile usage patterns

pub mod contacts;
pub mod phone;
pub mod sms;
pub mod call_log;

use serde::{Deserialize, Serialize};

/// A generated contact entry.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Contact {
    /// Display name (e.g., "妈妈", "王总", "顺丰小哥")
    pub name: String,
    /// Phone number (11 digits, e.g., "13812345678")
    pub phone: String,
    /// Contact category
    pub category: ContactCategory,
}

/// Contact category for realistic grouping.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ContactCategory {
    /// 家人 (Family): 妈妈, 爸爸, 老婆/老公, 姐姐, 哥哥, etc.
    Family,
    /// 同事 (Colleagues): 王总, HR-Joy, 李经理, etc.
    Colleague,
    /// 客户 (Clients): 张先生, 李女士, etc.
    Client,
    /// 快递员 (Couriers): 顺丰小哥, 京东快递, 中通快递, etc.
    Courier,
}

/// A generated SMS message.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SmsMessage {
    /// Phone number of the sender/recipient.
    pub phone: String,
    /// Message body text.
    pub body: String,
    /// SMS type (received or sent).
    pub sms_type: SmsType,
    /// Timestamp in milliseconds since epoch.
    pub timestamp_ms: i64,
    /// SMS template category.
    pub category: SmsCategory,
}

/// SMS direction type.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum SmsType {
    /// Received (inbox).
    Received,
    /// Sent (outbox).
    Sent,
}

/// SMS content category.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum SmsCategory {
    /// 验证码 (Verification code, 6 digits)
    VerificationCode,
    /// 快递通知 (Delivery notification)
    DeliveryNotice,
    /// 账单提醒 (Bill reminder)
    BillReminder,
    /// 营销短信 (Marketing/promotional)
    Marketing,
    /// 订单确认 (Order confirmation)
    OrderConfirmation,
}

/// A generated call log entry.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CallLogEntry {
    /// Phone number of the other party.
    pub phone: String,
    /// Contact name (if in contacts).
    pub name: Option<String>,
    /// Call type.
    pub call_type: CallType,
    /// Call duration in seconds (0 for missed calls).
    pub duration_seconds: u32,
    /// Timestamp in milliseconds since epoch.
    pub timestamp_ms: i64,
}

/// Call direction/type.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum CallType {
    /// 拨入 (Incoming answered call)
    Incoming,
    /// 拨出 (Outgoing call)
    Outgoing,
    /// 未接 (Missed call)
    Missed,
}

/// Configuration for random data generation.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GenerateConfig {
    /// Number of contacts to generate (50-200).
    pub contact_count: usize,
    /// Number of SMS messages to generate (100-500).
    pub sms_count: usize,
    /// Number of call log entries to generate (30-100).
    pub call_log_count: usize,
    /// Base timestamp (now) in milliseconds since epoch.
    pub base_timestamp_ms: i64,
}

impl Default for GenerateConfig {
    fn default() -> Self {
        Self {
            contact_count: 100,
            sms_count: 200,
            call_log_count: 50,
            base_timestamp_ms: chrono::Utc::now().timestamp_millis(),
        }
    }
}

/// Result of a complete random data generation run.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GeneratedData {
    /// Generated contacts.
    pub contacts: Vec<Contact>,
    /// Generated SMS messages (phone numbers correlate with contacts).
    pub sms_messages: Vec<SmsMessage>,
    /// Generated call log entries (phone numbers correlate with contacts).
    pub call_log: Vec<CallLogEntry>,
}

/// Generate a complete set of correlated random user data.
///
/// All phone numbers in SMS and call logs are drawn from the generated contacts,
/// ensuring cross-data consistency (Requirement 16.6).
pub fn generate_all(config: &GenerateConfig) -> GeneratedData {
    let mut rng = rand::thread_rng();

    // Step 1: Generate contacts
    let contacts = contacts::generate_contacts(config.contact_count, &mut rng);

    // Step 2: Generate SMS correlated with contacts
    let sms_messages = sms::generate_sms(
        &contacts,
        config.sms_count,
        config.base_timestamp_ms,
        &mut rng,
    );

    // Step 3: Generate call log correlated with contacts
    let call_log = call_log::generate_call_log(
        &contacts,
        config.call_log_count,
        config.base_timestamp_ms,
        &mut rng,
    );

    GeneratedData {
        contacts,
        sms_messages,
        call_log,
    }
}

// ─── Unit Tests ─────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_generate_all_default_config() {
        let config = GenerateConfig {
            contact_count: 50,
            sms_count: 100,
            call_log_count: 30,
            base_timestamp_ms: 1700000000000,
        };

        let data = generate_all(&config);

        assert_eq!(data.contacts.len(), 50);
        assert_eq!(data.sms_messages.len(), 100);
        assert_eq!(data.call_log.len(), 30);
    }

    #[test]
    fn test_generate_all_phone_consistency() {
        let config = GenerateConfig {
            contact_count: 50,
            sms_count: 100,
            call_log_count: 30,
            base_timestamp_ms: 1700000000000,
        };

        let data = generate_all(&config);

        // Collect all contact phone numbers
        let contact_phones: std::collections::HashSet<&str> =
            data.contacts.iter().map(|c| c.phone.as_str()).collect();

        // All SMS phone numbers must be in contacts
        for sms in &data.sms_messages {
            assert!(
                contact_phones.contains(sms.phone.as_str()),
                "SMS phone {} not found in contacts",
                sms.phone
            );
        }

        // All call log phone numbers must be in contacts
        for call in &data.call_log {
            assert!(
                contact_phones.contains(call.phone.as_str()),
                "Call log phone {} not found in contacts",
                call.phone
            );
        }
    }

    #[test]
    fn test_generate_all_timestamps_reasonable() {
        let base_ts = 1700000000000i64;
        let thirty_days_ms: i64 = 30 * 24 * 60 * 60 * 1000;

        let config = GenerateConfig {
            contact_count: 50,
            sms_count: 100,
            call_log_count: 30,
            base_timestamp_ms: base_ts,
        };

        let data = generate_all(&config);

        for sms in &data.sms_messages {
            assert!(sms.timestamp_ms <= base_ts);
            assert!(sms.timestamp_ms >= base_ts - thirty_days_ms);
        }

        for call in &data.call_log {
            assert!(call.timestamp_ms <= base_ts);
            assert!(call.timestamp_ms >= base_ts - thirty_days_ms);
        }
    }

    #[test]
    fn test_generate_config_default() {
        let config = GenerateConfig::default();
        assert_eq!(config.contact_count, 100);
        assert_eq!(config.sms_count, 200);
        assert_eq!(config.call_log_count, 50);
        assert!(config.base_timestamp_ms > 0);
    }

    #[test]
    fn test_serialization_roundtrip() {
        let config = GenerateConfig {
            contact_count: 50,
            sms_count: 100,
            call_log_count: 30,
            base_timestamp_ms: 1700000000000,
        };

        let data = generate_all(&config);
        let json = serde_json::to_string(&data).unwrap();
        let parsed: GeneratedData = serde_json::from_str(&json).unwrap();

        assert_eq!(parsed.contacts.len(), data.contacts.len());
        assert_eq!(parsed.sms_messages.len(), data.sms_messages.len());
        assert_eq!(parsed.call_log.len(), data.call_log.len());
    }
}
