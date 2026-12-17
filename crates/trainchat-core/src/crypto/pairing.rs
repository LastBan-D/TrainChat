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
