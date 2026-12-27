#![forbid(unsafe_code)]

use crate::crypto::{self, AEAD_TAG_BYTES, KEY_BYTES, SID_BYTES};
use crate::ring::StereoProducer;
use zeroize::{Zeroize, ZeroizeOnDrop};

pub const MAX_PCM_BYTES: usize = 1200;
pub const REORDER_SLOTS: usize = 32;
const REORDER_MASK: usize = REORDER_SLOTS - 1;
pub const REORDER_MAX_WAIT_MS: i64 = 8;
pub const MAX_EPOCH_JUMP: u32 = 4;
const PLC_TAIL_SAMPLES: usize = 128; // 64 stereo frames
const DEFAULT_PACKET_SAMPLES: usize = 480; // 240 stereo frames (5 ms at 48 kHz)

/// 64-packet sliding anti-replay window.
#[derive(Default)]
pub struct ReplayWindow {
    has_first: bool,
    max_seq: u32,
    mask: u64,
}

impl ReplayWindow {
    pub fn would_accept(&self, seq: u32) -> bool {
        if !self.has_first {
            return true;
        }
        if seq > self.max_seq {
            return true;
        }
        let diff = self.max_seq - seq;
        if diff >= 64 {
            return false;
        }
        (self.mask & (1u64 << diff)) == 0
    }

    pub fn commit(&mut self, seq: u32) {
        if !self.has_first {
            self.has_first = true;
            self.max_seq = seq;
            self.mask = 1u64;
            return;
        }
        if seq > self.max_seq {
            let diff = seq - self.max_seq;
            self.mask = if diff >= 64 {
                1u64
            } else {
                (self.mask << diff) | 1u64
            };
            self.max_seq = seq;
            return;
        }
        let diff = self.max_seq - seq;
        if diff < 64 {
            self.mask |= 1u64 << diff;
        }
    }
}

#[derive(Clone, Copy)]
struct ReorderSlot {
    valid: bool,
    seq: u32,
    samples: usize,
    arrival_ms: i64,
    pcm: [i16; MAX_PCM_BYTES / 2],
}

impl Default for ReorderSlot {
    fn default() -> Self {
        Self {
            valid: false,
            seq: 0,
            samples: 0,
            arrival_ms: 0,
            pcm: [0i16; MAX_PCM_BYTES / 2],
        }
    }
}

/// Fixed-size zero-allocation 32-slot UDP packet reorder buffer with timeline-preserving PLC.
pub struct ReorderBuffer {
    slots: Box<[ReorderSlot; REORDER_SLOTS]>,
    has_emit: bool,
    next_emit_seq: u32,
    last_packet_samples: usize,
    last_tail: [i16; PLC_TAIL_SAMPLES],
    tail_len: usize,
    plc_scratch: [i16; MAX_PCM_BYTES / 2],
}

impl Default for ReorderBuffer {
    fn default() -> Self {
        Self::new()
    }
}

impl ReorderBuffer {
    pub fn new() -> Self {
        Self {
            slots: Box::new([ReorderSlot::default(); REORDER_SLOTS]),
            has_emit: false,
            next_emit_seq: 0,
            last_packet_samples: DEFAULT_PACKET_SAMPLES,
            last_tail: [0i16; PLC_TAIL_SAMPLES],
            tail_len: 0,
            plc_scratch: [0i16; MAX_PCM_BYTES / 2],
        }
    }

    pub fn clear(&mut self) {
        for s in self.slots.iter_mut() {
            s.valid = false;
            s.pcm.fill(0);
        }
        self.has_emit = false;
        self.next_emit_seq = 0;
        self.last_packet_samples = DEFAULT_PACKET_SAMPLES;
        self.last_tail.fill(0);
        self.tail_len = 0;
        self.plc_scratch.fill(0);
    }

    pub fn insert(&mut self, seq: u32, pcm_lr: &[i16], arrival_ms: i64) {
        if pcm_lr.len() > MAX_PCM_BYTES / 2 {
            return;
        }
        if !self.has_emit {
            self.has_emit = true;
            self.next_emit_seq = seq;
        }
        if seq < self.next_emit_seq {
            return;
        }
        if seq - self.next_emit_seq >= REORDER_SLOTS as u32 {
            for s in self.slots.iter_mut() {
                s.valid = false;
            }
            self.next_emit_seq = seq;
        }
        let slot = &mut self.slots[(seq as usize) & REORDER_MASK];
        slot.valid = true;
        slot.seq = seq;
        slot.samples = pcm_lr.len();
        slot.arrival_ms = arrival_ms;
        slot.pcm[..pcm_lr.len()].copy_from_slice(pcm_lr);
    }

    fn emit_plc_packet(&mut self, producer: &StereoProducer) {
        let samples = self.last_packet_samples.min(MAX_PCM_BYTES / 2) & !1;
        let frames = samples / 2;
        if frames == 0 {
            return;
        }
        let tail_frames = self.tail_len / 2;
        if tail_frames == 0 {
            self.plc_scratch[..samples].fill(0);
            producer.push(&self.plc_scratch[..samples]);
            return;
        }
        let mut gain = 0.97f32;
        for f in 0..frames {
            let tf = f % tail_frames;
            let l = (f32::from(self.last_tail[tf * 2]) * gain)
                .round()
                .clamp(-32768.0, 32767.0) as i16;
            let r = (f32::from(self.last_tail[tf * 2 + 1]) * gain)
                .round()
                .clamp(-32768.0, 32767.0) as i16;
            self.plc_scratch[f * 2] = l;
            self.plc_scratch[f * 2 + 1] = r;
            gain *= 0.97;
        }
        producer.push(&self.plc_scratch[..samples]);
        for s in self.last_tail[..self.tail_len].iter_mut() {
            *s = (f32::from(*s) * gain).round().clamp(-32768.0, 32767.0) as i16;
        }
    }

