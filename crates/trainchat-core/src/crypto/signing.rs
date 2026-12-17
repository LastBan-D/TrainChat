//! Канонические payload'ы для подписей ECDSA и обёртки подписи/проверки.
//!
//! Каждое поле кодируется как `[длина u32 BE][байты]` после доменного
//! префикса. Это исключает неоднозначность склейки (`"ab"+"c"` != `"a"+"bc"`)
//! и не зависит от платформенного X.509-кодирования ключей.

use sha2::{Digest, Sha256};

use crate::crypto::identity::{DeviceSigner, VerifyingKeyCache};
use crate::error::Result;
use crate::proto::{Bytes, PlaybackAction};

fn field(out: &mut Vec<u8>, bytes: &[u8]) {
    out.extend_from_slice(&(bytes.len() as u32).to_be_bytes());
    out.extend_from_slice(bytes);
}

fn put_text(out: &mut Vec<u8>, value: &str) {
    field(out, value.as_bytes());
}

fn optional_text(out: &mut Vec<u8>, value: Option<&str>) {
    match value {
        Some(value) => {
            out.push(1);
            put_text(out, value);
        }
        None => out.push(0),
    }
}

fn prefix(label: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(64);
    out.extend_from_slice(b"trainchat/v2/");
    out.extend_from_slice(label.as_bytes());
    out.push(0);
    out
}

pub fn chat_payload(
    id: &str,
    text: &str,
    sent_at_millis: i64,
    reply_to: Option<&str>,
    image: Option<&[u8]>,
    sender_id: Option<&str>,
) -> Vec<u8> {
    let mut out = prefix("chat");
    put_text(&mut out, id);
    put_text(&mut out, text);
    out.extend_from_slice(&sent_at_millis.to_be_bytes());
    optional_text(&mut out, reply_to);
    match image {
        Some(bytes) => {
            out.push(1);
            field(&mut out, &Sha256::digest(bytes));
        }
        None => out.push(0),
    }
    optional_text(&mut out, sender_id);
    out
}

pub fn chunk_payload(
    message_id: &str,
    index: u32,
    total: u32,
    data: &[u8],
    sender_id: Option<&str>,
) -> Vec<u8> {
    let mut out = prefix("chunk");
    put_text(&mut out, message_id);
    out.extend_from_slice(&index.to_be_bytes());
    out.extend_from_slice(&total.to_be_bytes());
    field(&mut out, &Sha256::digest(data));
    optional_text(&mut out, sender_id);
    out
}

/// Батчевый ack: подписывается сразу список id, а не каждое сообщение.
pub fn ack_payload(
    ids: &[String],
    read: bool,
    sender_id: Option<&str>,
    to: Option<&str>,
) -> Vec<u8> {
    let mut out = prefix("ack");
    out.extend_from_slice(&(ids.len() as u32).to_be_bytes());
    for id in ids {
        put_text(&mut out, id);
    }
    out.push(u8::from(read));
    optional_text(&mut out, sender_id);
    optional_text(&mut out, to);
    out
}

pub fn edit_payload(id: &str, text_value: &str, sender_id: Option<&str>) -> Vec<u8> {
    let mut out = prefix("edit");
    put_text(&mut out, id);
    put_text(&mut out, text_value);
    optional_text(&mut out, sender_id);
    out
}

pub fn delete_payload(id: &str, sender_id: Option<&str>) -> Vec<u8> {
    let mut out = prefix("delete");
    put_text(&mut out, id);
    optional_text(&mut out, sender_id);
    out
}

pub fn reaction_payload(message_id: &str, emoji: &str, sender_id: Option<&str>) -> Vec<u8> {
    let mut out = prefix("reaction");
    put_text(&mut out, message_id);
    put_text(&mut out, emoji);
    optional_text(&mut out, sender_id);
    out
}

/// Payload снятия реакции: отдельный домен, чтобы подпись снятия нельзя было
/// переиспользовать как подпись постановки (`reaction`) и наоборот.
pub fn reaction_remove_payload(message_id: &str, emoji: &str) -> Vec<u8> {
    let mut out = prefix("reaction-remove");
    put_text(&mut out, message_id);
    put_text(&mut out, emoji);
    out
}

