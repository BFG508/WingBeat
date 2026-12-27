use crate::crypto::{
    self, AEAD_TAG_BYTES, CT_LEN, EK_LEN, KEY_BYTES, NONCE_BYTES, SALT_BYTES, SID_BYTES,
    SenderPqIdentity, SessionKeys, TAG_BYTES,
};
use crate::dsp::{ReceiverDsp, compute_rms_level};
use crate::net_os;
use crate::reorder::{
    JitterEstimator, MAX_PCM_BYTES, ReceiverRatchet, ReorderBuffer, ReplayWindow,
};
use crate::ring::{self, StereoConsumer};
use fips203::traits::SerDes;
use std::io::ErrorKind;
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicI64, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

pub const MAGIC_AUDIO: &[u8; 4] = b"WBE4";
pub const MAGIC_HELLO: &[u8; 4] = b"WBH4";
pub const MAGIC_PONG: &[u8; 4] = b"WBP4";
pub const AUDIO_HDR: usize = 16;
pub const CTRL_HDR: usize = 16;
pub const HELLO_PAYLOAD: usize = 14;
pub const PONG_PAYLOAD: usize = 25;

#[derive(Zeroize, ZeroizeOnDrop)]
struct SenderPeer {
    ip: [u8; 4],
    port: u16,
    audio_key: [u8; KEY_BYTES],
    ctrl_c2s_key: [u8; KEY_BYTES],
    ctrl_s2c_key: [u8; KEY_BYTES],
    sid: [u8; SID_BYTES],
    seq: u32,
    cur_epoch: u32,
    last_hello_counter: u32,
}

struct SenderShared {
    running: AtomicBool,
    has_peer: AtomicBool,
    last_seen_ms: AtomicI64,
    peer_port: AtomicU32,
    gain_bits: AtomicI32,
    peer: Mutex<Option<SenderPeer>>,
}

pub struct SenderEngine {
    identity: Option<SenderPqIdentity>,
    sock: Option<UdpSocket>,
    shared: Arc<SenderShared>,
    listen_thread: Option<JoinHandle<()>>,
    cur_gain: f32,
    tx_buf: Vec<u8>,
}

impl Default for SenderEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl SenderEngine {
    pub fn new() -> Self {
        Self {
            identity: None,
            sock: None,
            shared: Arc::new(SenderShared {
                running: AtomicBool::new(false),
                has_peer: AtomicBool::new(false),
                last_seen_ms: AtomicI64::new(0),
                peer_port: AtomicU32::new(0),
                gain_bits: AtomicI32::new(1.0f32.to_bits() as i32),
                peer: Mutex::new(None),
            }),
            listen_thread: None,
            cur_gain: 1.0,
            tx_buf: vec![0u8; AUDIO_HDR + MAX_PCM_BYTES + AEAD_TAG_BYTES],
        }
    }

    pub fn set_gain(&self, gain: f32) {
        let g = gain.clamp(0.0, 1.5);
        self.shared
            .gain_bits
            .store(g.to_bits() as i32, Ordering::Relaxed);
    }

    /// Starts the sender UDP socket and generates an ephemeral ML-KEM-768 keypair inside Rust.
    /// Returns `(pk_bytes[1184], sid[8])` — the private key NEVER leaves Rust memory.
    pub fn start(
        &mut self,
        port: u16,
        pin: &str,
    ) -> Result<([u8; EK_LEN], [u8; SID_BYTES]), &'static str> {
        if let Some(ref id) = self.identity
            && self.shared.running.load(Ordering::Acquire)
        {
            return Ok((id.ek_bytes, id.sid));
        }

        let identity = SenderPqIdentity::generate(pin)?;
        let sock = net_os::bind_udp_voice(port, 65_536).map_err(|_| "UDP bind failed")?;
        let sock_rx = sock.try_clone().map_err(|_| "UDP clone failed")?;

        let ek = identity.ek_bytes;
        let sid = identity.sid;
        self.identity = Some(identity);
        self.sock = Some(sock);
        self.cur_gain = f32::from_bits(self.shared.gain_bits.load(Ordering::Relaxed) as u32);
        self.shared.has_peer.store(false, Ordering::Release);
        self.shared.running.store(true, Ordering::Release);

