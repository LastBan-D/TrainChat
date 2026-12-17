//! Асинхронный шифрованный транспорт поверх TCP (tokio).
//!
//! `SecureStream` объединяет кадрирование, рукопожатие ECDH+PSK и
//! AES-256-GCM на каждый кадр. Любая ошибка расшифровки закрывает канал.

use tokio::io::{AsyncRead, AsyncWrite, ReadHalf, WriteHalf};

use crate::crypto::channel::{ChannelReceiver, ChannelSender, SecureChannel};
use crate::crypto::handshake::{
    SessionMaterial, initiator_finish, initiator_start, responder_accept,
};
use crate::error::{Error, Result};
use crate::frame::{read_frame, write_frame};
use crate::model::Role;
use crate::proto::{Message, decode_message, encode_message};

pub struct SecureStream<S> {
    stream: S,
    channel: SecureChannel,
}

impl<S: AsyncRead + AsyncWrite + Unpin> SecureStream<S> {
    /// Гость: отправляет INIT, ждёт RESPONSE и выводит ключи.
    pub async fn connect_guest(mut stream: S, psk: &[u8]) -> Result<Self> {
        let (state, init) = initiator_start(psk);
        write_frame(&mut stream, &init).await?;
        let response = read_frame(&mut stream)
            .await?
            .ok_or_else(|| Error::closed("peer closed before RESPONSE"))?;
        let material = initiator_finish(state, psk, &init, &response)?;
        Ok(Self::from_material(stream, &material, Role::Guest))
    }

    /// Хост: ждёт INIT, проверяет PSK, отвечает RESPONSE.
    pub async fn accept_host(mut stream: S, psk: &[u8]) -> Result<Self> {
        let init = read_frame(&mut stream)
            .await?
            .ok_or_else(|| Error::closed("peer closed before INIT"))?;
        let (response, material) = match responder_accept(psk, &init) {
            Ok(value) => value,
            Err((error, fail)) => {
                let _ = write_frame(&mut stream, &fail).await;
                return Err(error);
            }
        };
        write_frame(&mut stream, &response).await?;
        Ok(Self::from_material(stream, &material, Role::Host))
    }

    fn from_material(stream: S, material: &SessionMaterial, role: Role) -> Self {
        Self {
            stream,
            channel: SecureChannel::new(material, role),
        }
    }

    pub fn binding(&self) -> [u8; 32] {
        self.channel.binding()
    }

    pub fn is_closed(&self) -> bool {
        self.channel.is_closed()
    }

    /// Шифрует и отправляет один кадр.
    pub async fn send(&mut self, payload: &[u8]) -> Result<()> {
        let sealed = self.channel.seal(payload)?;
        write_frame(&mut self.stream, &sealed).await
    }

    /// Читает и расшифровывает один кадр. `Ok(None)` — штатный конец потока.
    pub async fn recv(&mut self) -> Result<Option<Vec<u8>>> {
        match read_frame(&mut self.stream).await? {
            None => Ok(None),
            Some(frame) => Ok(Some(self.channel.open(&frame)?)),
        }
    }

    pub async fn send_message(&mut self, message: &Message) -> Result<()> {
        let encoded = encode_message(message)?;
        self.send(&encoded).await
    }

    pub async fn recv_message(&mut self) -> Result<Option<Message>> {
        match self.recv().await? {
            None => Ok(None),
            Some(payload) => Ok(Some(decode_message(&payload)?)),
        }
    }

    pub fn into_inner(self) -> S {
        self.stream
    }

    /// Разделяет поток на читающую и пишущую половины, чтобы приём и
    /// отправка могли работать в отдельных задачах без `select!` над
    /// неотменяемым `read_exact`.
    pub fn split(self) -> (SecureWriter<WriteHalf<S>>, SecureReader<ReadHalf<S>>) {
        let (read_half, write_half) = tokio::io::split(self.stream);
        let (sender, receiver) = self.channel.split();
        (
            SecureWriter {
                stream: write_half,
                channel: sender,
            },
            SecureReader {
                stream: read_half,
                channel: receiver,
            },
        )
    }
}

