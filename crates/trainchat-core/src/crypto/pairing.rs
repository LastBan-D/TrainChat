//! Содержимое QR-кода подключения (новый формат `tc2`).
//!
//! `tc2|1|Порт|PSK(base64url)|Имя|SSID|Пароль|Адрес|КлючХоста`
//!
//! Все текстовые поля — base64url без паддинга. Старый формат (`5|...`)
//! намеренно не поддерживается: новая версия приложения не совместима
//! со старыми по протоколу и данным.

use std::net::IpAddr;

use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;

use crate::crypto::identity::{PUBLIC_KEY_SIZE, validate_public_key};
use crate::error::{Error, Result};

pub const PAIRING_PREFIX: &str = "tc2";
pub const PAIRING_VERSION: u8 = 1;
pub const DEFAULT_PORT: u16 = 8988;
pub const PSK_SIZE: usize = 32;
const MAX_NAME: usize = 32;
const MAX_SSID_BYTES: usize = 32;
const MIN_PASSPHRASE: usize = 8;
const MAX_PASSPHRASE: usize = 63;
const MAX_ADDRESS: usize = 64;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct PairingPayload {
    pub version: u8,
    pub port: u16,
    pub psk: [u8; PSK_SIZE],
    pub display_name: String,
    pub wifi_ssid: Option<String>,
    pub wifi_password: Option<String>,
    pub host_address: Option<String>,
    pub host_signing_key: Option<Vec<u8>>,
}

impl PairingPayload {
    pub fn new(port: u16, psk: [u8; PSK_SIZE], display_name: impl Into<String>) -> Result<Self> {
        let payload = Self {
            version: PAIRING_VERSION,
            port,
            psk,
            display_name: display_name.into(),
            wifi_ssid: None,
            wifi_password: None,
            host_address: None,
            host_signing_key: None,
        };
        payload.validate()?;
        Ok(payload)
    }

    pub fn has_wifi(&self) -> bool {
        self.wifi_ssid.is_some() && self.wifi_password.is_some()
    }

    /// Первые 4 байта PSK для сверки «глазами», что QR прочитан верно.
    pub fn fingerprint(&self) -> String {
        self.psk[..4].iter().map(|b| format!("{b:02x}")).collect()
    }

    pub fn validate(&self) -> Result<()> {
        if self.version != PAIRING_VERSION {
            return Err(Error::invalid(format!(
                "unsupported pairing version: {}",
                self.version
            )));
        }
        if !(1024..=65535).contains(&self.port) {
            return Err(Error::invalid(format!("invalid port: {}", self.port)));
        }
        if self.display_name.trim().is_empty() || self.display_name.chars().count() > MAX_NAME {
            return Err(Error::invalid("invalid device name"));
        }
        match (&self.wifi_ssid, &self.wifi_password) {
            (Some(ssid), Some(password)) => {
                if ssid.is_empty() || ssid.len() > MAX_SSID_BYTES {
                    return Err(Error::invalid("invalid Wi-Fi SSID"));
                }
                if password.len() < MIN_PASSPHRASE
                    || password.len() > MAX_PASSPHRASE
                    || !password.chars().all(|c| (' '..='~').contains(&c))
                {
                    return Err(Error::invalid("invalid Wi-Fi password"));
                }
            }
            (None, None) => {}
            _ => {
                return Err(Error::invalid(
                    "SSID and password must be both set or both empty",
                ));
            }
        }
        if let Some(address) = &self.host_address {
            if address.len() > MAX_ADDRESS {
                return Err(Error::invalid("host address is too long"));
            }
            validate_host_address(address)?;
        }
        if let Some(key) = &self.host_signing_key
            && (key.len() != PUBLIC_KEY_SIZE || !validate_public_key(key))
        {
            return Err(Error::invalid("invalid host signing key"));
        }
        Ok(())
    }

    pub fn encode(&self) -> Result<String> {
        self.validate()?;
        let fields = [
            PAIRING_PREFIX.to_string(),
            self.version.to_string(),
            self.port.to_string(),
            URL_SAFE_NO_PAD.encode(self.psk),
            encode_text(&self.display_name),
            encode_text(self.wifi_ssid.as_deref().unwrap_or("")),
            encode_text(self.wifi_password.as_deref().unwrap_or("")),
            encode_text(self.host_address.as_deref().unwrap_or("")),
            self.host_signing_key
                .as_deref()
                .map(|key| URL_SAFE_NO_PAD.encode(key))
                .unwrap_or_default(),
        ];
        Ok(fields.join("|"))
    }

