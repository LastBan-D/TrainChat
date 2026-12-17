//! Криптография нового протокола TrainChat.
//! P-256 (ECDH/ECDSA), HKDF-SHA256, AES-256-GCM, HMAC-SHA256.

pub mod channel;
pub mod handshake;
pub mod identity;
pub mod pairing;
pub mod room_id;
pub mod signing;
mod util;

pub use util::{
    KEY_SIZE, NONCE_SIZE, TAG_SIZE, aes_gcm_decrypt, aes_gcm_encrypt, counter_nonce, hkdf_expand,
    hkdf_extract, hmac_sha256, sha256,
};