        let shared = Arc::clone(&self.shared);
        self.listen_thread = Some(thread::spawn(move || {
            let mut buf = [0u8; 256];
            let mut plain = [0u8; HELLO_PAYLOAD];
            let mut pong_plain = [0u8; PONG_PAYLOAD];
            let mut pong_pkt = [0u8; CTRL_HDR + PONG_PAYLOAD + AEAD_TAG_BYTES];
            while shared.running.load(Ordering::Acquire) {
                let (n, src) = match sock_rx.recv_from(&mut buf) {
                    Ok(v) => v,
                    Err(e)
                        if e.kind() == ErrorKind::WouldBlock || e.kind() == ErrorKind::TimedOut =>
                    {
                        continue;
                    }
                    Err(_) => break,
                };
                if n != CTRL_HDR + HELLO_PAYLOAD + AEAD_TAG_BYTES || &buf[..4] != MAGIC_HELLO {
                    continue;
                }
                let src_ip = match src {
                    SocketAddr::V4(v4) => v4.ip().octets(),
                    SocketAddr::V6(_) => continue,
                };
                if !shared.has_peer.load(Ordering::Acquire) {
                    continue;
                }
                let mut guard = match shared.peer.lock() {
                    Ok(g) => g,
                    Err(_) => continue,
                };
                let Some(peer) = guard.as_mut() else {
                    continue;
                };
                if src_ip != peer.ip {
                    continue;
                }
                let mut nonce = [0u8; 12];
                nonce.copy_from_slice(&buf[4..16]);
                let mut tag = [0u8; AEAD_TAG_BYTES];
                tag.copy_from_slice(&buf[n - AEAD_TAG_BYTES..n]);
                if !crypto::aead_decrypt_detached(
                    &peer.ctrl_c2s_key,
                    &nonce,
                    &buf[..CTRL_HDR],
                    &buf[CTRL_HDR..CTRL_HDR + HELLO_PAYLOAD],
                    &tag,
                    &mut plain,
                ) {
                    continue;
                }
                if &plain[..6] != b"HELLO:" {
                    plain.zeroize();
                    continue;
                }
                let counter = u32::from_le_bytes([nonce[0], nonce[1], nonce[2], nonce[3]]);
                if counter == 0 || counter <= peer.last_hello_counter {
                    plain.zeroize();
                    continue;
                }
                peer.last_hello_counter = counter;
                let t1_us = u64::from_le_bytes([
                    plain[6], plain[7], plain[8], plain[9], plain[10], plain[11], plain[12],
                    plain[13],
                ]);
                let now_ms = net_os::now_ms();
                let now_us = net_os::now_us() as u64;
                shared
                    .peer_port
                    .store(u32::from(src.port()), Ordering::Relaxed);
                shared.last_seen_ms.store(now_ms, Ordering::Release);

                // Echo authenticated WBP4 pong with ctrl_s2c_key for sub-ms RTT measurement
                let mut pnonce = [0u8; 12];
                pnonce[..4].copy_from_slice(&counter.to_le_bytes());
                pnonce[4..12].copy_from_slice(&now_us.to_le_bytes());
                pong_plain[..5].copy_from_slice(b"PONG:");
                pong_plain[5..9].copy_from_slice(&counter.to_le_bytes());
                pong_plain[9..17].copy_from_slice(&t1_us.to_le_bytes());
                pong_plain[17..25].copy_from_slice(&now_us.to_le_bytes());
                pong_pkt[..4].copy_from_slice(MAGIC_PONG);
                pong_pkt[4..16].copy_from_slice(&pnonce);
                let (hdr_part, rest) = pong_pkt.split_at_mut(CTRL_HDR);
                let (ct_part, tag_part) = rest.split_at_mut(PONG_PAYLOAD);
                let ptag = crypto::aead_encrypt_detached(
                    &peer.ctrl_s2c_key,
                    &pnonce,
                    hdr_part,
                    &pong_plain,
                    ct_part,
                );
                tag_part.copy_from_slice(&ptag);
                drop(guard);
                let _ = sock_rx.send_to(&pong_pkt, src);
                plain.zeroize();
                pong_plain.zeroize();
            }
            plain.zeroize();
            pong_plain.zeroize();
        }));

