//! Contact generation with Chinese name templates.
//!
//! Categories:
//! - 家人 (Family): 妈妈, 爸爸, 老婆, 老公, 姐姐, 哥哥, 弟弟, 妹妹, 爷爷, 奶奶
//! - 同事 (Colleagues): 王总, HR-Joy, 李经理, 张主管, 刘工, 陈姐, 小赵
//! - 客户 (Clients): 张先生, 李女士, 王老板, 赵总, 孙经理
//! - 快递员 (Couriers): 顺丰小哥, 京东快递, 中通快递, 圆通快递, 韵达快递

use rand::Rng;

use super::phone::generate_phone_number;
use super::{Contact, ContactCategory};

/// Family name templates.
const FAMILY_NAMES: &[&str] = &[
    "妈妈", "爸爸", "老婆", "老公", "姐姐", "哥哥", "弟弟", "妹妹",
    "爷爷", "奶奶", "外公", "外婆", "大伯", "小姑", "表哥", "表姐",
    "儿子", "女儿", "侄子", "侄女",
];

/// Colleague name templates.
const COLLEAGUE_NAMES: &[&str] = &[
    "王总", "HR-Joy", "李经理", "张主管", "刘工", "陈姐", "小赵",
    "财务-小王", "前台-小李", "技术-老张", "产品-Amy", "设计-小美",
    "运营-大刘", "市场-Kevin", "行政-小周", "老板秘书", "IT-阿杰",
    "销售-老陈", "法务-小林", "人事-小孙",
];

/// Client name templates.
const CLIENT_NAMES: &[&str] = &[
    "张先生", "李女士", "王老板", "赵总", "孙经理", "周先生",
    "吴女士", "郑老板", "冯总", "陈经理", "褚先生", "卫女士",
    "蒋老板", "沈总", "韩经理", "杨先生", "朱女士", "秦老板",
    "许总", "何经理",
];

/// Courier name templates.
const COURIER_NAMES: &[&str] = &[
    "顺丰小哥", "京东快递", "中通快递", "圆通快递", "韵达快递",
    "申通快递", "百世快递", "极兔快递", "邮政EMS", "德邦快递",
    "菜鸟驿站", "丰巢快递柜",
];

/// Generate a list of contacts with realistic Chinese names and phone numbers.
///
/// Distribution:
/// - ~15% Family (家人)
/// - ~35% Colleagues (同事)
/// - ~30% Clients (客户)
/// - ~20% Couriers (快递员)
///
/// # Arguments
/// - `count`: Number of contacts to generate (clamped to 50-200)
/// - `rng`: Random number generator
///
/// # Returns
/// A vector of generated contacts with unique phone numbers.
pub fn generate_contacts<R: Rng>(count: usize, rng: &mut R) -> Vec<Contact> {
    let count = count.clamp(50, 200);
    let mut contacts = Vec::with_capacity(count);
    let mut used_phones = std::collections::HashSet::new();

    // Calculate category distribution
    let family_count = (count as f64 * 0.15).round() as usize;
    let colleague_count = (count as f64 * 0.35).round() as usize;
    let client_count = (count as f64 * 0.30).round() as usize;
    let courier_count = count - family_count - colleague_count - client_count;

    // Generate family contacts
    for i in 0..family_count {
        let name = FAMILY_NAMES[i % FAMILY_NAMES.len()].to_string();
        let phone = generate_unique_phone(rng, &mut used_phones);
        contacts.push(Contact {
            name,
            phone,
            category: ContactCategory::Family,
        });
    }

    // Generate colleague contacts
    for i in 0..colleague_count {
        let name = COLLEAGUE_NAMES[i % COLLEAGUE_NAMES.len()].to_string();
        let phone = generate_unique_phone(rng, &mut used_phones);
        contacts.push(Contact {
            name,
            phone,
            category: ContactCategory::Colleague,
        });
    }

    // Generate client contacts
    for i in 0..client_count {
        let name = CLIENT_NAMES[i % CLIENT_NAMES.len()].to_string();
        let phone = generate_unique_phone(rng, &mut used_phones);
        contacts.push(Contact {
            name,
            phone,
            category: ContactCategory::Client,
        });
    }

    // Generate courier contacts
    for i in 0..courier_count {
        let name = COURIER_NAMES[i % COURIER_NAMES.len()].to_string();
        let phone = generate_unique_phone(rng, &mut used_phones);
        contacts.push(Contact {
            name,
            phone,
            category: ContactCategory::Courier,
        });
    }

    contacts
}

/// Generate a unique phone number not already in the used set.
fn generate_unique_phone<R: Rng>(
    rng: &mut R,
    used: &mut std::collections::HashSet<String>,
) -> String {
    loop {
        let phone = generate_phone_number(rng);
        if used.insert(phone.clone()) {
            return phone;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::SeedableRng;
    use rand::rngs::StdRng;

    #[test]
    fn test_generate_contacts_minimum_count() {
        let mut rng = StdRng::seed_from_u64(42);
        let contacts = generate_contacts(50, &mut rng);
        assert_eq!(contacts.len(), 50);
    }

    #[test]
    fn test_generate_contacts_maximum_count() {
        let mut rng = StdRng::seed_from_u64(42);
        let contacts = generate_contacts(200, &mut rng);
        assert_eq!(contacts.len(), 200);
    }

    #[test]
    fn test_generate_contacts_clamps_below_minimum() {
        let mut rng = StdRng::seed_from_u64(42);
        let contacts = generate_contacts(10, &mut rng);
        assert_eq!(contacts.len(), 50); // Clamped to 50
    }

    #[test]
    fn test_generate_contacts_unique_phones() {
        let mut rng = StdRng::seed_from_u64(42);
        let contacts = generate_contacts(100, &mut rng);
        let phones: std::collections::HashSet<&str> =
            contacts.iter().map(|c| c.phone.as_str()).collect();
        assert_eq!(phones.len(), 100); // All unique
    }

    #[test]
    fn test_generate_contacts_has_all_categories() {
        let mut rng = StdRng::seed_from_u64(42);
        let contacts = generate_contacts(100, &mut rng);

        let has_family = contacts.iter().any(|c| c.category == ContactCategory::Family);
        let has_colleague = contacts.iter().any(|c| c.category == ContactCategory::Colleague);
        let has_client = contacts.iter().any(|c| c.category == ContactCategory::Client);
        let has_courier = contacts.iter().any(|c| c.category == ContactCategory::Courier);

        assert!(has_family);
        assert!(has_colleague);
        assert!(has_client);
        assert!(has_courier);
    }

    #[test]
    fn test_generate_contacts_valid_phone_format() {
        let mut rng = StdRng::seed_from_u64(42);
        let contacts = generate_contacts(50, &mut rng);

        for contact in &contacts {
            assert_eq!(contact.phone.len(), 11, "Phone should be 11 digits: {}", contact.phone);
            assert!(contact.phone.chars().all(|c| c.is_ascii_digit()));
            let prefix: u32 = contact.phone[..3].parse().unwrap();
            assert!((130..=189).contains(&prefix), "Invalid prefix: {}", prefix);
        }
    }
}
