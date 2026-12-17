//! Протокол TrainChat v1 (новый, Rust-версия).
//!
//! Отличия от старого Kotlin-протокола:
//! - CBOR-байтовые строки для вложений и ключей вместо base64;
//! - батчевый `ChatAck { ids }` вместо отдельного кадра на сообщение;
//! - подписи и ключи — сырые байты, без X.509/base64-обёрток;
//! - фотографии передаются частями по `ChatImageChunk.data: bytes`.
//!
//! Версия протокола намеренно несовместима со старой (`PROTOCOL_VERSION = 1`).

use serde::de::{self, Visitor};
use serde::{Deserialize, Deserializer, Serialize, Serializer};
use std::fmt;

use crate::error::{Error, Result};
use crate::frame::MAX_PAYLOAD_SIZE;
use crate::model::Role;

pub const PROTOCOL_VERSION: u32 = 1;

/// Байтовое поле CBOR. Сериализуется как byte string, а не как массив чисел.
#[derive(Clone, Debug, Default, PartialEq, Eq, Hash)]
pub struct Bytes(pub Vec<u8>);

impl From<Vec<u8>> for Bytes {
    fn from(value: Vec<u8>) -> Self {
        Self(value)
    }
}

impl From<&[u8]> for Bytes {
    fn from(value: &[u8]) -> Self {
        Self(value.to_vec())
    }
}

impl AsRef<[u8]> for Bytes {
    fn as_ref(&self) -> &[u8] {
        &self.0
    }
}

impl Serialize for Bytes {
    fn serialize<S: Serializer>(&self, serializer: S) -> std::result::Result<S::Ok, S::Error> {
        serializer.serialize_bytes(&self.0)
    }
}

impl<'de> Deserialize<'de> for Bytes {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> std::result::Result<Self, D::Error> {
        struct BytesVisitor;

        impl<'de> Visitor<'de> for BytesVisitor {
            type Value = Bytes;

            fn expecting(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
                formatter.write_str("a byte string")
            }

            fn visit_bytes<E: de::Error>(self, value: &[u8]) -> std::result::Result<Bytes, E> {
                Ok(Bytes(value.to_vec()))
            }

            fn visit_byte_buf<E: de::Error>(self, value: Vec<u8>) -> std::result::Result<Bytes, E> {
                Ok(Bytes(value))
            }

            // Совместимость с кодировками, где bytes пришли массивом целых.
            fn visit_seq<A: de::SeqAccess<'de>>(
                self,
                mut seq: A,
            ) -> std::result::Result<Bytes, A::Error> {
                let mut out = Vec::with_capacity(seq.size_hint().unwrap_or(0).min(65535));
                while let Some(byte) = seq.next_element::<u8>()? {
                    out.push(byte);
                }
                Ok(Bytes(out))
            }
        }