        Ok((ek, sid))
    }

    pub fn local_port(&self) -> Option<u16> {
        self.sock.as_ref()?.local_addr().ok().map(|a| a.port())
    }

    pub fn rotate_pin(&mut self, new_pin: &str) -> bool {
        if !crypto::is_valid_pin(new_pin) {
            return false;
        }
        if let Some(ref mut id) = self.identity {
            id.pin = Zeroizing::new(new_pin.to_string());
            true
        } else {
            false
        }
    }

    /// Validates a client's `WBM2` handshake message using ML-KEM-768 decapsulation inside Rust.
    /// Installs session keys directly in Rust and returns `server_tag[32]` on success.
    #[allow(clippy::too_many_arguments)]
    pub fn accept_handshake(
        &mut self,
        ip: [u8; 4],
        udp_port: u16,
        kdf_salt: &[u8; SALT_BYTES],
        s_nonce: &[u8; NONCE_BYTES],
        c_nonce: &[u8; NONCE_BYTES],
        ct: &[u8; CT_LEN],
        client_tag: &[u8; TAG_BYTES],
    ) -> Option<[u8; TAG_BYTES]> {
        let id = self.identity.as_ref()?;
        let pin_key = crypto::derive_pin_key(&id.pin, kdf_salt).ok()?;
        let ss = crypto::mlkem_decaps(&id.dk, ct).ok()?;
        let ss_bytes = ss.into_bytes();
        let th = crypto::compute_transcript_hash(
            &id.ek_bytes,
            &id.sid,
            kdf_salt,
            s_nonce,
            c_nonce,
            ct,
            u32::from(udp_port),
        );
        let keys = crypto::derive_session_keys(&ss_bytes, &pin_key, kdf_salt, &th);
        let exp_client = crypto::compute_client_auth_tag(&keys.auth_key, &th);
        if !crypto::constant_time_eq(client_tag, &exp_client) {
            return None;
        }
        let server_tag = crypto::compute_server_auth_tag(&keys.auth_key, &th);

        if let Ok(mut guard) = self.shared.peer.lock() {
            *guard = Some(SenderPeer {
                ip,
                port: udp_port,
                audio_key: keys.audio_key,
                ctrl_c2s_key: keys.ctrl_c2s_key,
                ctrl_s2c_key: keys.ctrl_s2c_key,
                sid: id.sid,
                seq: 0,
                cur_epoch: 0,
                last_hello_counter: 0,
            });
        } else {
            return None;
        }
        self.shared
            .peer_port
            .store(u32::from(udp_port), Ordering::Relaxed);
        self.shared
            .last_seen_ms
            .store(net_os::now_ms(), Ordering::Release);
        self.shared.has_peer.store(true, Ordering::Release);
        Some(server_tag)
    }

    /// Encrypts and sends a PCM stereo i16 LE chunk. Returns `(has_peer << 8) | rms_level`.
    pub fn send_audio(&mut self, pcm_bytes: &[u8]) -> i32 {
        if !self.shared.running.load(Ordering::Relaxed)
            || pcm_bytes.is_empty()
            || pcm_bytes.len() > MAX_PCM_BYTES
            || pcm_bytes.len() % 4 != 0
        {
            return 0;
        }
        let samples = pcm_bytes.len() / 2;
        let mut pcm_i16_buf = [0i16; MAX_PCM_BYTES / 2];
        for i in 0..samples {
            pcm_i16_buf[i] = i16::from_le_bytes([pcm_bytes[i * 2], pcm_bytes[i * 2 + 1]]);
        }
        let lvl = compute_rms_level(&pcm_i16_buf[..samples]);

        if !self.shared.has_peer.load(Ordering::Acquire) {
            return lvl;
        }
        let now = net_os::now_ms();
        if now - self.shared.last_seen_ms.load(Ordering::Acquire) > 5000 {
            self.shared.has_peer.store(false, Ordering::Release);
            if let Ok(mut g) = self.shared.peer.lock() {
                *g = None;
            }
            return lvl;
        }

        let Some(ref sock) = self.sock else {
            return lvl;
        };

        let tgt_gain = f32::from_bits(self.shared.gain_bits.load(Ordering::Relaxed) as u32);
        let mut cg = self.cur_gain;
        let mut scaled_bytes = [0u8; MAX_PCM_BYTES];
        let pt_slice: &[u8] = if (tgt_gain - 1.0).abs() >= 0.001 || (cg - 1.0).abs() >= 0.001 {
            for (i, &s) in pcm_i16_buf[..samples].iter().enumerate() {
                cg += (tgt_gain - cg) * 0.004;
                let v = (f32::from(s) * cg).round().clamp(-32768.0, 32767.0) as i16;
                let b = v.to_le_bytes();
                scaled_bytes[i * 2] = b[0];
                scaled_bytes[i * 2 + 1] = b[1];
            }
            self.cur_gain = cg;
            &scaled_bytes[..pcm_bytes.len()]
        } else {
            pcm_bytes
        };

        let pkt_len = AUDIO_HDR + pcm_bytes.len() + AEAD_TAG_BYTES;
        let dst_ip: [u8; 4];
        {
            let mut guard = match self.shared.peer.lock() {
                Ok(g) => g,
                Err(_) => return lvl,
            };
            let Some(peer) = guard.as_mut() else {
                return lvl;
            };
            let s = peer.seq;
            peer.seq = peer.seq.wrapping_add(1);
            let ep = s >> 19;
            while peer.cur_epoch < ep {
                peer.cur_epoch += 1;
                crypto::ratchet_key(&mut peer.audio_key, peer.cur_epoch, &peer.sid);
            }
            dst_ip = peer.ip;

            let pkt = &mut self.tx_buf[..pkt_len];
            pkt[..4].copy_from_slice(MAGIC_AUDIO);
            pkt[4..12].copy_from_slice(&peer.sid);
            pkt[12..16].copy_from_slice(&s.to_be_bytes());

            let mut nonce = [0u8; 12];
            nonce.copy_from_slice(&pkt[4..16]);
            let (hdr_part, rest) = pkt.split_at_mut(AUDIO_HDR);
            let (ct_part, tag_part) = rest.split_at_mut(pcm_bytes.len());
            let tag =
                crypto::aead_encrypt_detached(&peer.audio_key, &nonce, hdr_part, pt_slice, ct_part);
            tag_part.copy_from_slice(&tag);
        }

        let port = self.shared.peer_port.load(Ordering::Relaxed) as u16;
        let dst = SocketAddrV4::new(Ipv4Addr::from(dst_ip), port);
        let _ = sock.send_to(&self.tx_buf[..pkt_len], dst);
        (1 << 8) | lvl
    }

    pub fn stop(&mut self) {
        self.shared.running.store(false, Ordering::Release);
        self.shared.has_peer.store(false, Ordering::Release);
        if let Some(t) = self.listen_thread.take() {
            let _ = t.join();
        }
        self.sock = None;
        if let Ok(mut g) = self.shared.peer.lock() {
            *g = None;
        }
        self.identity = None;
        self.tx_buf.zeroize();
    }
}

