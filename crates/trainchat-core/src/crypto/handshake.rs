//! PSK-аутентифицированный обмен эфемерными ключами ECDH P-256.
//!
//! Формат кадра: `[версия=2][тип][длина ключа u16 BE][ключ][tag 16]`.
//! `tag1 = HMAC-SHA256(PSK, "tc2-init" || pubGuest)[..16]`
//! `tag2 = HMAC-SHA256(PSK, "tc2-resp" || pubGuest || pubHost)[..16]`

use hmac::{Hmac, Mac};
use p256::PublicKey;
use p256::ecdh::EphemeralSecret;
use p256::elliptic_curve::rand_core::OsRng;
use p256::elliptic_curve::sec1::ToEncodedPoint;
use sha2::{Digest, Sha256};

use crate::crypto::{hkdf_expand, hkdf_extract};
use crate::error::{Error, Result};
use crate::model::Role;

pub const HANDSHAKE_VERSION: u8 = 2;
const TAG_SIZE: usize = 16;
const HEADER_SIZE: usize = 4;
const INFO: &[u8] = b"trainchat/v2/session";
const BINDING_LABEL: &[u8] = b"trainchat/v2/binding";

const INIT_LABEL: &[u8] = b"tc2-init";
const RESPONSE_LABEL: &[u8] = b"tc2-resp";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    Init = 1,
    Response = 2,
    Fail = 3,
}

impl Kind {
    fn parse(code: u8) -> Result<Self> {
        match code {
            1 => Ok(Kind::Init),
            2 => Ok(Kind::Response),
            3 => Ok(Kind::Fail),
            _ => Err(Error::crypto("unknown handshake frame kind")),
        }
    }
}

#[derive(Clone, Debug)]
pub struct Frame {
    pub kind: Kind,
    pub public_key: Vec<u8>,
    pub tag: Vec<u8>,
}

/// Материал сессии: ключи направлений и привязка к транскрипту.
#[derive(Clone)]
pub struct SessionMaterial {
    guest_to_host: [u8; 32],
    host_to_guest: [u8; 32],
    binding: [u8; 32],
}

impl std::fmt::Debug for SessionMaterial {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("SessionMaterial(redacted)")
    }
}

impl SessionMaterial {
    /// Возвращает (ключ отправки, ключ приёма) для роли.
    pub fn keys_for(&self, role: Role) -> ([u8; 32], [u8; 32]) {
        match role {
            Role::Guest => (self.guest_to_host, self.host_to_guest),
            Role::Host => (self.host_to_guest, self.guest_to_host),
        }
    }

    pub fn binding(&self) -> [u8; 32] {
        self.binding
    }
}

pub struct InitiatorHandshake {
    secret: EphemeralSecret,
}

fn random_ephemeral() -> (EphemeralSecret, Vec<u8>) {
    let secret = EphemeralSecret::random(&mut OsRng);
    let public = secret
        .public_key()
        .to_encoded_point(false)
        .as_bytes()
        .to_vec();
    (secret, public)
}

fn make_tag(psk: &[u8], label: &[u8], data: &[u8]) -> Vec<u8> {
    let mut mac =
        <Hmac<sha2::Sha256> as Mac>::new_from_slice(psk).expect("HMAC accepts any key length");
    mac.update(label);
    mac.update(data);
    mac.finalize().into_bytes()[..TAG_SIZE].to_vec()
}

fn verify_tag(psk: &[u8], label: &[u8], data: &[u8], tag: &[u8]) -> bool {
    if tag.len() != TAG_SIZE {
        return false;
    }
    let mut mac =
        <Hmac<sha2::Sha256> as Mac>::new_from_slice(psk).expect("HMAC accepts any key length");
    mac.update(label);
    mac.update(data);
    mac.verify_truncated_left(tag).is_ok()
}