pub struct SecureWriter<S> {
    stream: S,
    channel: ChannelSender,
}

impl<S: AsyncWrite + Unpin> SecureWriter<S> {
    pub fn is_closed(&self) -> bool {
        self.channel.is_closed()
    }

    pub async fn send(&mut self, payload: &[u8]) -> Result<()> {
        let sealed = self.channel.seal(payload)?;
        write_frame(&mut self.stream, &sealed).await
    }

    pub async fn send_message(&mut self, message: &Message) -> Result<()> {
        let encoded = encode_message(message)?;
        self.send(&encoded).await
    }

    pub fn into_inner(self) -> S {
        self.stream
    }
}

pub struct SecureReader<S> {
    stream: S,
    channel: ChannelReceiver,
}

impl<S: AsyncRead + Unpin> SecureReader<S> {
    pub fn is_closed(&self) -> bool {
        self.channel.is_closed()
    }

    /// Читает и расшифровывает один кадр. `Ok(None)` — штатный конец потока.
    pub async fn recv(&mut self) -> Result<Option<Vec<u8>>> {
        match read_frame(&mut self.stream).await? {
            None => Ok(None),
            Some(frame) => Ok(Some(self.channel.open(&frame)?)),
        }
    }

    pub async fn recv_message(&mut self) -> Result<Option<Message>> {
        match self.recv().await? {
            None => Ok(None),
            Some(payload) => Ok(Some(decode_message(&payload)?)),
        }
    }

    pub fn into_inner(self) -> S {
        self.stream
    }
}

