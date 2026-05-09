//! SMS message generation with Chinese templates.
//!
//! Template categories:
//! - 验证码 (Verification codes): 6-digit codes from various services
//! - 快递通知 (Delivery notifications): package status updates
//! - 账单提醒 (Bill reminders): payment due notices
//! - 营销短信 (Marketing): promotional messages
//! - 订单确认 (Order confirmations): purchase confirmations

use rand::Rng;

use super::{Contact, SmsCategory, SmsMessage, SmsType};

/// Verification code SMS templates.
/// `{}` is replaced with a 6-digit code.
const VERIFICATION_TEMPLATES: &[&str] = &[
    "【支付宝】验证码{}，您正在登录，15分钟内有效。",
    "【微信】{}为您的登录验证码，请于5分钟内填写。",
    "【京东】您的验证码为{}，请勿泄露给他人。",
    "【淘宝】验证码{}，您正在进行身份验证，打死不告诉别人！",
    "【美团】您的验证码是{}，5分钟内有效，请勿告知他人。",
    "【抖音】验证码{}，用于手机登录，5分钟内有效。",
    "【滴滴出行】您的验证码为{}，请在3分钟内使用。",
    "【中国银行】您的动态验证码为{}，请勿向任何人透露。",
    "【招商银行】验证码{}，您正在进行转账操作，切勿告知他人。",
    "【12306】您的验证码是{}，请在5分钟内完成验证。",
];

/// Delivery notification SMS templates.
const DELIVERY_TEMPLATES: &[&str] = &[
    "【顺丰速运】您的快递已到达{}驿站，取件码{}，请及时取件。",
    "【京东物流】您的包裹正在派送中，预计今天送达，请保持电话畅通。",
    "【菜鸟裹裹】您有一个包裹已签收，签收人：本人。",
    "【中通快递】您的快递已放入丰巢柜，取件码{}，24小时内免费。",
    "【圆通速递】您的包裹已到达{}网点，请凭短信取件。",
    "【韵达快递】您有一个包裹正在派送，如需改地址请回复1。",
    "【极兔速递】您的快递已签收，如有问题请联系快递员。",
    "【申通快递】您的包裹预计明天到达，届时会电话联系您。",
];

/// Bill reminder SMS templates.
const BILL_TEMPLATES: &[&str] = &[
    "【招商银行】您的信用卡本期账单金额{}元，还款日为{}号，请按时还款。",
    "【中国移动】您本月话费{}元，余额{}元，如需充值请回复CZ。",
    "【支付宝】您的花呗本月待还{}元，最后还款日{}号。",
    "【微信支付】您的微粒贷本期应还{}元，请于{}号前还款。",
    "【中国电信】尊敬的用户，您本月账单{}元已出，请及时缴费。",
    "【水务集团】您户本月水费{}元，请于月底前缴纳。",
    "【国家电网】您本月电费{}元，余额不足请及时充值。",
];

/// Marketing SMS templates.
const MARKETING_TEMPLATES: &[&str] = &[
    "【天猫】双11狂欢节！全场满300减50，限时抢购>>退订回T",
    "【拼多多】恭喜您获得专属优惠券！满100减30，点击领取>>退订回T",
    "【美团外卖】午餐时间到！下单立减5元，新用户首单免配送费>>退订回T",
    "【饿了么】会员专享：今日下单满25减8，快来看看>>退订回T",
    "【京东】您关注的商品降价了！限时特惠，库存紧张>>退订回T",
    "【唯品会】品牌特卖！全场2折起，新品上线>>退订回T",
    "【瑞幸咖啡】本周特惠：生椰拿铁9.9元，到店自取>>退订回T",
    "【麦当劳】会员日！巨无霸套餐立减10元，限今日>>退订回T",
];