impl Drop for SenderEngine {
    fn drop(&mut self) {
        self.stop();
    }
}

#[derive(Zeroize, ZeroizeOnDrop)]
struct PendingSession {
    sender_ip: [u8; 4],
    sender_port: u16,
    keys: SessionKeys,
    expected_sid: [u8; SID_BYTES],
    transcript_hash: [u8; 32],
}

/// Separate playback state so the audio render thread NEVER contends with control/stats locks.
pub struct ReceiverPlayer {
    consumer: StereoConsumer,
    dsp: ReceiverDsp,
    delay_ms: Arc<AtomicI32>,
    jitter_ms: Arc<AtomicI32>,
    gain_bits: Arc<AtomicI32>,
    level: Arc<AtomicI32>,
    buf_ms: Arc<AtomicI32>,
    priming: Arc<AtomicBool>,
}

impl ReceiverPlayer {
    /// Renders stereo interleaved PCM i16 frames into `out_lr` with zero heap allocations.
    /// Returns `(rms_level, buf_ms)`.
    pub fn render(&mut self, out_lr: &mut [i16]) -> (i32, i32) {
        let d = self.delay_ms.load(Ordering::Relaxed);
        let j = self.jitter_ms.load(Ordering::Relaxed);
        let g = f32::from_bits(self.gain_bits.load(Ordering::Relaxed) as u32);
        let (lvl, bms) = self
            .dsp
            .render_frames(&self.consumer, out_lr, d, j, g, &self.priming);
        self.level.store(lvl, Ordering::Relaxed);
        self.buf_ms.store(bms, Ordering::Relaxed);
        (lvl, bms)
    }
}