pub fn playback_command_payload(
    action: PlaybackAction,
    position_ms: i64,
    sender_id: Option<&str>,
) -> Vec<u8> {
    let mut out = prefix("playback");
    out.push(match action {
        PlaybackAction::Play => 1,
        PlaybackAction::Pause => 2,
        PlaybackAction::Seek => 3,
    });
    out.extend_from_slice(&position_ms.to_be_bytes());
    optional_text(&mut out, sender_id);
    out
}

/// Доказательство владения ключом в Hello.
pub fn hello_proof_payload(
    protocol_version: u32,
    role: &str,
    device_name: &str,
    device_id: Option<&str>,
    signing_key: &[u8],
) -> Vec<u8> {
    let mut out = prefix("hello");
    out.extend_from_slice(&protocol_version.to_be_bytes());
    put_text(&mut out, role);
    put_text(&mut out, device_name);
    optional_text(&mut out, device_id);
    field(&mut out, signing_key);
    out
}

/// Доказательство владения ключом, привязанное к конкретной сессии ECDH.
///
/// Старый формат ([`hello_proof_payload`]) сохраняется для совместимости
/// кадров, но сам по себе позволяет воспроизвести перехваченный Hello в
/// другой сессии с тем же PSK. Новый proof дополнительно подписывает
/// `SessionMaterial::binding()`, поэтому сессия «обнуляет» старый кадр.
pub fn hello_proof_payload_with_binding(
    protocol_version: u32,
    role: &str,
    device_name: &str,
    device_id: Option<&str>,
    signing_key: &[u8],
    binding: &[u8; 32],
) -> Vec<u8> {
    let mut out = prefix("hello-binding");
    out.extend_from_slice(&protocol_version.to_be_bytes());
    put_text(&mut out, role);
    put_text(&mut out, device_name);
    optional_text(&mut out, device_id);
    field(&mut out, signing_key);
    field(&mut out, binding);
    out
}

/// Подписывает payload и возвращает [`Bytes`] для wire-сообщения.
pub fn sign(identity: &dyn DeviceSigner, payload: &[u8]) -> Result<Bytes> {
    Ok(Bytes(identity.sign(payload)?))
}