/// Order confirmation SMS templates.
const ORDER_TEMPLATES: &[&str] = &[
    "【淘宝】您的订单已发货，快递单号{}，预计3天内送达。",
    "【京东】订单已确认，商品将于明天送达，请注意查收。",
    "【美团】您的外卖订单已接单，骑手正在赶来，预计{}分钟送达。",
    "【滴滴出行】行程已结束，本次费用{}元，感谢使用。",
    "【12306】您已成功购买{}次列车票，请提前到站。",
    "【携程旅行】酒店预订成功！入住日期{}，退房日期{}。",
    "【大众点评】您的预约已确认，{}，请准时到店。",
];

/// Generate SMS messages correlated with the given contacts.
///
/// Messages are distributed across categories:
/// - ~20% Verification codes
/// - ~20% Delivery notifications
/// - ~15% Bill reminders
/// - ~25% Marketing
/// - ~20% Order confirmations
///
/// Timestamps are randomly distributed within the past 30 days.
///
/// # Arguments
/// - `contacts`: Generated contacts (phone numbers drawn from here)
/// - `count`: Number of SMS messages to generate (clamped to 100-500)
/// - `base_timestamp_ms`: Current time in milliseconds since epoch
/// - `rng`: Random number generator
pub fn generate_sms<R: Rng>(
    contacts: &[Contact],
    count: usize,
    base_timestamp_ms: i64,
    rng: &mut R,
) -> Vec<SmsMessage> {
    let count = count.clamp(100, 500);
    let mut messages = Vec::with_capacity(count);

    // 30 days in milliseconds
    let thirty_days_ms: i64 = 30 * 24 * 60 * 60 * 1000;

    for _ in 0..count {
        // Pick a random category
        let category = match rng.gen_range(0..100) {
            0..=19 => SmsCategory::VerificationCode,
            20..=39 => SmsCategory::DeliveryNotice,
            40..=54 => SmsCategory::BillReminder,
            55..=79 => SmsCategory::Marketing,
            _ => SmsCategory::OrderConfirmation,
        };

        // Pick a phone number from contacts
        let contact_idx = rng.gen_range(0..contacts.len());
        let phone = contacts[contact_idx].phone.clone();

        // Generate message body
        let body = generate_body(category, rng);

        // Random timestamp within past 30 days
        let offset_ms = rng.gen_range(0..thirty_days_ms);
        let timestamp_ms = base_timestamp_ms - offset_ms;

        // Most SMS are received (verification, delivery, bills, marketing)
        // Some are sent (order confirmations sometimes)
        let sms_type = match category {
            SmsCategory::Marketing | SmsCategory::VerificationCode
            | SmsCategory::DeliveryNotice | SmsCategory::BillReminder => SmsType::Received,
            SmsCategory::OrderConfirmation => {
                if rng.gen_bool(0.7) {
                    SmsType::Received
                } else {
                    SmsType::Sent
                }
            }
        };

        messages.push(SmsMessage {
            phone,
            body,
            sms_type,
            timestamp_ms,
            category,
        });
    }

    // Sort by timestamp (newest first)
    messages.sort_by(|a, b| b.timestamp_ms.cmp(&a.timestamp_ms));
    messages
}