pub struct ReceiverEngine {
    sock: Option<UdpSocket>,
    local_port: u16,
    pending: Option<PendingSession>,
    running: Arc<AtomicBool>,
    recv_thread: Option<JoinHandle<()>>,
    hello_thread: Option<JoinHandle<()>>,
    player: Arc<Mutex<Option<ReceiverPlayer>>>,

    delay_ms: Arc<AtomicI32>,
    gain_bits: Arc<AtomicI32>,
    level: Arc<AtomicI32>,
    pkt_per_sec: Arc<AtomicI32>,
    buf_ms: Arc<AtomicI32>,
    rejected: Arc<AtomicI32>,
    rtt_ms: Arc<AtomicI32>,
    jitter_ms: Arc<AtomicI32>,
    priming: Arc<AtomicBool>,
}

impl Default for ReceiverEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl ReceiverEngine {
    pub fn new() -> Self {
        Self {
            sock: None,
            local_port: 0,
            pending: None,
            running: Arc::new(AtomicBool::new(false)),
            recv_thread: None,
            hello_thread: None,
            player: Arc::new(Mutex::new(None)),
            delay_ms: Arc::new(AtomicI32::new(5)),
            gain_bits: Arc::new(AtomicI32::new(1.0f32.to_bits() as i32)),
            level: Arc::new(AtomicI32::new(0)),
            pkt_per_sec: Arc::new(AtomicI32::new(0)),
            buf_ms: Arc::new(AtomicI32::new(0)),
            rejected: Arc::new(AtomicI32::new(0)),
            rtt_ms: Arc::new(AtomicI32::new(0)),
            jitter_ms: Arc::new(AtomicI32::new(0)),
            priming: Arc::new(AtomicBool::new(true)),
        }
    }

    pub fn open(&mut self) -> Option<u16> {
        if self.sock.is_some() {
            return Some(self.local_port);
        }
        let sock = net_os::bind_udp_voice(0, 131_072).ok()?;
        let port = sock.local_addr().ok()?.port();
        self.sock = Some(sock);
        self.local_port = port;
        Some(port)
    }

    pub fn set_delay_ms(&self, ms: i32) {
        self.delay_ms.store(ms.clamp(0, 500), Ordering::Relaxed);
    }

    pub fn set_gain(&self, gain: f32) {
        self.gain_bits
            .store(gain.clamp(0.0, 1.5).to_bits() as i32, Ordering::Relaxed);
    }

    pub fn stats(&self) -> [i32; 6] {
        [
            self.level.load(Ordering::Relaxed),
            self.pkt_per_sec.load(Ordering::Relaxed),
            self.buf_ms.load(Ordering::Relaxed),
            self.rejected.load(Ordering::Relaxed),
            self.rtt_ms.load(Ordering::Relaxed),
            self.jitter_ms.load(Ordering::Relaxed),
        ]
    }

    pub fn player_handle(&self) -> Arc<Mutex<Option<ReceiverPlayer>>> {
        Arc::clone(&self.player)
    }