/// Проверяет подпись с кэшем ключей. Ключ автора обязателен.
pub fn verify(
    cache: &mut VerifyingKeyCache,
    sender_key: Option<&Bytes>,
    signature: Option<&Bytes>,
    payload: &[u8],
) -> bool {
    match (sender_key, signature) {
        (Some(key), Some(signature)) if !signature.0.is_empty() => {
            cache.verify(&key.0, payload, &signature.0)
        }
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::identity::SoftwareIdentity;

    #[test]
    fn field_boundaries_are_unambiguous() {
        let first = chat_payload("ab", "c", 1, None, None, Some("u"));
        let second = chat_payload("a", "bc", 1, None, None, Some("u"));
        assert_ne!(first, second);
    }

    #[test]
    fn chat_signature_roundtrip() {
        let identity = SoftwareIdentity::generate();
        let public = identity.public_key();
        let payload = chat_payload("m1", "привет", 42, None, Some(b"jpeg"), Some("me"));
        let signature = sign(&identity, &payload).unwrap();
        let key = Bytes(public);
        let mut cache = VerifyingKeyCache::default();
        assert!(verify(&mut cache, Some(&key), Some(&signature), &payload));

        let tampered = chat_payload("m1", "привет!", 42, None, Some(b"jpeg"), Some("me"));
        assert!(!verify(&mut cache, Some(&key), Some(&signature), &tampered));
        assert!(!verify(&mut cache, None, Some(&signature), &payload));
    }

    #[test]
    fn ack_signature_covers_every_id() {
        let identity = SoftwareIdentity::generate();
        let ids = vec!["a".to_string(), "b".to_string()];
        let payload = ack_payload(&ids, true, Some("guest"), Some("host"));
        let signature = sign(&identity, &payload).unwrap();
        let key = Bytes(identity.public_key());
        let mut cache = VerifyingKeyCache::default();
        assert!(verify(&mut cache, Some(&key), Some(&signature), &payload));

        let different = ack_payload(&["a".to_string()], true, Some("guest"), Some("host"));
        assert!(!verify(
            &mut cache,
            Some(&key),
            Some(&signature),
            &different
        ));
    }

    #[test]
    fn ack_signature_covers_recipient() {
        let identity = SoftwareIdentity::generate();
        let key = Bytes(identity.public_key());
        let mut cache = VerifyingKeyCache::default();
        let ids = vec!["m1".to_string(), "m2".to_string()];
        let payload = ack_payload(&ids, true, Some("guest"), Some("host"));
        let signature = sign(&identity, &payload).unwrap();
        assert!(verify(&mut cache, Some(&key), Some(&signature), &payload));

        // Ack, адресованный другому участнику (или никому), подпись не проходит.
        let other = ack_payload(&ids, true, Some("guest"), Some("guest"));
        assert!(!verify(&mut cache, Some(&key), Some(&signature), &other));
        let nowhere = ack_payload(&ids, true, Some("guest"), None);
        assert!(!verify(&mut cache, Some(&key), Some(&signature), &nowhere));
    }

    #[test]
    fn reaction_remove_payload_fields_are_unambiguous() {
        assert_ne!(
            reaction_remove_payload("ab", "c"),
            reaction_remove_payload("a", "bc")
        );
        // Снятие и постановка реакции лежат в разных доменах подписи.
        assert_ne!(
            reaction_remove_payload("m", "👍"),
            reaction_payload("m", "👍", None)
        );
    }

    #[test]
    fn reaction_remove_signature_roundtrip() {
        let identity = SoftwareIdentity::generate();
        let key = Bytes(identity.public_key());
        let mut cache = VerifyingKeyCache::default();
        let payload = reaction_remove_payload("m1", "👍");
        let signature = sign(&identity, &payload).unwrap();
        assert!(verify(&mut cache, Some(&key), Some(&signature), &payload));

        // Подпись снятия нельзя переиспользовать как подпись постановки.
        let put = reaction_payload("m1", "👍", None);
        assert!(!verify(&mut cache, Some(&key), Some(&signature), &put));
        // Изменение id или эмодзи ломает подпись.
        assert!(!verify(
            &mut cache,
            Some(&key),
            Some(&signature),
            &reaction_remove_payload("m2", "👍")
        ));
        assert!(!verify(
            &mut cache,
            Some(&key),
            Some(&signature),
            &reaction_remove_payload("m1", "❤")
        ));
    }

    #[test]
    fn hello_binding_is_session_specific() {
        let identity = SoftwareIdentity::generate();
        let key = Bytes(identity.public_key());
        let binding_a = [7u8; 32];
        let binding_b = [9u8; 32];
        let payload_a = hello_proof_payload_with_binding(
            1,
            "guest",
            "Гость",
            Some("device-1"),
            &key.0,
            &binding_a,
        );
        let signature = sign(&identity, &payload_a).unwrap();
        let mut cache = VerifyingKeyCache::default();
        assert!(verify(&mut cache, Some(&key), Some(&signature), &payload_a));

        // Тот же Hello в другой сессии: binding не совпал, подпись не проходит.
        let replayed = hello_proof_payload_with_binding(
            1,
            "guest",
            "Гость",
            Some("device-1"),
            &key.0,
            &binding_b,
        );
        assert!(!verify(&mut cache, Some(&key), Some(&signature), &replayed));

        // Легаси-payload остаётся прежним (обратная совместимость формата).
        let legacy = hello_proof_payload(1, "guest", "Гость", Some("device-1"), &key.0);
        let legacy_signature = sign(&identity, &legacy).unwrap();
        assert!(verify(
            &mut cache,
            Some(&key),
            Some(&legacy_signature),
            &legacy
        ));
    }

    #[test]
    fn other_payload_kinds_sign() {
        let identity = SoftwareIdentity::generate();
        let key = Bytes(identity.public_key());
        let mut cache = VerifyingKeyCache::default();
        let cases = [
            chunk_payload("m", 0, 2, b"data", Some("u")),
            edit_payload("m", "new", Some("u")),
            delete_payload("m", Some("u")),
            reaction_payload("m", "ok", Some("u")),
            reaction_remove_payload("m", "ok"),
            playback_command_payload(PlaybackAction::Seek, 1234, Some("u")),
            hello_proof_payload(1, "host", "PC", Some("id"), &key.0),
        ];
        for payload in cases {
            let signature = sign(&identity, &payload).unwrap();
            assert!(verify(&mut cache, Some(&key), Some(&signature), &payload));
        }
    }
}