    pub fn decode(text: &str) -> Result<Self> {
        let parts: Vec<&str> = text.trim().split('|').collect();
        if parts.len() != 9 {
            return Err(Error::invalid(format!(
                "expected 9 pairing fields, got {}",
                parts.len()
            )));
        }
        if parts[0] != PAIRING_PREFIX {
            return Err(Error::invalid("unsupported pairing code"));
        }
        let version: u8 = parts[1]
            .parse()
            .map_err(|_| Error::invalid("invalid pairing version"))?;
        if version != PAIRING_VERSION {
            return Err(Error::invalid(format!(
                "unsupported pairing version: {version}"
            )));
        }
        let port: u16 = parts[2]
            .parse()
            .map_err(|_| Error::invalid("invalid port"))?;
        let psk_bytes = URL_SAFE_NO_PAD
            .decode(parts[3])
            .map_err(|_| Error::invalid("PSK is not valid base64url"))?;
        let psk: [u8; PSK_SIZE] = psk_bytes
            .try_into()
            .map_err(|_| Error::invalid("PSK must be 32 bytes"))?;

        let display_name = decode_text(parts[4])?;
        let ssid = decode_text(parts[5])?;
        let password = decode_text(parts[6])?;
        let address = decode_text(parts[7])?;
        let host_signing_key = if parts[8].is_empty() {
            None
        } else {
            Some(
                URL_SAFE_NO_PAD
                    .decode(parts[8])
                    .map_err(|_| Error::invalid("host key is not valid base64url"))?,
            )
        };

        let payload = Self {
            version,
            port,
            psk,
            display_name,
            wifi_ssid: (!ssid.is_empty()).then_some(ssid),
            wifi_password: (!password.is_empty()).then_some(password),
            host_address: (!address.trim().is_empty()).then(|| address.trim().to_string()),
            host_signing_key,
        };
        payload.validate()?;
        Ok(payload)
    }
}

fn encode_text(value: &str) -> String {
    URL_SAFE_NO_PAD.encode(value.as_bytes())
}

fn decode_text(value: &str) -> Result<String> {
    let bytes = URL_SAFE_NO_PAD
        .decode(value)
        .map_err(|_| Error::invalid("pairing field is not valid base64url"))?;
    String::from_utf8(bytes).map_err(|_| Error::invalid("pairing field is not UTF-8"))
}

/// Адрес хоста из QR: только IP-литерал (IPv4 или IPv6).
pub fn validate_host_address(address: &str) -> Result<()> {
    let candidate = address.trim();
    if candidate.is_empty() {
        return Ok(());
    }
    candidate
        .parse::<IpAddr>()
        .map(|_| ())
        .map_err(|_| Error::invalid(format!("invalid host address: {candidate}")))
}