    pub fn render_audio(&self, out_lr: &mut [i16]) -> (i32, i32) {
        if let Ok(mut guard) = self.player.lock()
            && let Some(ref mut p) = *guard
        {
            return p.render(out_lr);
        }
        out_lr.fill(0);
        (0, 0)
    }

    /// Performs ML-KEM-768 encapsulation + `WBM2` key derivation inside Rust.
    /// Returns `ct[1088] || c_nonce[16] || client_tag[32]` (`1136` bytes).
    #[allow(clippy::too_many_arguments)]
    pub fn handshake_begin(
        &mut self,
        sender_ip: [u8; 4],
        sender_port: u16,
        local_udp_port: u16,
        pin: &str,
        pk: &[u8; EK_LEN],
        sid: &[u8; SID_BYTES],
        kdf_salt: &[u8; SALT_BYTES],
        s_nonce: &[u8; NONCE_BYTES],
    ) -> Option<Vec<u8>> {
        let pin_key = crypto::derive_pin_key(pin, kdf_salt).ok()?;
        let (ct, ss) = crypto::mlkem_encaps(pk).ok()?;
        let ss_bytes = ss.into_bytes();
        let mut c_nonce = [0u8; NONCE_BYTES];
        crypto::fill_random(&mut c_nonce).ok()?;

        let th = crypto::compute_transcript_hash(
            pk,
            sid,
            kdf_salt,
            s_nonce,
            &c_nonce,
            &ct,
            u32::from(local_udp_port),
        );
        let keys = crypto::derive_session_keys(&ss_bytes, &pin_key, kdf_salt, &th);
        let client_tag = crypto::compute_client_auth_tag(&keys.auth_key, &th);

        let mut out = Vec::with_capacity(CT_LEN + NONCE_BYTES + TAG_BYTES);
        out.extend_from_slice(&ct);
        out.extend_from_slice(&c_nonce);
        out.extend_from_slice(&client_tag);

        self.pending = Some(PendingSession {
            sender_ip,
            sender_port,
            keys,
            expected_sid: *sid,
            transcript_hash: th,
        });
        Some(out)
    }