fn build(kind: Kind, public_key: &[u8], tag: &[u8]) -> Vec<u8> {
    let mut frame = Vec::with_capacity(HEADER_SIZE + public_key.len() + tag.len());
    frame.push(HANDSHAKE_VERSION);
    frame.push(kind as u8);
    frame.extend_from_slice(&(public_key.len() as u16).to_be_bytes());
    frame.extend_from_slice(public_key);
    frame.extend_from_slice(tag);
    frame
}

pub fn init_frame(psk: &[u8], public_key: &[u8]) -> Vec<u8> {
    build(
        Kind::Init,
        public_key,
        &make_tag(psk, INIT_LABEL, public_key),
    )
}

pub fn response_frame(psk: &[u8], peer_public: &[u8], public_key: &[u8]) -> Vec<u8> {
    let mut signed = Vec::with_capacity(peer_public.len() + public_key.len());
    signed.extend_from_slice(peer_public);
    signed.extend_from_slice(public_key);
    build(
        Kind::Response,
        public_key,
        &make_tag(psk, RESPONSE_LABEL, &signed),
    )
}

pub fn fail_frame() -> Vec<u8> {
    build(Kind::Fail, &[0u8], &[0u8; TAG_SIZE])
}

pub fn parse_frame(frame: &[u8]) -> Result<Frame> {
    if frame.len() <= HEADER_SIZE + TAG_SIZE {
        return Err(Error::crypto("handshake frame too short"));
    }
    if frame[0] != HANDSHAKE_VERSION {
        return Err(Error::crypto(format!(
            "unsupported handshake version: {}",
            frame[0]
        )));
    }
    let kind = Kind::parse(frame[1])?;
    let key_len = u16::from_be_bytes([frame[2], frame[3]]) as usize;
    let max_key = frame.len() - HEADER_SIZE - TAG_SIZE;
    if key_len == 0 || key_len > max_key {
        return Err(Error::crypto("invalid handshake key length"));
    }
    let key_start = HEADER_SIZE;
    let key_end = key_start + key_len;
    Ok(Frame {
        kind,
        public_key: frame[key_start..key_end].to_vec(),
        tag: frame[key_end..key_end + TAG_SIZE].to_vec(),
    })
}

pub fn verify_frame(psk: &[u8], frame: &Frame) -> bool {
    match frame.kind {
        Kind::Init => verify_tag(psk, INIT_LABEL, &frame.public_key, &frame.tag),
        Kind::Response => false,
        Kind::Fail => false,
    }
}

pub fn verify_response(psk: &[u8], guest_public: &[u8], frame: &Frame) -> bool {
    if frame.kind != Kind::Response {
        return false;
    }
    let mut signed = Vec::with_capacity(guest_public.len() + frame.public_key.len());
    signed.extend_from_slice(guest_public);
    signed.extend_from_slice(&frame.public_key);
    verify_tag(psk, RESPONSE_LABEL, &signed, &frame.tag)
}

fn derive(
    psk: &[u8],
    secret: &EphemeralSecret,
    own_public: &[u8],
    peer_public_bytes: &[u8],
    role: Role,
) -> Result<SessionMaterial> {
    let peer_public = PublicKey::from_sec1_bytes(peer_public_bytes)
        .map_err(|_| Error::crypto("invalid peer public key"))?;
    let shared = secret.diffie_hellman(&peer_public);
    let ikm = shared.raw_secret_bytes();
    let prk = hkdf_extract(psk, ikm);
    let mut key_material = [0u8; 64];
    hkdf_expand(&prk, INFO, &mut key_material)?;

    let mut guest_to_host = [0u8; 32];
    let mut host_to_guest = [0u8; 32];
    guest_to_host.copy_from_slice(&key_material[..32]);
    host_to_guest.copy_from_slice(&key_material[32..]);

    let (guest_public, host_public) = match role {
        Role::Guest => (own_public, peer_public_bytes),
        Role::Host => (peer_public_bytes, own_public),
    };
    let mut hasher = Sha256::new();
    hasher.update(BINDING_LABEL);
    hasher.update(guest_public);
    hasher.update(host_public);
    let binding: [u8; 32] = hasher.finalize().into();

    key_material.fill(0);
    Ok(SessionMaterial {
        guest_to_host,
        host_to_guest,
        binding,
    })
}