/// Generate a message body for the given category.
fn generate_body<R: Rng>(category: SmsCategory, rng: &mut R) -> String {
    match category {
        SmsCategory::VerificationCode => {
            let template = VERIFICATION_TEMPLATES[rng.gen_range(0..VERIFICATION_TEMPLATES.len())];
            let code: u32 = rng.gen_range(100_000..999_999);
            template.replace("{}", &code.to_string())
        }
        SmsCategory::DeliveryNotice => {
            let template = DELIVERY_TEMPLATES[rng.gen_range(0..DELIVERY_TEMPLATES.len())];
            let pickup_code: u32 = rng.gen_range(1000..9999);
            let station_names = ["小区", "公司楼下", "学校门口", "超市旁"];
            let station = station_names[rng.gen_range(0..station_names.len())];
            template
                .replacen("{}", station, 1)
                .replacen("{}", &pickup_code.to_string(), 1)
        }
        SmsCategory::BillReminder => {
            let template = BILL_TEMPLATES[rng.gen_range(0..BILL_TEMPLATES.len())];
            let amount: f64 = rng.gen_range(10.0..5000.0);
            let day: u32 = rng.gen_range(1..28);
            template
                .replacen("{}", &format!("{:.2}", amount), 1)
                .replacen("{}", &day.to_string(), 1)
        }
        SmsCategory::Marketing => {
            MARKETING_TEMPLATES[rng.gen_range(0..MARKETING_TEMPLATES.len())].to_string()
        }
        SmsCategory::OrderConfirmation => {
            let template = ORDER_TEMPLATES[rng.gen_range(0..ORDER_TEMPLATES.len())];
            let tracking = format!("SF{}", rng.gen_range(1_000_000_000u64..9_999_999_999));
            let minutes: u32 = rng.gen_range(15..45);
            let amount: f64 = rng.gen_range(5.0..200.0);
            let date = format!("{}月{}日", rng.gen_range(1..13), rng.gen_range(1..29));
            template
                .replacen("{}", &tracking, 1)
                .replacen("{}", &minutes.to_string(), 1)
                .replacen("{}", &format!("{:.1}", amount), 1)
                .replacen("{}", &date, 1)
        }
    }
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
    fn test_generate_sms_count() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let messages = generate_sms(&contacts, 200, base_ts, &mut rng);
        assert_eq!(messages.len(), 200);
    }

    #[test]
    fn test_generate_sms_clamps_minimum() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let messages = generate_sms(&contacts, 10, base_ts, &mut rng);
        assert_eq!(messages.len(), 100); // Clamped to 100
    }

    #[test]
    fn test_generate_sms_phones_from_contacts() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let messages = generate_sms(&contacts, 100, base_ts, &mut rng);
        let contact_phones: std::collections::HashSet<&str> =
            contacts.iter().map(|c| c.phone.as_str()).collect();

        for msg in &messages {
            assert!(
                contact_phones.contains(msg.phone.as_str()),
                "SMS phone {} not in contacts",
                msg.phone
            );
        }
    }

    #[test]
    fn test_generate_sms_timestamps_in_past_30_days() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;
        let thirty_days_ms: i64 = 30 * 24 * 60 * 60 * 1000;

        let messages = generate_sms(&contacts, 100, base_ts, &mut rng);

        for msg in &messages {
            assert!(msg.timestamp_ms <= base_ts);
            assert!(msg.timestamp_ms >= base_ts - thirty_days_ms);
        }
    }

    #[test]
    fn test_generate_sms_has_all_categories() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let messages = generate_sms(&contacts, 500, base_ts, &mut rng);

        let has_verification = messages.iter().any(|m| m.category == SmsCategory::VerificationCode);
        let has_delivery = messages.iter().any(|m| m.category == SmsCategory::DeliveryNotice);
        let has_bill = messages.iter().any(|m| m.category == SmsCategory::BillReminder);
        let has_marketing = messages.iter().any(|m| m.category == SmsCategory::Marketing);
        let has_order = messages.iter().any(|m| m.category == SmsCategory::OrderConfirmation);

        assert!(has_verification);
        assert!(has_delivery);
        assert!(has_bill);
        assert!(has_marketing);
        assert!(has_order);
    }

    #[test]
    fn test_generate_sms_sorted_by_timestamp_desc() {
        let contacts = make_test_contacts();
        let mut rng = StdRng::seed_from_u64(123);
        let base_ts = 1700000000000i64;

        let messages = generate_sms(&contacts, 100, base_ts, &mut rng);

        for window in messages.windows(2) {
            assert!(window[0].timestamp_ms >= window[1].timestamp_ms);
        }
    }

    #[test]
    fn test_verification_code_body_contains_6_digits() {
        let mut rng = StdRng::seed_from_u64(42);
        let body = generate_body(SmsCategory::VerificationCode, &mut rng);
        // Should contain a 6-digit number
        let has_6_digits = body.chars()
            .collect::<Vec<_>>()
            .windows(6)
            .any(|w| w.iter().all(|c| c.is_ascii_digit()));
        assert!(has_6_digits, "Body should contain 6-digit code: {}", body);
    }
}