    /// Verifies the server's mutual-auth tag and activates UDP + player state inside Rust.
    pub fn handshake_finish(&mut self, server_tag: &[u8; TAG_BYTES]) -> bool {
        let pending = match self.pending.take() {
            Some(p) => p,
            None => return false,
        };
        let exp_server =
            crypto::compute_server_auth_tag(&pending.keys.auth_key, &pending.transcript_hash);
        if !crypto::constant_time_eq(server_tag, &exp_server) {
            return false;
        }
        let Some(ref sock) = self.sock else {
            return false;
        };
        let Ok(sock_rx) = sock.try_clone() else {
            return false;
        };
        let Ok(sock_hello) = sock.try_clone() else {
            return false;
        };

        let (producer, consumer) = ring::stereo_ring();
        self.priming.store(true, Ordering::Relaxed);
        self.level.store(0, Ordering::Relaxed);
        self.pkt_per_sec.store(0, Ordering::Relaxed);
        self.buf_ms.store(0, Ordering::Relaxed);
        self.rejected.store(0, Ordering::Relaxed);
        self.rtt_ms.store(0, Ordering::Relaxed);
        self.jitter_ms.store(0, Ordering::Relaxed);

        let init_gain = f32::from_bits(self.gain_bits.load(Ordering::Relaxed) as u32);
        if let Ok(mut guard) = self.player.lock() {
            *guard = Some(ReceiverPlayer {
                consumer,
                dsp: ReceiverDsp::new(init_gain),
                delay_ms: Arc::clone(&self.delay_ms),
                jitter_ms: Arc::clone(&self.jitter_ms),
                gain_bits: Arc::clone(&self.gain_bits),
                level: Arc::clone(&self.level),
                buf_ms: Arc::clone(&self.buf_ms),
                priming: Arc::clone(&self.priming),
            });
        } else {
            return false;
        }

        self.running.store(true, Ordering::Release);
        let running_h = Arc::clone(&self.running);
        let ctrl_c2s = pending.keys.ctrl_c2s_key;
        let sender_ip = pending.sender_ip;
        let sender_port = pending.sender_port;

        self.hello_thread = Some(thread::spawn(move || {
            let dst = SocketAddrV4::new(Ipv4Addr::from(sender_ip), sender_port);
            let mut msg = [0u8; HELLO_PAYLOAD];
            let mut pkt = [0u8; CTRL_HDR + HELLO_PAYLOAD + AEAD_TAG_BYTES];
            let mut counter = 1u32;
            while running_h.load(Ordering::Acquire) {
                let t1_us = net_os::now_us() as u64;
                msg[..6].copy_from_slice(b"HELLO:");
                msg[6..14].copy_from_slice(&t1_us.to_le_bytes());
                let mut nonce = [0u8; 12];
                nonce[..4].copy_from_slice(&counter.to_le_bytes());
                nonce[4..12].copy_from_slice(&t1_us.to_le_bytes());
                counter = counter.wrapping_add(1).max(1);

                pkt[..4].copy_from_slice(MAGIC_HELLO);
                pkt[4..16].copy_from_slice(&nonce);
                let (hdr_part, rest) = pkt.split_at_mut(CTRL_HDR);
                let (ct_part, tag_part) = rest.split_at_mut(HELLO_PAYLOAD);
                let tag = crypto::aead_encrypt_detached(&ctrl_c2s, &nonce, hdr_part, &msg, ct_part);
                tag_part.copy_from_slice(&tag);
                let _ = sock_hello.send_to(&pkt, dst);

                for _ in 0..5 {
                    if !running_h.load(Ordering::Acquire) {
                        break;
                    }
                    thread::sleep(Duration::from_millis(100));
                }
            }
            msg.zeroize();
        }));

        let running_r = Arc::clone(&self.running);
        let mut ratchet = ReceiverRatchet::new(pending.keys.audio_key, pending.expected_sid);
        let ctrl_s2c = pending.keys.ctrl_s2c_key;
        let pkt_per_sec = Arc::clone(&self.pkt_per_sec);
        let rejected = Arc::clone(&self.rejected);
        let rtt_ms = Arc::clone(&self.rtt_ms);
        let jitter_ms = Arc::clone(&self.jitter_ms);

        self.recv_thread = Some(thread::spawn(move || {
            net_os::boost_audio_thread_priority();
            let mut buf = [0u8; AUDIO_HDR + MAX_PCM_BYTES + AEAD_TAG_BYTES + 32];
            let mut pcm_bytes = [0u8; MAX_PCM_BYTES];
            let mut pcm_i16 = [0i16; MAX_PCM_BYTES / 2];
            let mut pong_plain = [0u8; PONG_PAYLOAD];
            let mut replay = ReplayWindow::default();
            let mut reorder = ReorderBuffer::new();
            let mut jitter = JitterEstimator::default();
            let mut last_pong_counter = 0u32;
            let mut smooth_rtt_us = 0i64;
            let mut ok_count = 0i32;
            let mut bad_count = 0i32;
            let mut sec_start = net_os::now_ms();

            while running_r.load(Ordering::Acquire) {
                let n = match sock_rx.recv_from(&mut buf) {
                    Ok((len, SocketAddr::V4(v4))) if v4.ip().octets() == sender_ip => len,
                    Ok(_) => 0,
                    Err(e)
                        if e.kind() == ErrorKind::WouldBlock || e.kind() == ErrorKind::TimedOut =>
                    {
                        0
                    }
                    Err(_) => break,
                };
                let now = net_os::now_ms();

                if n == CTRL_HDR + PONG_PAYLOAD + AEAD_TAG_BYTES && &buf[..4] == MAGIC_PONG {
                    let mut nonce = [0u8; 12];
                    nonce.copy_from_slice(&buf[4..16]);
                    let mut tag = [0u8; AEAD_TAG_BYTES];
                    tag.copy_from_slice(&buf[n - AEAD_TAG_BYTES..n]);
                    if crypto::aead_decrypt_detached(
                        &ctrl_s2c,
                        &nonce,
                        &buf[..CTRL_HDR],
                        &buf[CTRL_HDR..CTRL_HDR + PONG_PAYLOAD],
                        &tag,
                        &mut pong_plain,
                    ) && &pong_plain[..5] == b"PONG:"
                    {
                        let p_counter = u32::from_le_bytes([
                            pong_plain[5],
                            pong_plain[6],
                            pong_plain[7],
                            pong_plain[8],
                        ]);
                        if p_counter > last_pong_counter {
                            last_pong_counter = p_counter;
                            let t1_us = u64::from_le_bytes([
                                pong_plain[9],
                                pong_plain[10],
                                pong_plain[11],
                                pong_plain[12],
                                pong_plain[13],
                                pong_plain[14],
                                pong_plain[15],
                                pong_plain[16],
                            ]) as i64;
                            let now_us = net_os::now_us();
                            let sample_rtt_us = (now_us - t1_us).clamp(0, 9_999_000);
                            smooth_rtt_us = if smooth_rtt_us == 0 {
                                sample_rtt_us
                            } else {
                                (smooth_rtt_us * 3 + sample_rtt_us) / 4
                            };
                            rtt_ms.store(((smooth_rtt_us + 500) / 1000) as i32, Ordering::Relaxed);
                        }
                    }
                    pong_plain.zeroize();
                } else if n >= AUDIO_HDR + AEAD_TAG_BYTES + 4 && &buf[..4] == MAGIC_AUDIO {
                    let pcm_len = n - AUDIO_HDR - AEAD_TAG_BYTES;
                    if pcm_len <= MAX_PCM_BYTES && pcm_len % 4 == 0 {
                        let mut hdr = [0u8; AUDIO_HDR];
                        hdr.copy_from_slice(&buf[..AUDIO_HDR]);
                        let mut tag = [0u8; AEAD_TAG_BYTES];
                        tag.copy_from_slice(&buf[n - AEAD_TAG_BYTES..n]);
                        if let Some(seq) = ratchet.try_decrypt_audio(
                            &mut replay,
                            &hdr,
                            &buf[AUDIO_HDR..AUDIO_HDR + pcm_len],
                            &tag,
                            &mut pcm_bytes[..pcm_len],
                        ) {
                            let samples = pcm_len / 2;
                            for i in 0..samples {
                                pcm_i16[i] =
                                    i16::from_le_bytes([pcm_bytes[i * 2], pcm_bytes[i * 2 + 1]]);
                            }
                            jitter_ms
                                .store(jitter.update(seq, now, samples / 2), Ordering::Relaxed);
                            reorder.insert(seq, &pcm_i16[..samples], now);
                            ok_count += 1;
                        } else {
                            bad_count += 1;
                        }
                    } else {
                        bad_count += 1;
                    }
                }

                reorder.flush(now, &producer);

                if now - sec_start >= 1000 {
                    pkt_per_sec.store(ok_count, Ordering::Relaxed);
                    rejected.store(bad_count, Ordering::Relaxed);
                    ok_count = 0;
                    bad_count = 0;
                    sec_start = now;
                }
            }

            pcm_bytes.zeroize();
            pcm_i16.zeroize();
            pong_plain.zeroize();
            reorder.clear();
        }));

        true
    }

    pub fn stop(&mut self) {
        self.running.store(false, Ordering::Release);
        if let Some(t) = self.recv_thread.take() {
            let _ = t.join();
        }
        if let Some(t) = self.hello_thread.take() {
            let _ = t.join();
        }
        if let Ok(mut guard) = self.player.lock() {
            *guard = None;
        }
        self.sock = None;
        self.pending = None;
        self.local_port = 0;
        self.level.store(0, Ordering::Relaxed);
        self.pkt_per_sec.store(0, Ordering::Relaxed);
        self.buf_ms.store(0, Ordering::Relaxed);
        self.rejected.store(0, Ordering::Relaxed);
        self.rtt_ms.store(0, Ordering::Relaxed);
        self.jitter_ms.store(0, Ordering::Relaxed);
    }
}

impl Drop for ReceiverEngine {
    fn drop(&mut self) {
        self.stop();
    }
}
