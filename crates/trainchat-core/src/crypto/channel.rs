//! Шифрованный канал поверх кадров: AES-256-GCM, nonce = счётчик направления.
//!
//! Счётчик не передаётся по сети: повтор или перестановка кадра не
//! расшифруются, а любая ошибка аутентификации закрывает канал (fail-closed).

use crate::crypto::handshake::SessionMaterial;
use crate::crypto::{aes_gcm_decrypt, aes_gcm_encrypt, counter_nonce, KEY_SIZE};
use crate::error::{Error, Result};
use crate::frame::MAX_PAYLOAD_SIZE;
use crate::model::Role;

/// 65535 байт кадра минус 16 байт GCM-тега.
pub const MAX_PLAINTEXT: usize = MAX_PAYLOAD_SIZE - 16;

pub struct SecureChannel {
    send_key: [u8; KEY_SIZE],
    receive_key: [u8; KEY_SIZE],
    send_counter: u64,
    receive_counter: u64,
    binding: [u8; 32],
    closed: bool,
}

impl SecureChannel {
    pub fn new(material: &SessionMaterial, role: Role) -> Self {
        let (send_key, receive_key) = material.keys_for(role);
        Self {
            send_key,
            receive_key,
            send_counter: 0,
            receive_counter: 0,
            binding: material.binding(),
            closed: false,
        }
    }

    pub fn binding(&self) -> [u8; 32] {
        self.binding
    }

    pub fn is_closed(&self) -> bool {
        self.closed
    }

    /// Принудительно закрывает канал и зануляет ключи.
    pub fn close(&mut self) {
        self.closed = true;
        self.send_key.fill(0);
        self.receive_key.fill(0);
        self.binding.fill(0);
    }

    pub fn seal(&mut self, plaintext: &[u8]) -> Result<Vec<u8>> {
        if self.closed {
            return Err(Error::closed("channel is closed"));
        }
        if plaintext.len() > MAX_PLAINTEXT {
            return Err(Error::FrameTooLarge(plaintext.len(), MAX_PLAINTEXT));
        }
        if self.send_counter == u64::MAX {
            self.close();
            return Err(Error::crypto("send counter exhausted"));
        }
        let nonce = counter_nonce(self.send_counter);
        let ciphertext = aes_gcm_encrypt(&self.send_key, &nonce, plaintext, None)?;
        self.send_counter += 1;
        Ok(ciphertext)
    }

    /// Расшифровывает кадр. При ошибке канал закрывается: продолжать
    /// с ушедшим вперёд счётчиком nonce нельзя.
    pub fn open(&mut self, frame: &[u8]) -> Result<Vec<u8>> {
        if self.closed {
            return Err(Error::closed("channel is closed"));
        }
        if frame.len() > MAX_PAYLOAD_SIZE || frame.len() < 16 {
            self.close();
            return Err(Error::crypto("invalid encrypted frame size"));
        }
        if self.receive_counter == u64::MAX {
            self.close();
            return Err(Error::crypto("receive counter exhausted"));
        }
        let nonce = counter_nonce(self.receive_counter);
        match aes_gcm_decrypt(&self.receive_key, &nonce, frame, None) {
            Ok(plaintext) => {
                self.receive_counter += 1;
                Ok(plaintext)
            }
            Err(error) => {
                self.close();
                Err(error)
            }
        }
    }
}

impl Drop for SecureChannel {
    fn drop(&mut self) {
        self.send_key.fill(0);
        self.receive_key.fill(0);
        self.binding.fill(0);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::handshake::{initiator_finish, initiator_start, responder_accept};

    fn channels() -> (SecureChannel, SecureChannel) {
        let psk = [3u8; 32];
        let (guest_state, init) = initiator_start(&psk);
        let (response, host_material) = responder_accept(&psk, &init).unwrap();
        let guest_material = initiator_finish(guest_state, &psk, &init, &response).unwrap();
        (
            SecureChannel::new(&guest_material, Role::Guest),
            SecureChannel::new(&host_material, Role::Host),
        )
    }

    #[test]
    fn bidirectional_encrypted_exchange() {
        let (mut guest, mut host) = channels();
        let frame = guest.seal(b"hello host").unwrap();
        assert_ne!(&frame[..], b"hello host");
        assert_eq!(host.open(&frame).unwrap(), b"hello host");

        let reply = host.seal(b"hello guest").unwrap();
        assert_eq!(guest.open(&reply).unwrap(), b"hello guest");
        assert_eq!(guest.binding(), host.binding());
    }

    #[test]
    fn replay_and_tamper_are_rejected() {
        let (mut guest, mut host) = channels();
        let first = guest.seal(b"one").unwrap();
        let second = guest.seal(b"two").unwrap();
        assert_eq!(host.open(&first).unwrap(), b"one");
        // Повтор первого кадра: счётчик уже другой, тег не сойдётся.
        assert!(host.open(&first).is_err());
        assert!(host.is_closed());
        // После ошибки канал не принимает даже валидный кадр.
        assert!(host.open(&second).is_err());

        let (mut guest, mut host) = channels();
        let mut frame = guest.seal(b"data").unwrap();
        frame[0] ^= 0xFF;
        assert!(host.open(&frame).is_err());
        assert!(host.is_closed());
    }

    #[test]
    fn oversized_plaintext_rejected() {
        let (mut guest, _) = channels();
        let too_big = vec![0u8; MAX_PLAINTEXT + 1];
        assert!(matches!(
            guest.seal(&too_big),
            Err(Error::FrameTooLarge(_, _))
        ));
        assert!(guest.seal(&vec![0u8; MAX_PLAINTEXT]).is_ok());
    }

    #[test]
    fn closed_channel_rejects_send_and_receive() {
        let (mut guest, mut host) = channels();
        let frame = guest.seal(b"x").unwrap();
        guest.close();
        assert!(guest.seal(b"x").is_err());
        host.close();
        assert!(host.open(&frame).is_err());
    }
}
