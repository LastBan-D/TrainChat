//! Шифрованный канал поверх кадров: AES-256-GCM, nonce = счётчик направления.
//!
//! Счётчик не передаётся по сети: повтор или перестановка кадра не
//! расшифруются, а любая ошибка аутентификации закрывает канал (fail-closed).

use crate::crypto::handshake::SessionMaterial;
use crate::crypto::{KEY_SIZE, aes_gcm_decrypt, aes_gcm_encrypt, counter_nonce};
use crate::error::{Error, Result};
use crate::frame::MAX_PAYLOAD_SIZE;
use crate::model::Role;

/// 65535 байт кадра минус 16 байт GCM-тега.
pub const MAX_PLAINTEXT: usize = MAX_PAYLOAD_SIZE - 16;

/// Отправляющая половина шифрованного канала (после `split`).
pub struct ChannelSender {
    key: [u8; KEY_SIZE],
    counter: u64,
    closed: bool,
}

impl ChannelSender {
    pub fn is_closed(&self) -> bool {
        self.closed
    }

    pub fn close(&mut self) {
        self.closed = true;
        self.key.fill(0);
    }

    pub fn seal(&mut self, plaintext: &[u8]) -> Result<Vec<u8>> {
        if self.closed {
            return Err(Error::closed("channel is closed"));
        }
        if plaintext.len() > MAX_PLAINTEXT {
            return Err(Error::FrameTooLarge(plaintext.len(), MAX_PLAINTEXT));
        }
        if self.counter == u64::MAX {
            self.close();
            return Err(Error::crypto("send counter exhausted"));
        }
        let nonce = counter_nonce(self.counter);
        let ciphertext = aes_gcm_encrypt(&self.key, &nonce, plaintext, None)?;
        self.counter += 1;
        Ok(ciphertext)
    }
}

impl Drop for ChannelSender {
    fn drop(&mut self) {
        self.key.fill(0);
    }
}

/// Принимающая половина шифрованного канала (после `split`).
pub struct ChannelReceiver {
    key: [u8; KEY_SIZE],
    counter: u64,
    closed: bool,
}

impl ChannelReceiver {
    pub fn is_closed(&self) -> bool {
        self.closed
    }

    pub fn close(&mut self) {
        self.closed = true;
        self.key.fill(0);
    }

    /// Расшифровывает кадр. При ошибке половина закрывается: продолжать
    /// с ушедшим вперёд счётчиком nonce нельзя.
    pub fn open(&mut self, frame: &[u8]) -> Result<Vec<u8>> {
        if self.closed {
            return Err(Error::closed("channel is closed"));
        }
        if frame.len() > MAX_PAYLOAD_SIZE || frame.len() < 16 {
            self.close();
            return Err(Error::crypto("invalid encrypted frame size"));
        }
        if self.counter == u64::MAX {
            self.close();
            return Err(Error::crypto("receive counter exhausted"));
        }
        let nonce = counter_nonce(self.counter);
        match aes_gcm_decrypt(&self.key, &nonce, frame, None) {
            Ok(plaintext) => {
                self.counter += 1;
                Ok(plaintext)
            }
            Err(error) => {
                self.close();
                Err(error)
            }
        }
    }
}

impl Drop for ChannelReceiver {
    fn drop(&mut self) {
        self.key.fill(0);
    }
}

pub struct SecureChannel {
    sender: ChannelSender,
    receiver: ChannelReceiver,
    binding: [u8; 32],
}

impl SecureChannel {
    pub fn new(material: &SessionMaterial, role: Role) -> Self {
        let (send_key, receive_key) = material.keys_for(role);
        Self {
            sender: ChannelSender {
                key: send_key,
                counter: 0,
                closed: false,
            },
            receiver: ChannelReceiver {
                key: receive_key,
                counter: 0,
                closed: false,
            },
            binding: material.binding(),
        }
    }

    pub fn binding(&self) -> [u8; 32] {
        self.binding
    }

    pub fn is_closed(&self) -> bool {
        self.sender.is_closed() || self.receiver.is_closed()
    }

    /// Принудительно закрывает канал и зануляет ключи.
    pub fn close(&mut self) {
        self.sender.close();
        self.receiver.close();
        self.binding.fill(0);
    }

    pub fn seal(&mut self, plaintext: &[u8]) -> Result<Vec<u8>> {
        self.sender.seal(plaintext)
    }

    /// Расшифровывает кадр. При ошибке канал закрывается.
    pub fn open(&mut self, frame: &[u8]) -> Result<Vec<u8>> {
        self.receiver.open(frame)
    }

    /// Разделяет канал на независимые половины для чтения и записи из
    /// разных задач: счётчики nonce у направлений свои.
    pub fn split(self) -> (ChannelSender, ChannelReceiver) {
        let mut this = std::mem::ManuallyDrop::new(self);
        this.binding.fill(0);
        // SAFETY: `this` не будет автоматически удалён (ManuallyDrop), а
        // поля перемещаются ровно один раз.
        unsafe { (std::ptr::read(&this.sender), std::ptr::read(&this.receiver)) }
    }
}

impl Drop for SecureChannel {
    fn drop(&mut self) {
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
