#![forbid(unsafe_code)]

use chacha20poly1305::aead::inout::InOutBuf;
use chacha20poly1305::aead::{AeadInOut, KeyInit};
use chacha20poly1305::{ChaCha20Poly1305, Key as AeadKey, Nonce as AeadNonce, Tag as AeadTag};
use fips203::SharedSecretKey;
use fips203::ml_kem_768::{CipherText, DecapsKey, EncapsKey, KG};
use fips203::traits::{Decaps, Encaps, KeyGen, SerDes};
use hkdf::Hkdf;
use hmac::{Hmac, KeyInit as HmacKeyInit, Mac};
use pbkdf2::pbkdf2_hmac;
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

type HmacSha256 = Hmac<Sha256>;

pub const PBKDF2_ITERATIONS: u32 = 120_000;
pub const HANDSHAKE_MAGIC: &[u8; 4] = b"WBM2";
pub const EK_LEN: usize = 1184;
pub const CT_LEN: usize = 1088;
pub const KEY_BYTES: usize = 32;
pub const SID_BYTES: usize = 8;
pub const SALT_BYTES: usize = 16;
pub const NONCE_BYTES: usize = 16;
pub const TAG_BYTES: usize = 32;
pub const AEAD_TAG_BYTES: usize = 16;

const PIN_SALT_PREFIX: &[u8] = b"WingBeat-PQ-v2|";
const INFO_AUTH: &[u8] = b"WingBeat-v2-auth";
const INFO_AUDIO_S2R: &[u8] = b"WingBeat-v2-audio-s2r";
const INFO_CTRL_R2S: &[u8] = b"WingBeat-v2-ctrl-r2s";
const INFO_CTRL_S2R: &[u8] = b"WingBeat-v2-ctrl-s2r";
const CLIENT_LABEL: &[u8] = b"CLIENT-AUTH";
const SERVER_LABEL: &[u8] = b"SERVER-AUTH";

#[derive(Zeroize, ZeroizeOnDrop)]
pub struct SessionKeys {
    pub auth_key: [u8; KEY_BYTES],
    pub audio_key: [u8; KEY_BYTES],
    pub ctrl_c2s_key: [u8; KEY_BYTES],
    pub ctrl_s2c_key: [u8; KEY_BYTES],
}

pub struct SenderPqIdentity {
    pub ek_bytes: [u8; EK_LEN],
    pub dk: DecapsKey,
    pub sid: [u8; SID_BYTES],
    pub pin: Zeroizing<String>,
}

impl SenderPqIdentity {
    pub fn generate(pin: &str) -> Result<Self, &'static str> {
        if !is_valid_pin(pin) {
            return Err("invalid PIN");
        }
        let (ek, dk) = mlkem_keygen()?;
        let mut sid = [0u8; SID_BYTES];
        fill_random(&mut sid)?;
        Ok(Self {
            ek_bytes: ek,
            dk,
            sid,
            pin: Zeroizing::new(pin.to_string()),
        })
    }
}

pub fn is_valid_pin(pin: &str) -> bool {
    pin.len() == 6 && pin.bytes().all(|b| b.is_ascii_digit())
}

pub fn fill_random(out: &mut [u8]) -> Result<(), &'static str> {
    getrandom::fill(out).map_err(|_| "CSPRNG error")
}

pub fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    bool::from(a.ct_eq(b))
}

pub fn mlkem_keygen() -> Result<([u8; EK_LEN], DecapsKey), &'static str> {
    let (ek, dk) = KG::try_keygen()?;
    Ok((ek.into_bytes(), dk))
}

pub fn mlkem_encaps(
    ek_bytes: &[u8; EK_LEN],
) -> Result<([u8; CT_LEN], SharedSecretKey), &'static str> {
    let ek = EncapsKey::try_from_bytes(*ek_bytes)?;
    let (ss, ct) = ek.try_encaps()?;
    Ok((ct.into_bytes(), ss))
}

pub fn mlkem_decaps(
    dk: &DecapsKey,
    ct_bytes: &[u8; CT_LEN],
) -> Result<SharedSecretKey, &'static str> {
    let ct = CipherText::try_from_bytes(*ct_bytes)?;
    dk.try_decaps(&ct)
}

pub fn derive_pin_key(
    pin: &str,
    kdf_salt: &[u8; SALT_BYTES],
) -> Result<Zeroizing<[u8; KEY_BYTES]>, &'static str> {
    if !is_valid_pin(pin) {
        return Err("invalid PIN");
    }
    let mut salt = [0u8; PIN_SALT_PREFIX.len() + SALT_BYTES];
    salt[..PIN_SALT_PREFIX.len()].copy_from_slice(PIN_SALT_PREFIX);
    salt[PIN_SALT_PREFIX.len()..].copy_from_slice(kdf_salt);

    let mut key = Zeroizing::new([0u8; KEY_BYTES]);
    pbkdf2_hmac::<Sha256>(pin.as_bytes(), &salt, PBKDF2_ITERATIONS, &mut *key);
    salt.zeroize();
    Ok(key)
}

