//! Идентичность устройства и ECDSA-подписи (P-256, DER).
//!
//! На Android приватный ключ живёт в Keystore, поэтому ядро работает с ним
//! через трейт [`DeviceSigner`]; здесь же — программная реализация для
//! тестов, хоста и десктопной оболочки.

use std::collections::HashMap;

use p256::ecdsa::signature::{Signer, Verifier};
use p256::ecdsa::{DerSignature, SigningKey, VerifyingKey};
use p256::elliptic_curve::rand_core::OsRng;
use p256::SecretKey;

use crate::error::{Error, Result};

/// Публичный ключ в несжатой SEC1-форме: `0x04 || X(32) || Y(32)`.
pub const PUBLIC_KEY_SIZE: usize = 65;

pub trait DeviceSigner: Send + Sync {
    /// Публичный ключ (65 байт, несжатая точка P-256).
    fn public_key(&self) -> Vec<u8>;
    /// Подписывает сообщение, возвращает ASN.1 DER-подпись.
    fn sign(&self, message: &[u8]) -> Result<Vec<u8>>;
}

/// Проверяет, что байты — валидная точка P-256.
pub fn validate_public_key(public_key: &[u8]) -> bool {
    public_key.len() == PUBLIC_KEY_SIZE && VerifyingKey::from_sec1_bytes(public_key).is_ok()
}

/// Проверка DER-подписи ECDSA P-256 (SHA-256).
pub fn verify_signature(public_key: &[u8], message: &[u8], signature: &[u8]) -> bool {
    let Ok(key) = VerifyingKey::from_sec1_bytes(public_key) else {
        return false;
    };
    let Ok(signature) = DerSignature::from_bytes(signature) else {
        return false;
    };
    key.verify(message, &signature).is_ok()
}

/// Кэш распарсенных ключей собеседников: ключ одного пира не меняется
/// в течение сессии, а `KeyFactory`/разбор точки на каждое сообщение — лишняя
/// работа в горячем пути приёма.
pub struct VerifyingKeyCache {
    keys: HashMap<Vec<u8>, VerifyingKey>,
    capacity: usize,
}

impl Default for VerifyingKeyCache {
    fn default() -> Self {
        Self::new(64)
    }
}

impl VerifyingKeyCache {
    pub fn new(capacity: usize) -> Self {
        Self {
            keys: HashMap::new(),
            capacity: capacity.max(1),
        }
    }

    pub fn verify(&mut self, public_key: &[u8], message: &[u8], signature: &[u8]) -> bool {
        if !self.keys.contains_key(public_key) {
            let Ok(key) = VerifyingKey::from_sec1_bytes(public_key) else {
                return false;
            };
            if self.keys.len() >= self.capacity {
                self.keys.clear();
            }
            self.keys.insert(public_key.to_vec(), key);
        }
        let Some(key) = self.keys.get(public_key) else {
            return false;
        };
        let Ok(signature) = DerSignature::from_bytes(signature) else {
            return false;
        };
        key.verify(message, &signature).is_ok()
    }

    pub fn cached_count(&self) -> usize {
        self.keys.len()
    }
}

/// Программный ключ устройства. Подходит для тестов, десктопа и для
/// импортированного ключа; на Android продакшн-ключ создаётся в Keystore
/// и подключается через [`DeviceSigner`].
#[derive(Clone)]
pub struct SoftwareIdentity {
    signing: SigningKey,
    public: Vec<u8>,
}

impl SoftwareIdentity {
    pub fn generate() -> Self {
        let secret = SecretKey::random(&mut OsRng);
        let signing = SigningKey::from(&secret);
        let public = signing
            .verifying_key()
            .to_encoded_point(false)
            .as_bytes()
            .to_vec();
        Self { signing, public }
    }

    pub fn from_secret_bytes(bytes: &[u8]) -> Result<Self> {
        let signing = SigningKey::from_slice(bytes)
            .map_err(|_| Error::crypto("invalid P-256 private key"))?;
        let public = signing
            .verifying_key()
            .to_encoded_point(false)
            .as_bytes()
            .to_vec();
        Ok(Self { signing, public })
    }

    pub fn public_key_bytes(&self) -> Vec<u8> {
        self.public.clone()
    }
}

impl DeviceSigner for SoftwareIdentity {
    fn public_key(&self) -> Vec<u8> {
        self.public.clone()
    }

    fn sign(&self, message: &[u8]) -> Result<Vec<u8>> {
        let signature: DerSignature = self.signing.sign(message);
        Ok(signature.to_bytes().to_vec())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sign_and_verify_roundtrip() {
        let identity = SoftwareIdentity::generate();
        let public = identity.public_key();
        assert_eq!(public.len(), PUBLIC_KEY_SIZE);
        assert_eq!(public[0], 0x04);
        assert!(validate_public_key(&public));

        let message = b"trainchat signed payload";
        let signature = identity.sign(message).unwrap();
        assert!(verify_signature(&public, message, &signature));
        assert!(!verify_signature(&public, b"other", &signature));
        assert!(!verify_signature(&public, message, &[0u8; 8]));
    }

    #[test]
    fn deterministic_key_from_secret() {
        let first = SoftwareIdentity::from_secret_bytes(&[5u8; 32]).unwrap();
        let second = SoftwareIdentity::from_secret_bytes(&[5u8; 32]).unwrap();
        assert_eq!(first.public_key(), second.public_key());
        assert!(SoftwareIdentity::from_secret_bytes(&[0u8; 32]).is_err());
    }

    #[test]
    fn key_cache_verifies_and_caches() {
        let identity = SoftwareIdentity::generate();
        let other = SoftwareIdentity::generate();
        let public = identity.public_key();
        let signature = identity.sign(b"payload").unwrap();

        let mut cache = VerifyingKeyCache::default();
        assert!(cache.verify(&public, b"payload", &signature));
        assert!(cache.verify(&public, b"payload", &signature));
        assert_eq!(cache.cached_count(), 1);
        assert!(!cache.verify(&public, b"payload", &other.sign(b"payload").unwrap()));
        assert!(!cache.verify(b"not a key", b"payload", &signature));
    }
}