/// Полный обмен «рукопожатие + сообщения» поверх пары потоков (для тестов
/// и для будущего loopback-режима).
pub async fn run_loopback_handshake<A, B>(
    guest: A,
    host: B,
    psk: &[u8],
) -> Result<(SecureStream<A>, SecureStream<B>)>
where
    A: AsyncRead + AsyncWrite + Unpin + Send + 'static,
    B: AsyncRead + AsyncWrite + Unpin + Send + 'static,
{
    let host_psk = psk.to_vec();
    let host_task = tokio::spawn(async move { SecureStream::accept_host(host, &host_psk).await });
    let guest = SecureStream::connect_guest(guest, psk).await?;
    let host = host_task
        .await
        .map_err(|error| Error::Protocol(format!("host task failed: {error}")))??;
    Ok((guest, host))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::Role;
    use crate::proto::{Bytes, PROTOCOL_VERSION};

    const PSK: [u8; 32] = [11u8; 32];

    #[tokio::test]
    async fn handshake_and_encrypted_messages_flow() {
        let (guest_io, host_io) = tokio::io::duplex(64 * 1024);
        let (mut guest, mut host) = run_loopback_handshake(guest_io, host_io, &PSK)
            .await
            .unwrap();
        assert_eq!(guest.binding(), host.binding());

        let hello = Message::Hello {
            protocol_version: PROTOCOL_VERSION,
            role: Role::Guest,
            device_name: "телефон".into(),
            device_id: Some("dev-1".into()),
            auth_token: Some("secret".into()),
            media: None,
            signing_key: Some(Bytes(vec![4u8; 65])),
            key_proof: Some(Bytes(vec![1, 2, 3])),
            binding_proof: None,
        };
        guest.send_message(&hello).await.unwrap();
        assert_eq!(host.recv_message().await.unwrap(), Some(hello));

        let welcome = Message::Welcome {
            protocol_version: PROTOCOL_VERSION,
            device_name: "ПК".into(),
            media: None,
            signing_key: None,
        };
        host.send_message(&welcome).await.unwrap();
        assert_eq!(guest.recv_message().await.unwrap(), Some(welcome));

        // Крупный бинарный чанк проходит без base64.
        let chunk = Message::ChatImageChunk {
            message_id: "m1".into(),
            index: 0,
            total: 1,
            data: Bytes(vec![42u8; 48_000]),
            sender_id: Some("dev-1".into()),
            sender_key: None,
            signature: None,
        };
        guest.send_message(&chunk).await.unwrap();
        assert_eq!(host.recv_message().await.unwrap(), Some(chunk));
    }

    #[tokio::test]
    async fn wrong_psk_fails_guest_handshake() {
        let (guest_io, host_io) = tokio::io::duplex(4096);
        let host_task = tokio::spawn(async move {
            SecureStream::accept_host(host_io, &[1u8; 32])
                .await
                .map(|_| ())
        });
        let guest = SecureStream::connect_guest(guest_io, &PSK).await;
        assert!(guest.is_err());
        assert!(host_task.await.unwrap().is_err());
    }

    #[tokio::test]
    async fn tampered_frame_closes_stream() {
        // guest <-> proxy <-> host: прокси портит первый шифрованный кадр
        // от гостя (второй кадр направления: INIT, затем payload).
        let (guest_io, proxy_guest) = tokio::io::duplex(4096);
        let (proxy_host, host_io) = tokio::io::duplex(4096);

        let host_task = tokio::spawn(async move { SecureStream::accept_host(host_io, &PSK).await });

        let (mut pg_r, mut pg_w) = tokio::io::split(proxy_guest);
        let (mut ph_r, mut ph_w) = tokio::io::split(proxy_host);
        let g2h = tokio::spawn(async move {
            let mut count = 0usize;
            while let Some(mut frame) = read_frame(&mut pg_r).await.unwrap() {
                count += 1;
                if count == 2 {
                    frame[0] ^= 0xFF;
                }
                write_frame(&mut ph_w, &frame).await.unwrap();
            }
        });
        let h2g = tokio::spawn(async move {
            while let Some(frame) = read_frame(&mut ph_r).await.unwrap() {
                write_frame(&mut pg_w, &frame).await.unwrap();
            }
        });

        let mut guest = SecureStream::connect_guest(guest_io, &PSK).await.unwrap();
        let mut host = host_task.await.unwrap().unwrap();
        assert_eq!(guest.binding(), host.binding());

        guest.send(b"payload").await.unwrap();
        let error = host.recv().await.unwrap_err();
        assert!(
            error.to_string().contains("authentication") || error.to_string().contains("crypto"),
            "unexpected error: {error}"
        );
        assert!(host.is_closed());

        g2h.abort();
        h2g.abort();
    }

    #[tokio::test]
    async fn clean_eof_returns_none() {
        let (guest_io, host_io) = tokio::io::duplex(4096);
        let (mut guest, mut host) = run_loopback_handshake(guest_io, host_io, &PSK)
            .await
            .unwrap();
        guest.send(b"last").await.unwrap();
        drop(guest);
        assert_eq!(host.recv().await.unwrap(), Some(b"last".to_vec()));
        assert_eq!(host.recv().await.unwrap(), None);
    }

    #[tokio::test]
    async fn split_stream_sends_and_receives_independently() {
        let (guest_io, host_io) = tokio::io::duplex(64 * 1024);
        let (guest, host) = run_loopback_handshake(guest_io, host_io, &PSK)
            .await
            .unwrap();
        let (mut guest_writer, mut guest_reader) = guest.split();
        let (mut host_writer, mut host_reader) = host.split();

        guest_writer.send(b"ping").await.unwrap();
        assert_eq!(host_reader.recv().await.unwrap(), Some(b"ping".to_vec()));
        host_writer
            .send_message(&Message::Bye { reason: None })
            .await
            .unwrap();
        assert!(matches!(
            guest_reader.recv_message().await.unwrap(),
            Some(Message::Bye { .. })
        ));

        host_writer.send(b"ok").await.unwrap();
        assert_eq!(guest_reader.recv().await.unwrap(), Some(b"ok".to_vec()));
        drop(guest_writer);
        drop(guest_reader);
        assert_eq!(host_reader.recv().await.unwrap(), None);
    }
}