        deserializer.deserialize_bytes(BytesVisitor)
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Participant {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub is_host: bool,
    #[serde(default)]
    pub ready: bool,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct MediaInfo {
    pub name: Option<String>,
    pub size_bytes: Option<i64>,
    pub duration_ms: Option<i64>,
    pub sha256: Option<String>,
}

impl MediaInfo {
    /// true — похоже на тот же файл; false — есть уверенное расхождение.
    pub fn same_as(&self, other: &MediaInfo) -> bool {
        if let (Some(a), Some(b)) = (&self.sha256, &other.sha256) {
            return a == b;
        }
        if let (Some(a), Some(b)) = (self.size_bytes, other.size_bytes)
            && a != b
        {
            return false;
        }
        if let (Some(a), Some(b)) = (self.duration_ms, other.duration_ms)
            && a != b
        {
            return false;
        }
        if self.size_bytes.is_some() && other.size_bytes.is_some() {
            return true;
        }
        self.name.is_some() && self.name == other.name
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PlaybackAction {
    Play,
    Pause,
    Seek,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum Message {
    Hello {
        protocol_version: u32,
        role: Role,
        device_name: String,
        device_id: Option<String>,
        auth_token: Option<String>,
        media: Option<MediaInfo>,
        signing_key: Option<Bytes>,
        /// Доказательство владения ключом (без привязки к сессии).
        key_proof: Option<Bytes>,
        /// Доказательство владения ключом с привязкой к текущей сессии ECDH.
        /// Старые кадры без этого поля декодируются нормально; хост такие
        /// Hello отклоняет как уязвимые к replay.
        #[serde(default)]
        binding_proof: Option<Bytes>,
    },
    Welcome {
        protocol_version: u32,
        device_name: String,
        media: Option<MediaInfo>,
        /// Публичный ключ подписи хоста (SEC1, 65 байт). Гость сверяет его
        /// с ключом из QR, если тот там был.
        #[serde(default)]
        signing_key: Option<Bytes>,
    },
    MediaUpdate {
        media: Option<MediaInfo>,
    },
    Ping {
        nonce: u64,
        sent_at_nanos: i64,
    },
    Pong {
        nonce: u64,
        received_at_nanos: i64,
        sent_at_nanos: i64,
    },
    Bye {
        reason: Option<String>,
    },
    Participants {
        participants: Vec<Participant>,
    },
    Ready {
        ready: bool,
    },
    Reaction {
        message_id: String,
        emoji: String,
        sender_id: Option<String>,
        sender_name: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    },
    /// Снятие ранее поставленной реакции. Аддитивный вариант: старые кадры
    /// без него декодируются нормально (обратная совместимость CBOR).
    ReactionRemove {
        message_id: String,
        emoji: String,
        sender_id: Option<String>,
        sender_name: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    },
    System {
        kind: String,
        actor_name: Option<String>,
        at_millis: i64,
    },
    Chat {
        id: String,
        text: String,
        sent_at_millis: i64,
        reply_to: Option<String>,
        /// Фото целиком, если оно маленькое (<= одного кадра).
        image: Option<Bytes>,
        /// Сколько частей пойдёт следом, если фото большое.
        image_chunks: Option<u32>,
        sender_id: Option<String>,
        sender_name: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    },
    ChatImageChunk {
        message_id: String,
        index: u32,
        total: u32,
        data: Bytes,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    },
    /// Один подписанный ack на пачку сообщений.
    ChatAck {
        ids: Vec<String>,
        #[serde(default)]
        read: bool,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        to: Option<String>,
        signature: Option<Bytes>,
    },
    Typing {
        active: bool,
        sender_id: Option<String>,
        sender_name: Option<String>,
    },
    ChatEdit {
        id: String,
        text: String,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    },
    ChatDelete {
        id: String,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    },
    Anchor {
        position_ms: i64,
        host_time_nanos: i64,
        playing: bool,
    },
    PlaybackCommand {
        action: PlaybackAction,
        position_ms: i64,
        sender_id: Option<String>,
        sender_key: Option<Bytes>,
        signature: Option<Bytes>,
    },
    Error {
        code: String,
        detail: Option<String>,
    },
}

impl Message {
    pub fn kind(&self) -> &'static str {
        match self {
            Message::Hello { .. } => "hello",
            Message::Welcome { .. } => "welcome",
            Message::MediaUpdate { .. } => "media_update",
            Message::Ping { .. } => "ping",
            Message::Pong { .. } => "pong",
            Message::Bye { .. } => "bye",
            Message::Participants { .. } => "participants",
            Message::Ready { .. } => "ready",
            Message::Reaction { .. } => "reaction",
            Message::ReactionRemove { .. } => "reaction_remove",
            Message::System { .. } => "system",
            Message::Chat { .. } => "chat",
            Message::ChatImageChunk { .. } => "chat_image_chunk",
            Message::ChatAck { .. } => "chat_ack",
            Message::Typing { .. } => "typing",
            Message::ChatEdit { .. } => "chat_edit",
            Message::ChatDelete { .. } => "chat_delete",
            Message::Anchor { .. } => "anchor",
            Message::PlaybackCommand { .. } => "playback_command",
            Message::Error { .. } => "error",
        }
    }
}

pub fn encode_message(message: &Message) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    ciborium::ser::into_writer(message, &mut out)
        .map_err(|error| Error::codec(format!("CBOR encode: {error}")))?;
    if out.len() > MAX_PAYLOAD_SIZE {
        return Err(Error::FrameTooLarge(out.len(), MAX_PAYLOAD_SIZE));
    }
    Ok(out)
}

pub fn decode_message(bytes: &[u8]) -> Result<Message> {
    if bytes.is_empty() {
        return Err(Error::codec("empty CBOR frame"));
    }
    if bytes.len() > MAX_PAYLOAD_SIZE {
        return Err(Error::FrameTooLarge(bytes.len(), MAX_PAYLOAD_SIZE));
    }
    ciborium::de::from_reader(bytes).map_err(|error| Error::codec(format!("CBOR decode: {error}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn roundtrip(message: Message) {
        let encoded = encode_message(&message).unwrap();
        let decoded = decode_message(&encoded).unwrap();
        assert_eq!(decoded, message);
    }

    #[test]
    fn chat_with_binary_image_roundtrip() {
        let image: Vec<u8> = (0..=255u8).cycle().take(50_000).collect();
        let message = Message::Chat {
            id: "m1".into(),
            text: "фото".into(),
            sent_at_millis: 1_700_000_000_000,
            reply_to: None,
            image: Some(Bytes(image.clone())),
            image_chunks: None,
            sender_id: Some("guest".into()),
            sender_name: Some("Гость".into()),
            sender_key: Some(Bytes(vec![4u8; 65])),
            signature: Some(Bytes(vec![0x30, 0x44])),
        };
        let encoded = encode_message(&message).unwrap();
        // Бинарные данные не проходят через base64: размер близок к исходному.
        assert!(encoded.len() < 50_000 + 300, "encoded={}", encoded.len());
        // CBOR byte string major type 2: первый байт сообщения с тегом t.
        let decoded = decode_message(&encoded).unwrap();
        match decoded {
            Message::Chat {
                image: Some(bytes), ..
            } => assert_eq!(bytes.0, image),
            other => panic!("unexpected: {other:?}"),
        }
    }

    #[test]
    fn all_message_kinds_roundtrip() {
        let rich = MediaInfo {
            name: Some("movie.mkv".into()),
            size_bytes: Some(1024),
            duration_ms: Some(60_000),
            sha256: Some("ab".repeat(32)),
        };
        let messages = vec![
            Message::Hello {
                protocol_version: PROTOCOL_VERSION,
                role: Role::Host,
                device_name: "PC".into(),
                device_id: Some("dev".into()),
                auth_token: Some("token".into()),
                media: Some(rich.clone()),
                signing_key: Some(Bytes(vec![4; 65])),
                key_proof: Some(Bytes(vec![1, 2, 3])),
                binding_proof: Some(Bytes(vec![4, 5, 6])),
            },
            Message::Welcome {
                protocol_version: PROTOCOL_VERSION,
                device_name: "PC".into(),
                media: Some(rich.clone()),
                signing_key: Some(Bytes(vec![4u8; 65])),
            },
            Message::MediaUpdate { media: None },
            Message::Ping {
                nonce: 7,
                sent_at_nanos: 123,
            },
            Message::Pong {
                nonce: 7,
                received_at_nanos: 124,
                sent_at_nanos: 125,
            },
            Message::Bye {
                reason: Some("closed".into()),
            },
            Message::Participants {
                participants: vec![Participant {
                    id: "g".into(),
                    name: "Guest".into(),
                    is_host: false,
                    ready: true,
                }],
            },
            Message::Ready { ready: true },
            Message::Reaction {
                message_id: "m".into(),
                emoji: "👍".into(),
                sender_id: Some("g".into()),
                sender_name: None,
                sender_key: None,
                signature: None,
            },
            Message::ReactionRemove {
                message_id: "m".into(),
                emoji: "👍".into(),
                sender_id: Some("g".into()),
                sender_name: None,
                sender_key: Some(Bytes(vec![5u8; 65])),
                signature: Some(Bytes(vec![0x30, 0x45])),
            },
            Message::System {
                kind: "join".into(),
                actor_name: Some("Guest".into()),
                at_millis: 5,
            },
            Message::ChatImageChunk {
                message_id: "m".into(),
                index: 0,
                total: 2,
                data: Bytes(vec![1, 2, 3]),
                sender_id: None,
                sender_key: None,
                signature: None,
            },
            Message::ChatAck {
                ids: vec!["a".into(), "b".into()],
                read: true,
                sender_id: Some("g".into()),
                sender_key: None,
                to: Some("host".into()),
                signature: Some(Bytes(vec![9])),
            },
            Message::Typing {
                active: true,
                sender_id: Some("g".into()),
                sender_name: Some("Guest".into()),
            },
            Message::ChatEdit {
                id: "m".into(),
                text: "new".into(),
                sender_id: None,
                sender_key: None,
                signature: None,
            },
            Message::ChatDelete {
                id: "m".into(),
                sender_id: None,
                sender_key: None,
                signature: None,
            },
            Message::Anchor {
                position_ms: 1000,
                host_time_nanos: 1,
                playing: true,
            },
            Message::PlaybackCommand {
                action: PlaybackAction::Pause,
                position_ms: 1000,
                sender_id: Some("g".into()),
                sender_key: None,
                signature: None,
            },
            Message::Error {
                code: "bad".into(),
                detail: Some("detail".into()),
            },
        ];
        for message in messages {
            roundtrip(message);
        }
    }

    /// Старый Hello без `binding_proof` должен декодироваться (обратная
    /// совместимость кадра), даже если такой гость и не проходит проверку.
    #[test]
    fn hello_without_binding_proof_still_decodes() {
        #[derive(Serialize)]
        #[serde(tag = "t", rename_all = "snake_case")]
        enum LegacyHello {
            Hello {
                protocol_version: u32,
                role: Role,
                device_name: String,
                device_id: Option<String>,
                auth_token: Option<String>,
                media: Option<MediaInfo>,
                signing_key: Option<Bytes>,
                key_proof: Option<Bytes>,
            },
        }
        let mut bytes = Vec::new();
        ciborium::ser::into_writer(
            &LegacyHello::Hello {
                protocol_version: PROTOCOL_VERSION,
                role: Role::Guest,
                device_name: "old".into(),
                device_id: Some("old-id".into()),
                auth_token: None,
                media: None,
                signing_key: Some(Bytes(vec![4; 65])),
                key_proof: Some(Bytes(vec![1, 2])),
            },
            &mut bytes,
        )
        .unwrap();
        match decode_message(&bytes).unwrap() {
            Message::Hello {
                binding_proof: None,
                ..
            } => {}
            other => panic!("unexpected: {other:?}"),
        }
    }

    /// Кадр, закодированный до появления `ReactionRemove`, должен читаться
    /// новым декодером: новый вариант аддитивен и не меняет старые теги.
    #[test]
    fn legacy_payload_without_reaction_remove_still_decodes() {
        #[derive(Serialize)]
        #[serde(tag = "t", rename_all = "snake_case")]
        enum LegacyMessage {
            Reaction {
                message_id: String,
                emoji: String,
                sender_id: Option<String>,
                sender_name: Option<String>,
                sender_key: Option<Bytes>,
                signature: Option<Bytes>,
            },
            ChatAck {
                ids: Vec<String>,
                #[serde(default)]
                read: bool,
                sender_id: Option<String>,
                sender_key: Option<Bytes>,
                to: Option<String>,
                signature: Option<Bytes>,
            },
        }

        let mut bytes = Vec::new();
        ciborium::ser::into_writer(
            &LegacyMessage::Reaction {
                message_id: "m1".into(),
                emoji: "👍".into(),
                sender_id: Some("g".into()),
                sender_name: None,
                sender_key: None,
                signature: None,
            },
            &mut bytes,
        )
        .unwrap();
        assert_eq!(
            decode_message(&bytes).unwrap(),
            Message::Reaction {
                message_id: "m1".into(),
                emoji: "👍".into(),
                sender_id: Some("g".into()),
                sender_name: None,
                sender_key: None,
                signature: None,
            }
        );
        assert_eq!(decode_message(&bytes).unwrap().kind(), "reaction");

        // Адресованный ack из старой сессии тоже читается как раньше.
        let mut bytes = Vec::new();
        ciborium::ser::into_writer(
            &LegacyMessage::ChatAck {
                ids: vec!["m1".into()],
                read: true,
                sender_id: Some("g".into()),
                sender_key: None,
                to: Some("host".into()),
                signature: None,
            },
            &mut bytes,
        )
        .unwrap();
        match decode_message(&bytes).unwrap() {
            Message::ChatAck { to, .. } => assert_eq!(to.as_deref(), Some("host")),
            other => panic!("unexpected: {other:?}"),
        }
    }

    #[test]
    fn oversized_and_corrupt_frames_are_rejected() {
        assert!(decode_message(&[]).is_err());
        assert!(decode_message(&[0xff, 0xff]).is_err());
        assert!(decode_message(&vec![0u8; MAX_PAYLOAD_SIZE + 1]).is_err());
        let big = Message::ChatImageChunk {
            message_id: "m".into(),
            index: 0,
            total: 1,
            data: Bytes(vec![0u8; MAX_PAYLOAD_SIZE]),
            sender_id: None,
            sender_key: None,
            signature: None,
        };
        assert!(matches!(
            encode_message(&big),
            Err(Error::FrameTooLarge(_, _))
        ));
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

        fn byte(&mut self) -> u8 {
            (self.next_u64() >> 56) as u8
        }

        fn below(&mut self, n: usize) -> usize {
            (self.next_u64() % n as u64) as usize
        }
    }

    #[test]
    fn fuzz_mutated_cbor_frames_never_panic() {
        let bases: Vec<Vec<u8>> = vec![
            encode_message(&Message::Ping {
                nonce: 42,
                sent_at_nanos: 1_700_000_000_000,
            })
            .unwrap(),
            encode_message(&Message::Chat {
                id: "m1".into(),
                text: "привет, это длинный текст для мутаций".into(),
                sent_at_millis: 1_700_000_000_000,
                reply_to: None,
                image: None,
                image_chunks: None,
                sender_id: Some("guest".into()),
                sender_name: Some("Гость".into()),
                sender_key: Some(Bytes(vec![4u8; 65])),
                signature: Some(Bytes(vec![0x30, 0x44])),
            })
            .unwrap(),
            encode_message(&Message::ChatImageChunk {
                message_id: "m2".into(),
                index: 3,
                total: 16,
                data: Bytes((0..512u32).map(|i| (i % 251) as u8).collect()),
                sender_id: None,
                sender_key: None,
                signature: None,
            })
            .unwrap(),
        ];
        for base in &bases {
            assert!(decode_message(base).is_ok());
        }

        let mut rng = FuzzRng::new(0xC0FF_EE01);
        let mut errors = 0usize;
        for _ in 0..4000 {
            let mut frame = bases[rng.below(bases.len())].clone();
            match rng.below(5) {
                0 => {
                    // Переворот нескольких байт (в т.ч. внутри строк/заголовков).
                    for _ in 0..=rng.below(8) {
                        if !frame.is_empty() {
                            let at = rng.below(frame.len());
                            frame[at] = rng.byte();
                        }
                    }
                }
                1 => frame.truncate(rng.below(frame.len() + 1)),
                2 => {
                    let extra: Vec<u8> = (0..rng.below(64)).map(|_| rng.byte()).collect();
                    frame.extend(extra);
                }
                3 => {
                    let at = rng.below(frame.len() + 1);
                    let patch: Vec<u8> = (0..rng.below(32)).map(|_| rng.byte()).collect();
                    frame.splice(at..at, patch);
                }
                _ => frame = (0..rng.below(300)).map(|_| rng.byte()).collect(),
            }
            match decode_message(&frame) {
                Ok(message) => {
                    // Успешно распознанное обязано укладываться в лимит кадра.
                    let encoded = encode_message(&message).unwrap();
                    assert!(encoded.len() <= MAX_PAYLOAD_SIZE);
                }
                Err(_) => errors += 1,
            }
        }
        assert!(errors > 0, "мутации должны давать ошибки декодирования");

        // Враждебные CBOR-заголовки: гигантские заявленные длины и вложенность.
        let hostile: Vec<Vec<u8>> = vec![
            vec![0x5b, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff], // bytes, len u64::MAX
            vec![0x7b, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff], // text, len u64::MAX
            vec![0x9b, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff], // array, len u64::MAX
            vec![0xbb, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff], // map, len u64::MAX
            vec![0x9f, 0x9f, 0x9f, 0x9f],                               // незакрытые массивы
            vec![0x1a, 0x00],                                           // оборванный varint
            vec![0xff],                                                 // break вне контекста
            {
                let mut nested = vec![0x81u8; 256];
                nested.push(0x01);
                nested
            },
        ];
        for frame in &hostile {
            assert!(decode_message(frame).is_err(), "frame={frame:02x?}");
        }

        // Превышение лимита отклоняется до парсинга, случайные данные не исключение.
        let oversized: Vec<u8> = (0..=MAX_PAYLOAD_SIZE).map(|_| rng.byte()).collect();
        assert!(matches!(
            decode_message(&oversized),
            Err(Error::FrameTooLarge(_, _))
        ));
    }

    #[test]
    fn media_info_same_as() {
        let a = MediaInfo {
            name: Some("a.mkv".into()),
            size_bytes: Some(100),
            duration_ms: Some(10),
            sha256: Some("x".into()),
        };
        assert!(a.same_as(&a.clone()));
        let mut b = a.clone();
        b.sha256 = Some("y".into());
        assert!(!a.same_as(&b));
        let c = MediaInfo {
            name: Some("a.mkv".into()),
            size_bytes: Some(100),
            duration_ms: None,
            sha256: None,
        };
        assert!(a.same_as(&c));
        let d = MediaInfo {
            name: Some("b.mkv".into()),
            size_bytes: None,
            duration_ms: None,
            sha256: None,
        };
        assert!(!c.same_as(&d));
    }
}