    pub fn flush(&mut self, now_ms: i64, producer: &StereoProducer) {
        if !self.has_emit {
            return;
        }
        loop {
            let idx = (self.next_emit_seq as usize) & REORDER_MASK;
            if self.slots[idx].valid && self.slots[idx].seq == self.next_emit_seq {
                let n = self.slots[idx].samples;
                producer.push(&self.slots[idx].pcm[..n]);
                if n > 0 && n % 2 == 0 {
                    self.last_packet_samples = n;
                    let copy_n = n.min(PLC_TAIL_SAMPLES);
                    let start = n - copy_n;
                    self.last_tail[..copy_n].copy_from_slice(&self.slots[idx].pcm[start..n]);
                    self.tail_len = copy_n;
                }
                self.slots[idx].valid = false;
                self.next_emit_seq = self.next_emit_seq.wrapping_add(1);
                continue;
            }

            let mut should_skip = false;
            let mut queued_ahead = 0u32;
            for step in 1..REORDER_SLOTS {
                let cand = self.next_emit_seq.wrapping_add(step as u32);
                let ahead = &self.slots[(cand as usize) & REORDER_MASK];
                if ahead.valid && ahead.seq == cand {
                    queued_ahead += 1;
                    if now_ms - ahead.arrival_ms >= REORDER_MAX_WAIT_MS || queued_ahead >= 8 {
                        should_skip = true;
                        break;
                    }
                }
            }
            if should_skip {
                self.emit_plc_packet(producer);
                self.next_emit_seq = self.next_emit_seq.wrapping_add(1);
                continue;
            }
            break;
        }
    }
}

/// RFC 3550 EWMA packet arrival jitter estimator (ms).
#[derive(Default)]
pub struct JitterEstimator {
    has_ref: bool,
    prev_arrival_ms: i64,
    prev_seq: u32,
    jitter: f64,
}

impl JitterEstimator {
    pub fn update(&mut self, seq: u32, now_ms: i64, packet_frames: usize) -> i32 {
        if self.has_ref && seq > self.prev_seq && seq - self.prev_seq < 20 {
            let pkt_ms = (packet_frames.max(1) as f64) / 48.0;
            let expected = f64::from(seq - self.prev_seq) * pkt_ms;
            let actual = (now_ms - self.prev_arrival_ms) as f64;
            let d = (actual - expected).abs();
            self.jitter += (d - self.jitter) / 16.0;
        }
        self.prev_arrival_ms = now_ms;
        self.prev_seq = seq;
        self.has_ref = true;
        self.jitter.round() as i32
    }
}

/// Receiver-side epoch ratchet that NEVER commits state until Poly1305 succeeds.
#[derive(Zeroize, ZeroizeOnDrop)]
pub struct ReceiverRatchet {
    audio_key: [u8; KEY_BYTES],
    prev_epoch_key: [u8; KEY_BYTES],
    expected_sid: [u8; SID_BYTES],
    cur_epoch: u32,
    prev_epoch: u32,
    has_prev_epoch: bool,
}

impl ReceiverRatchet {
    pub fn new(base_audio_key: [u8; KEY_BYTES], expected_sid: [u8; SID_BYTES]) -> Self {
        Self {
            audio_key: base_audio_key,
            prev_epoch_key: [0u8; KEY_BYTES],
            expected_sid,
            cur_epoch: 0,
            prev_epoch: 0,
            has_prev_epoch: false,
        }
    }

    pub fn try_decrypt_audio(
        &mut self,
        replay: &mut ReplayWindow,
        header: &[u8; 16],
        ct: &[u8],
        tag: &[u8; AEAD_TAG_BYTES],
        pt_out: &mut [u8],
    ) -> Option<u32> {
        if &header[4..12] != self.expected_sid.as_slice() {
            return None;
        }
        let seq = u32::from_be_bytes([header[12], header[13], header[14], header[15]]);
        if !replay.would_accept(seq) {
            return None;
        }

        let ep = seq >> 19;
        let mut nonce = [0u8; 12];
        nonce.copy_from_slice(&header[4..16]);

        let mut cand_key = [0u8; KEY_BYTES];
        let mut ratcheted = false;
        let mut tmp_epoch = self.cur_epoch;

        let ok = if ep == self.cur_epoch {
            crypto::aead_decrypt_detached(&self.audio_key, &nonce, header, ct, tag, pt_out)
        } else if self.has_prev_epoch && ep == self.prev_epoch {
            crypto::aead_decrypt_detached(&self.prev_epoch_key, &nonce, header, ct, tag, pt_out)
        } else if ep > self.cur_epoch && ep <= self.cur_epoch.saturating_add(MAX_EPOCH_JUMP) {
            cand_key.copy_from_slice(&self.audio_key);
            while tmp_epoch < ep {
                tmp_epoch += 1;
                crypto::ratchet_key(&mut cand_key, tmp_epoch, &self.expected_sid);
            }
            ratcheted = true;
            crypto::aead_decrypt_detached(&cand_key, &nonce, header, ct, tag, pt_out)
        } else {
            false
        };

        if ok {
            if ratcheted {
                self.prev_epoch_key.copy_from_slice(&self.audio_key);
                self.prev_epoch = self.cur_epoch;
                self.has_prev_epoch = true;
                self.audio_key.copy_from_slice(&cand_key);
                self.cur_epoch = tmp_epoch;
            }
            replay.commit(seq);
            cand_key.zeroize();
            Some(seq)
        } else {
            cand_key.zeroize();
            None
        }
    }
}