pub fn compute_transcript_hash(
    pk: &[u8],
    sid: &[u8; SID_BYTES],
    kdf_salt: &[u8; SALT_BYTES],
    s_nonce: &[u8; NONCE_BYTES],
    c_nonce: &[u8; NONCE_BYTES],
    ct: &[u8],
    udp_port: u32,
) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(HANDSHAKE_MAGIC);
    h.update((pk.len() as u32).to_be_bytes());
    h.update(pk);
    h.update(sid);
    h.update(kdf_salt);
    h.update(s_nonce);
    h.update(c_nonce);
    h.update((ct.len() as u32).to_be_bytes());
    h.update(ct);
    h.update(udp_port.to_be_bytes());
    let mut out = [0u8; 32];
    out.copy_from_slice(&h.finalize());
    out
}

pub fn derive_session_keys(
    ss: &[u8; KEY_BYTES],
    pin_key: &[u8; KEY_BYTES],
    kdf_salt: &[u8; SALT_BYTES],
    th: &[u8; 32],
) -> SessionKeys {
    let mut ikm = [0u8; KEY_BYTES * 2];
    ikm[..KEY_BYTES].copy_from_slice(ss);
    ikm[KEY_BYTES..].copy_from_slice(pin_key);
    let hk = Hkdf::<Sha256>::new(Some(kdf_salt), &ikm);
    ikm.zeroize();

    let mut auth_key = [0u8; KEY_BYTES];
    let mut audio_key = [0u8; KEY_BYTES];
    let mut ctrl_c2s_key = [0u8; KEY_BYTES];
    let mut ctrl_s2c_key = [0u8; KEY_BYTES];

    let _ = hk.expand_multi_info(&[INFO_AUTH, th], &mut auth_key);
    let _ = hk.expand_multi_info(&[INFO_AUDIO_S2R, th], &mut audio_key);
    let _ = hk.expand_multi_info(&[INFO_CTRL_R2S, th], &mut ctrl_c2s_key);
    let _ = hk.expand_multi_info(&[INFO_CTRL_S2R, th], &mut ctrl_s2c_key);

    SessionKeys {
        auth_key,
        audio_key,
        ctrl_c2s_key,
        ctrl_s2c_key,
    }
}

fn hmac_tag(key: &[u8; KEY_BYTES], label: &[u8], th: &[u8; 32]) -> [u8; TAG_BYTES] {
    let mut mac =
        <HmacSha256 as HmacKeyInit>::new_from_slice(key).expect("HMAC accepts 32-byte key");
    mac.update(label);
    mac.update(th);
    let mut out = [0u8; TAG_BYTES];
    out.copy_from_slice(&mac.finalize().into_bytes());
    out
}

pub fn compute_client_auth_tag(auth_key: &[u8; KEY_BYTES], th: &[u8; 32]) -> [u8; TAG_BYTES] {
    hmac_tag(auth_key, CLIENT_LABEL, th)
}

pub fn compute_server_auth_tag(auth_key: &[u8; KEY_BYTES], th: &[u8; 32]) -> [u8; TAG_BYTES] {
    hmac_tag(auth_key, SERVER_LABEL, th)
}

/// Ratchets a 32-byte key forward using HMAC-SHA256 with strict domain separation.
/// One-way, constant-time, panic-free, and immune to stream-cipher counter wraparound.
pub fn ratchet_key(key: &mut [u8; KEY_BYTES], epoch: u32, sid: &[u8; SID_BYTES]) {
    let mut mac =
        <HmacSha256 as HmacKeyInit>::new_from_slice(key).expect("HMAC accepts 32-byte key");
    mac.update(b"WB-RATCHET-V3");
    mac.update(sid);
    mac.update(&epoch.to_be_bytes());
    let mut out = [0u8; KEY_BYTES];
    out.copy_from_slice(&mac.finalize().into_bytes());
    key.copy_from_slice(&out);
    out.zeroize();
}

/// Zero-allocation detached RFC 8439 ChaCha20-Poly1305 encryption.
pub fn aead_encrypt_detached(
    key: &[u8; KEY_BYTES],
    nonce: &[u8; 12],
    aad: &[u8],
    pt: &[u8],
    ct_out: &mut [u8],
) -> [u8; AEAD_TAG_BYTES] {
    debug_assert_eq!(pt.len(), ct_out.len());
    let len = pt.len();
    ct_out.copy_from_slice(pt);
    let cipher = ChaCha20Poly1305::new(&AeadKey::from(*key));
    let n = AeadNonce::from(*nonce);
    let buf = InOutBuf::from(&mut ct_out[..len]);
    let tag = cipher
        .encrypt_inout_detached(&n, aad, buf)
        .expect("RFC 8439 payload within bounds");
    let mut out = [0u8; AEAD_TAG_BYTES];
    out.copy_from_slice(tag.as_slice());
    out
}

/// Zero-allocation detached RFC 8439 ChaCha20-Poly1305 decryption.
/// Wipes `pt_out` on authentication failure.
pub fn aead_decrypt_detached(
    key: &[u8; KEY_BYTES],
    nonce: &[u8; 12],
    aad: &[u8],
    ct: &[u8],
    tag: &[u8; AEAD_TAG_BYTES],
    pt_out: &mut [u8],
) -> bool {
    if ct.len() != pt_out.len() {
        return false;
    }
    pt_out.copy_from_slice(ct);
    let cipher = ChaCha20Poly1305::new(&AeadKey::from(*key));
    let n = AeadNonce::from(*nonce);
    let t = AeadTag::from(*tag);
    let buf = InOutBuf::from(&mut *pt_out);
    if cipher.decrypt_inout_detached(&n, aad, buf, &t).is_ok() {
        true
    } else {
        pt_out.zeroize();
        false
    }
}
