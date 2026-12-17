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
    aes_gcm_encrypt, aes_gcm_decrypt, counter_nonce, hkdf_expand, hkdf_extract, hmac_sha256,
    sha256, KEY_SIZE, NONCE_SIZE, TAG_SIZE,
};
