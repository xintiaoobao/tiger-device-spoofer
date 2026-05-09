//! Call log generation correlated with contacts.
//!
//! Generates realistic call log entries with:
//! - Phone numbers drawn from generated contacts
//! - Duration: 20-180 seconds for answered calls, 0 for missed
//! - Types: incoming (拨入), outgoing (拨出), missed (未接)
//! - Timestamps: distributed within the past 30 days
//! - Natural patterns: more calls to family/colleagues, fewer to couriers

use rand::Rng;

use super::{CallLogEntry, CallType, Contact, ContactCategory};

/// Generate call log entries correlated with the given contacts.
///
/// Call distribution by contact category:
/// - Family: ~30% of calls (frequent contact)
/// - Colleagues: ~35% of calls (work-related)
/// - Clients: ~20% of calls
/// - Couriers: ~15% of calls (brief, often missed)
///
/// Call type distribution:
/// - Incoming: ~40%
/// - Outgoing: ~40%
/// - Missed: ~20%
///
/// # Arguments
/// - `contacts`: Generated contacts (phone numbers drawn from here)
/// - `count`: Number of call log entries (clamped to 30-100)
/// - `base_timestamp_ms`: Current time in milliseconds since epoch
/// - `rng`: Random number generator
pub fn generate_call_log<R: Rng>(
    contacts: &[Contact],
    count: usize,
    base_timestamp_ms: i64,
    rng: &mut R,
) -> Vec<CallLogEntry> {
    let count = count.clamp(30, 100);
    let mut entries = Vec::with_capacity(count);

    // 30 days in milliseconds
    let thirty_days_ms: i64 = 30 * 24 * 60 * 60 * 1000;

    // Separate contacts by category for weighted selection
    let family: Vec<&Contact> = contacts.iter()
        .filter(|c| c.category == ContactCategory::Family)
        .collect();
    let colleagues: Vec<&Contact> = contacts.iter()
        .filter(|c| c.category == ContactCategory::Colleague)
        .collect();
    let clients: Vec<&Contact> = contacts.iter()
        .filter(|c| c.category == ContactCategory::Client)
        .collect();
    let couriers: Vec<&Contact> = contacts.iter()
        .filter(|c| c.category == ContactCategory::Courier)
        .collect();

    for _ in 0..count {
        // Weighted category selection
        let contact = match rng.gen_range(0..100) {
            0..=29 if !family.is_empty() => {
                family[rng.gen_range(0..family.len())]
            }
            30..=64 if !colleagues.is_empty() => {
                colleagues[rng.gen_range(0..colleagues.len())]
            }
            65..=84 if !clients.is_empty() => {
                clients[rng.gen_range(0..clients.len())]
            }
            _ if !couriers.is_empty() => {
                couriers[rng.gen_range(0..couriers.len())]
            }
            _ => {
                // Fallback: pick any contact
                &contacts[rng.gen_range(0..contacts.len())]
            }
        };

        // Determine call type
        let call_type = match rng.gen_range(0..100) {
            0..=39 => CallType::Incoming,
            40..=79 => CallType::Outgoing,
            _ => CallType::Missed,
        };

        // Duration: 20-180s for answered calls, 0 for missed
        let duration_seconds = match call_type {
            CallType::Missed => 0,
            CallType::Incoming | CallType::Outgoing => {
                // Courier calls tend to be shorter
                match contact.category {
                    ContactCategory::Courier => rng.gen_range(20..60),
                    ContactCategory::Family => rng.gen_range(30..180),
                    ContactCategory::Colleague => rng.gen_range(20..120),
                    ContactCategory::Client => rng.gen_range(30..150),
                }
            }
        };

        // Random timestamp within past 30 days
        let offset_ms = rng.gen_range(0..thirty_days_ms);
        let timestamp_ms = base_timestamp_ms - offset_ms;

        entries.push(CallLogEntry {
            phone: contact.phone.clone(),
            name: Some(contact.name.clone()),
            call_type,
            duration_seconds,
            timestamp_ms,
        });
    }

    // Sort by timestamp (newest first)
    entries.sort_by(|a, b| b.timestamp_ms.cmp(&a.timestamp_ms));
    entries
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::random_data::contacts::generate_contacts;
    use rand::SeedableRng;
    use rand::rngs::StdRng;

    fn make_test_contacts() -> Vec<Contact> {
        let mut rng = StdRng::seed_from_u64(42);
        generate_contacts(50, &mut rng)
    }

    #[test]
    fn test_generate_call_log_count() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let entries = generate_call_log(&contacts, 50, base_ts, &mut rng);
        assert_eq!(entries.len(), 50);
    }

    #[test]
    fn test_generate_call_log_clamps_minimum() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let entries = generate_call_log(&contacts, 5, base_ts, &mut rng);
        assert_eq!(entries.len(), 30); // Clamped to 30
    }

    #[test]
    fn test_generate_call_log_clamps_maximum() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let entries = generate_call_log(&contacts, 500, base_ts, &mut rng);
        assert_eq!(entries.len(), 100); // Clamped to 100
    }

    #[test]
    fn test_generate_call_log_phones_from_contacts() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let entries = generate_call_log(&contacts, 50, base_ts, &mut rng);
        let contact_phones: std::collections::HashSet<&str> =
            contacts.iter().map(|c| c.phone.as_str()).collect();

        for entry in &entries {
            assert!(
                contact_phones.contains(entry.phone.as_str()),
                "Call log phone {} not in contacts",
                entry.phone
            );
        }
    }

    #[test]
    fn test_generate_call_log_has_all_types() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let entries = generate_call_log(&contacts, 100, base_ts, &mut rng);

        let has_incoming = entries.iter().any(|e| e.call_type == CallType::Incoming);
        let has_outgoing = entries.iter().any(|e| e.call_type == CallType::Outgoing);
        let has_missed = entries.iter().any(|e| e.call_type == CallType::Missed);

        assert!(has_incoming);
        assert!(has_outgoing);
        assert!(has_missed);
    }

    #[test]
    fn test_missed_calls_have_zero_duration() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let entries = generate_call_log(&contacts, 100, base_ts, &mut rng);

        for entry in &entries {
            if entry.call_type == CallType::Missed {
                assert_eq!(entry.duration_seconds, 0);
            }
        }
    }

    #[test]
    fn test_answered_calls_have_valid_duration() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let entries = generate_call_log(&contacts, 100, base_ts, &mut rng);

        for entry in &entries {
            match entry.call_type {
                CallType::Incoming | CallType::Outgoing => {
                    assert!(
                        entry.duration_seconds >= 20 && entry.duration_seconds <= 180,
                        "Duration {} out of range [20, 180]",
                        entry.duration_seconds
                    );
                }
                CallType::Missed => {}
            }
        }
    }

    #[test]
    fn test_generate_call_log_timestamps_in_past_30_days() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;
        let thirty_days_ms: i64 = 30 * 24 * 60 * 60 * 1000;

        let entries = generate_call_log(&contacts, 50, base_ts, &mut rng);

        for entry in &entries {
            assert!(entry.timestamp_ms <= base_ts);
            assert!(entry.timestamp_ms >= base_ts - thirty_days_ms);
        }
    }

    #[test]
    fn test_generate_call_log_sorted_by_timestamp_desc() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let entries = generate_call_log(&contacts, 50, base_ts, &mut rng);

        for window in entries.windows(2) {
            assert!(window[0].timestamp_ms >= window[1].timestamp_ms);
        }
    }

    #[test]
    fn test_generate_call_log_entries_have_names() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let entries = generate_call_log(&contacts, 50, base_ts, &mut rng);

        for entry in &entries {
            assert!(entry.name.is_some());
            assert!(!entry.name.as_ref().unwrap().is_empty());
        }
    }
}