/// Ручной ввод: IP-литерал или корректное DNS-имя.
pub fn validate_manual_host(address: &str) -> bool {
    let candidate = address.trim();
    if candidate.is_empty() || candidate.len() > MAX_ADDRESS {
        return false;
    }
    if candidate.parse::<IpAddr>().is_ok() {
        return true;
    }
    if candidate.chars().all(|c| c.is_ascii_digit() || c == '.') {
        return false;
    }
    candidate.split('.').all(|label| {
        !label.is_empty()
            && label.len() <= 63
            && !label.starts_with('-')
            && !label.ends_with('-')
            && label.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::identity::SoftwareIdentity;

    fn sample() -> PairingPayload {
        let identity = SoftwareIdentity::generate();
        PairingPayload {
            version: 1,
            port: DEFAULT_PORT,
            psk: [42u8; 32],
            display_name: "Гостиная".into(),
            wifi_ssid: Some("TrainChat-1234".into()),
            wifi_password: Some("password123".into()),
            host_address: Some("192.168.43.1".into()),
            host_signing_key: Some(identity.public_key_bytes()),
        }
    }

    #[test]
    fn encode_decode_roundtrip() {
        let payload = sample();
        let code = payload.encode().unwrap();
        assert!(code.starts_with("tc2|1|8988|"));
        let decoded = PairingPayload::decode(&code).unwrap();
        assert_eq!(decoded, payload);
        assert!(decoded.has_wifi());
        assert_eq!(decoded.fingerprint().len(), 8);
    }

    #[test]
    fn minimal_payload_roundtrip() {
        let payload = PairingPayload::new(8988, [1u8; 32], "PC").unwrap();
        let decoded = PairingPayload::decode(&payload.encode().unwrap()).unwrap();
        assert_eq!(decoded, payload);
        assert!(!decoded.has_wifi());
    }

    #[test]
    fn old_format_is_rejected() {
        assert!(PairingPayload::decode("5|8988|AAAA|PC|").is_err());
        assert!(PairingPayload::decode("garbage").is_err());
    }

    #[test]
    fn validation_rejects_bad_fields() {
        let mut payload = sample();
        payload.port = 80;
        assert!(payload.validate().is_err());
        payload.port = 8988;
        payload.wifi_password = None;
        assert!(payload.validate().is_err());
        let mut payload = sample();
        payload.host_address = Some("example.com".into());
        assert!(payload.validate().is_err());
        let mut payload = sample();
        payload.display_name = "x".repeat(33);
        assert!(payload.validate().is_err());
    }

    /// Детерминированный xorshift64* PRNG для fuzz-векторов (TEST-07):
    /// фиксированный seed, без зависимости от rand.
    struct FuzzRng(u64);

    impl FuzzRng {
        fn new(seed: u64) -> Self {
            Self(seed | 1)
        }

        fn next_u64(&mut self) -> u64 {
            let mut x = self.0;
            x ^= x >> 12;
            x ^= x << 25;
            x ^= x >> 27;
            self.0 = x;
            x.wrapping_mul(0x2545_F491_4F6C_DD1D)
        }

        fn below(&mut self, n: usize) -> usize {
            (self.next_u64() % n as u64) as usize
        }
    }

    /// Детерминированный payload для fuzz-векторов: ключ хоста выведен из
    /// фиксированного секрета, а не из случайного `generate()`, чтобы
    /// мутируемый вход был одинаков на каждом прогоне.
    fn fuzz_sample() -> PairingPayload {
        let identity = SoftwareIdentity::from_secret_bytes(&[7u8; 32]).unwrap();
        PairingPayload {
            version: 1,
            port: DEFAULT_PORT,
            psk: [42u8; 32],
            display_name: "Гостиная".into(),
            wifi_ssid: Some("TrainChat-1234".into()),
            wifi_password: Some("password123".into()),
            host_address: Some("192.168.43.1".into()),
            host_signing_key: Some(identity.public_key_bytes()),
        }
    }

    #[test]
    fn fuzz_mutated_pairing_strings_never_panic() {
        let base = fuzz_sample().encode().unwrap();
        assert!(PairingPayload::decode(&base).is_ok());
        let alphabet: Vec<char> = "abcXYZ019|=-_!/+.: \t".chars().collect();
        let mut rng = FuzzRng::new(0x7C2A_0011);
        let mut errors = 0usize;
        for _ in 0..4000 {
            let mut text: Vec<char> = base.chars().collect();
            match rng.below(6) {
                0 => {
                    // Замена символов, включая разделители и base64-алфавит.
                    for _ in 0..=rng.below(6) {
                        if !text.is_empty() {
                            let at = rng.below(text.len());
                            text[at] = alphabet[rng.below(alphabet.len())];
                        }
                    }
                }
                1 => {
                    // Удаление случайного окна.
                    if !text.is_empty() {
                        let at = rng.below(text.len());
                        let end = (at + rng.below(24)).min(text.len());
                        text.drain(at..end);
                    }
                }
                2 => {
                    // Вставка случайных символов (в т.ч. лишние разделители).
                    let at = rng.below(text.len() + 1);
                    let inserted: Vec<char> = (0..rng.below(16))
                        .map(|_| alphabet[rng.below(alphabet.len())])
                        .collect();
                    for (offset, ch) in inserted.into_iter().enumerate() {
                        text.insert(at + offset, ch);
                    }
                }
                3 => text.truncate(rng.below(text.len() + 1)),
                4 => {
                    // Перемешивание полей (дублирование/обмен ломают пару SSID/пароль и т.п.).
                    let mut fields: Vec<String> = text
                        .iter()
                        .collect::<String>()
                        .split('|')
                        .map(str::to_string)
                        .collect();
                    if fields.len() > 2 {
                        let from = rng.below(fields.len());
                        let to = rng.below(fields.len());
                        fields.swap(from, to);
                    }
                    if rng.below(2) == 0 && !fields.is_empty() {
                        let dup = fields[rng.below(fields.len())].clone();
                        fields.push(dup);
                    }
                    text = fields.join("|").chars().collect();
                }
                _ => {
                    // Полностью случайная строка из алфавита.
                    text = (0..rng.below(160))
                        .map(|_| alphabet[rng.below(alphabet.len())])
                        .collect();
                }
            }
            let candidate: String = text.into_iter().collect();
            match PairingPayload::decode(&candidate) {
                Ok(payload) => {
                    // Распознанное обязано валидироваться и кругово возвращаться.
                    payload.validate().unwrap();
                    let encoded = payload.encode().unwrap();
                    assert_eq!(PairingPayload::decode(&encoded).unwrap(), payload);
                }
                Err(_) => errors += 1,
            }
        }
        assert!(errors > 0, "мутации должны давать ошибки декодирования");
    }

    #[test]
    fn malformed_pairing_fields_are_rejected() {
        let valid = fuzz_sample().encode().unwrap();
        let fields = |parts: &[&str]| parts.join("|");
        let base: Vec<&str> = valid.split('|').collect();
        assert_eq!(base.len(), 9);
        let with = |index: usize, value: &str| {
            let mut parts = base.clone();
            parts[index] = value;
            fields(&parts)
        };
        // Структура: версия, число полей, префикс, разделители.
        assert!(PairingPayload::decode("").is_err());
        assert!(PairingPayload::decode("tc2").is_err());
        assert!(PairingPayload::decode(&with(0, "tc3")).is_err());
        assert!(PairingPayload::decode(&with(1, "0")).is_err());
        assert!(PairingPayload::decode(&with(1, "2")).is_err());
        assert!(PairingPayload::decode(&with(1, "256")).is_err());
        assert!(PairingPayload::decode(&with(1, "999999999999999999999")).is_err());
        assert!(PairingPayload::decode(&format!("{valid}|extra")).is_err());
        assert!(PairingPayload::decode(&valid.replace('|', ":")).is_err());
        assert!(PairingPayload::decode(&valid.replacen('|', "", 1)).is_err());
        // Порт: диапазон и синтаксис.
        for port in [
            "0",
            "80",
            "1023",
            "65536",
            "-1",
            "abc",
            "",
            " 8988x",
            "9999999999",
        ] {
            assert!(
                PairingPayload::decode(&with(2, port)).is_err(),
                "port={port:?}"
            );
        }
        // PSK: длина, base64url, паддинг.
        for psk in ["", "AAAA", "!!!", "AB=C", &"A".repeat(64), &"A".repeat(42)] {
            assert!(
                PairingPayload::decode(&with(3, psk)).is_err(),
                "psk={psk:.16}…"
            );
        }
        // Текстовые поля: битый base64url и не-UTF8 байты ("_w" = [0xff]).
        assert!(PairingPayload::decode(&with(4, "%%%")).is_err());
        assert!(PairingPayload::decode(&with(4, "_w")).is_err());
        assert!(PairingPayload::decode(&with(5, "_w")).is_err());
        // SSID без пароля (и наоборот) — невалидная пара Wi-Fi.
        assert!(PairingPayload::decode(&with(6, "")).is_err());
        assert!(PairingPayload::decode(&with(5, "")).is_err());
        // Слишком длинное имя (>32 символов после декодирования).
        let long_name = URL_SAFE_NO_PAD.encode("д".repeat(33));
        assert!(PairingPayload::decode(&with(4, &long_name)).is_err());
        // Адрес хоста: только IP-литерал.
        let dns = URL_SAFE_NO_PAD.encode("example.com");
        assert!(PairingPayload::decode(&with(7, &dns)).is_err());
        // Ключ хоста: неверный размер / битый base64url.
        let short_key = URL_SAFE_NO_PAD.encode([1u8; 10]);
        assert!(PairingPayload::decode(&with(8, &short_key)).is_err());
        assert!(PairingPayload::decode(&with(8, "%%%")).is_err());
        // Гигантский вход отклоняется быстро и без паник.
        assert!(PairingPayload::decode(&"A".repeat(100_000)).is_err());
        let huge_fields = fields(&[
            "tc2",
            "1",
            "8988",
            &"A".repeat(43),
            &"A".repeat(10_000),
            "",
            "",
            "",
            "",
        ]);
        assert!(PairingPayload::decode(&huge_fields).is_err());
        // Управляющие символы и эмодзи в случайных местах.
        for junk in [
            "tc2|1|8988|\0|\u{1}|\u{2}|\u{3}|\u{4}|",
            "tc2|1|8988|😀|😀|😀|😀|😀|😀",
        ] {
            assert!(PairingPayload::decode(junk).is_err());
        }
    }

    #[test]
    fn manual_host_validation() {
        assert!(validate_manual_host("192.168.0.1"));
        assert!(validate_manual_host("fe80::1"));
        assert!(validate_manual_host("raspberrypi.local"));
        assert!(!validate_manual_host("999.1.1.1"));
        assert!(!validate_manual_host("bad host"));
        assert!(!validate_manual_host(""));
    }
}