/// Гость: создать INIT.
pub fn initiator_start(psk: &[u8]) -> (InitiatorHandshake, Vec<u8>) {
    let (secret, public) = random_ephemeral();
    let frame = init_frame(psk, &public);
    (InitiatorHandshake { secret }, frame)
}

/// Гость: проверить RESPONSE и вывести ключи.
pub fn initiator_finish(
    state: InitiatorHandshake,
    psk: &[u8],
    init_frame_bytes: &[u8],
    response: &[u8],
) -> Result<SessionMaterial> {
    let init = parse_frame(init_frame_bytes)?;
    let response = parse_frame(response)?;
    if response.kind == Kind::Fail {
        return Err(Error::crypto("host rejected the handshake key"));
    }
    if response.kind != Kind::Response {
        return Err(Error::crypto("expected RESPONSE frame"));
    }
    if !verify_response(psk, &init.public_key, &response) {
        return Err(Error::crypto("bad PSK or response was tampered with"));
    }
    derive(
        psk,
        &state.secret,
        &init.public_key,
        &response.public_key,
        Role::Guest,
    )
}

/// Хост: проверить INIT. При ошибке возвращает `(Err, fail_frame)`.
pub fn responder_accept(
    psk: &[u8],
    init_frame_bytes: &[u8],
) -> std::result::Result<(Vec<u8>, SessionMaterial), (Error, Vec<u8>)> {
    let init = match parse_frame(init_frame_bytes) {
        Ok(frame) => frame,
        Err(error) => return Err((error, fail_frame())),
    };
    if init.kind != Kind::Init || !verify_frame(psk, &init) {
        return Err((
            Error::crypto("bad PSK or handshake frame type"),
            fail_frame(),
        ));
    }
    let (secret, public) = random_ephemeral();
    let response = response_frame(psk, &init.public_key, &public);
    match derive(psk, &secret, &public, &init.public_key, Role::Host) {
        Ok(material) => Ok((response, material)),
        Err(error) => Err((error, fail_frame())),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const PSK: [u8; 32] = [7u8; 32];

    fn complete_handshake(psk: &[u8]) -> (SessionMaterial, SessionMaterial) {
        let (guest_state, init) = initiator_start(psk);
        let (response, host) = responder_accept(psk, &init).expect("host accepts");
        let guest = initiator_finish(guest_state, psk, &init, &response).expect("guest finishes");
        (guest, host)
    }

    #[test]
    fn handshake_derives_matching_directional_keys() {
        let (guest, host) = complete_handshake(&PSK);
        assert_eq!(guest.binding(), host.binding());
        let (g_send, g_recv) = guest.keys_for(Role::Guest);
        let (h_send, h_recv) = host.keys_for(Role::Host);
        assert_eq!(g_send, h_recv);
        assert_eq!(g_recv, h_send);
        assert_ne!(g_send, g_recv);
    }

    #[test]
    fn wrong_psk_is_rejected() {
        let (_, init) = initiator_start(&PSK);
        let (error, fail) = responder_accept(&[9u8; 32], &init).unwrap_err();
        assert!(error.to_string().contains("PSK"));
        assert_eq!(parse_frame(&fail).unwrap().kind, Kind::Fail);
    }

    #[test]
    fn tampered_response_fails_for_guest() {
        let (guest_state, init) = initiator_start(&PSK);
        let (mut response, _) = responder_accept(&PSK, &init).unwrap();
        let last = response.len() - 1;
        response[last] ^= 0x01;
        let error = initiator_finish(guest_state, &PSK, &init, &response).unwrap_err();
        assert!(error.to_string().contains("tampered"));
    }

    #[test]
    fn fail_frame_ends_guest_handshake() {
        let (guest_state, init) = initiator_start(&PSK);
        let error = initiator_finish(guest_state, &PSK, &init, &fail_frame()).unwrap_err();
        assert!(error.to_string().contains("rejected"));
    }
}
