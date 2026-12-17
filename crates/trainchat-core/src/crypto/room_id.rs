//! Идентификатор комнаты: первые 4 байта SHA-256 от PSK (8 hex-символов).
//! У хоста и гостя одной комнаты он одинаковый, восстановить PSK нельзя.

use sha2::{Digest, Sha256};

use crate::crypto::pairing::PairingPayload;

pub fn room_id_of_psk(psk: &[u8]) -> String {
    let digest = Sha256::digest(psk);
    let mut out = String::with_capacity(8);
    for byte in &digest[..4] {
        out.push_str(&format!("{byte:02x}"));
    }
    out
}

pub fn room_id_of(payload: &PairingPayload) -> String {
    room_id_of_psk(&payload.psk)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stable_and_short() {
        let id = room_id_of_psk(&[1u8; 32]);
        assert_eq!(id.len(), 8);
        assert_eq!(id, room_id_of_psk(&[1u8; 32]));
        assert_ne!(id, room_id_of_psk(&[2u8; 32]));
        assert!(id.chars().all(|c| c.is_ascii_hexdigit()));
    }
}
