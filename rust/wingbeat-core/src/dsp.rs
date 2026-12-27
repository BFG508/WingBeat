#![forbid(unsafe_code)]

use crate::ring::StereoConsumer;
use std::sync::atomic::{AtomicBool, Ordering};

pub const PLC_FRAMES: usize = 64;
pub const FADE_IN_FRAMES: u32 = 48; // 1 ms click-free ramp on start/recovery/overflow trim

#[inline]
pub fn compute_rms_level(pcm: &[i16]) -> i32 {
    if pcm.is_empty() {
        return 0;
    }
    let mut sum: u64 = 0;
    for &s in pcm {
        let v = i64::from(s);
        sum = sum.wrapping_add((v * v) as u64);
    }
    let rms = ((sum as f64) / (pcm.len() as f64)).sqrt();
    if rms < 15.0 {
        return 0;
    }
    let db = 20.0 * (rms / 32768.0).log10();
    let pct = (((db + 55.0) / 55.0) * 100.0).round() as i32;
    pct.clamp(1, 100)
}

#[inline]
pub fn catmull_rom(p0: f32, p1: f32, p2: f32, p3: f32, t: f32) -> f32 {
    let a0 = -0.5 * p0 + 1.5 * p1 - 1.5 * p2 + 0.5 * p3;
    let a1 = p0 - 2.5 * p1 + 2.0 * p2 - 0.5 * p3;
    let a2 = -0.5 * p0 + 0.5 * p2;
    let a3 = p1;
    ((a0 * t + a1) * t + a2) * t + a3
}

pub struct ReceiverDsp {
    pub frac_pos: f64,
    pub rate: f64,
    pub integral_err: f64,
    pub cur_gain: f32,
    pub fade_in_rem: u32,
    pub adaptive_target_ms: f64,
    last_user_delay_ms: i32,
    plc_buf: [i16; PLC_FRAMES * 2],
    plc_write: usize,
    xfade_buf: [i16; (FADE_IN_FRAMES as usize) * 2],
    xfade_rem: u32,
}

impl Default for ReceiverDsp {
    fn default() -> Self {
        Self::new(1.0)
    }
}

impl ReceiverDsp {
    pub fn new(initial_gain: f32) -> Self {
        Self {
            frac_pos: 0.0,
            rate: 1.0,
            integral_err: 0.0,
            cur_gain: initial_gain,
            fade_in_rem: FADE_IN_FRAMES,
            adaptive_target_ms: 5.0,
            last_user_delay_ms: 5,
            plc_buf: [0i16; PLC_FRAMES * 2],
            plc_write: 0,
            xfade_buf: [0i16; (FADE_IN_FRAMES as usize) * 2],
            xfade_rem: 0,
        }
    }

    /// Real-time audio callback renderer: zero heap allocations, zero locks, zero panics.
    /// Returns `(rms_level, buf_ms)`.
    pub fn render_frames(
        &mut self,
        consumer: &StereoConsumer,
        out_lr: &mut [i16],
        delay_ms: i32,
        jitter_ms: i32,
        tgt_gain: f32,
        priming: &AtomicBool,
    ) -> (i32, i32) {
        let num_frames = out_lr.len() / 2;
        let dt = (num_frames as f64) / 48_000.0;
        let dt_scale = (dt / 0.004).clamp(0.25, 4.0);

        // Adaptive jitter-aware target buffer (fast attack, slow release; instant on user change)
        let floor_ms = delay_ms.max(2) as f64;
        let jitter_target = if jitter_ms > 0 {
            (f64::from(jitter_ms) * 2.5 + 4.0).clamp(5.0, 45.0)
        } else {
            0.0
        };
        let desired_ms = floor_ms.max(jitter_target);
        if delay_ms != self.last_user_delay_ms {
            self.adaptive_target_ms = desired_ms;
            self.last_user_delay_ms = delay_ms;
        } else if desired_ms > self.adaptive_target_ms {
            self.adaptive_target_ms +=
                (desired_ms - self.adaptive_target_ms) * (15.0 * dt).min(1.0);
        } else {
            self.adaptive_target_ms -=
                (self.adaptive_target_ms - desired_ms) * (0.25 * dt).min(1.0);
        }

        let target = ((self.adaptive_target_ms * 48.0).round() as usize).max(96);
        let mut avail = consumer.available();

        if priming.load(Ordering::Relaxed) {
            if avail < target {
                out_lr.fill(0);
                return (0, (avail / 48) as i32);
            }
            priming.store(false, Ordering::Relaxed);
            self.frac_pos = 0.0;
            self.rate = 1.0;
            self.integral_err = 0.0;
            self.fade_in_rem = FADE_IN_FRAMES;
            self.xfade_rem = 0;
        }

        // Click-free 1 ms crossfade when trimming excessive buffer growth
        if avail > target + 2400 {
            let snap_base = (self.frac_pos as usize).min(avail.saturating_sub(1));
            for k in 0..(FADE_IN_FRAMES as usize) {
                let off = (snap_base + k).min(avail.saturating_sub(1));
                let [_, (sl, sr), _, _] = consumer.peek_quad(off, avail);
                self.xfade_buf[k * 2] = sl.round().clamp(-32768.0, 32767.0) as i16;
                self.xfade_buf[k * 2 + 1] = sr.round().clamp(-32768.0, 32767.0) as i16;
            }
            self.xfade_rem = FADE_IN_FRAMES;
            consumer.advance(avail - target);
            avail = target;
            self.frac_pos = 0.0;
            self.integral_err *= 0.5;
        }

        // dt-normalized PI clock-drift controller with anti-windup clamp
        let err = (avail as f64) - (target as f64);
        self.integral_err =
            (self.integral_err + err * 0.000_000_001_8 * dt_scale).clamp(-0.002, 0.002);
        let target_rate = (1.0 + err * 0.000_003_2 + self.integral_err).clamp(0.994, 1.006);
        let smooth = 1.0 - 0.96_f64.powf(dt_scale);
        self.rate += (target_rate - self.rate) * smooth;

        let mut pos = self.frac_pos;
        let mut cg = self.cur_gain;
        let mut fi_rem = self.fade_in_rem;
        let mut xf_rem = self.xfade_rem;

        for i in 0..num_frames {
            let idx = pos as usize;
            if idx + 1 >= avail {
                // Soft Packet Loss Concealment: replay & exponentially decay last 64-frame waveform
                let mut fade = 0.95f32;
                let mut p_idx = self.plc_write;
                for k in i..num_frames {
                    let slot = (p_idx % PLC_FRAMES) * 2;
                    out_lr[k * 2] = (f32::from(self.plc_buf[slot]) * fade) as i16;
                    out_lr[k * 2 + 1] = (f32::from(self.plc_buf[slot + 1]) * fade) as i16;
                    fade *= 0.95;
                    p_idx = p_idx.wrapping_add(1);
                }
                consumer.advance(avail);
                priming.store(true, Ordering::Relaxed);
                self.fade_in_rem = FADE_IN_FRAMES;
                self.xfade_rem = 0;
                self.cur_gain = cg;
                return (0, 0);
            }

            let [(lm1, rm1), (l0, r0), (l1, r1), (l2, r2)] = consumer.peek_quad(idx, avail);
            let f = (pos - (idx as f64)) as f32;
            cg += (tgt_gain - cg) * 0.005;
            let env = if fi_rem > 0 {
                let e = ((FADE_IN_FRAMES - fi_rem + 1) as f32) / (FADE_IN_FRAMES as f32);
                fi_rem -= 1;
                e
            } else {
                1.0
            };
            let mut raw_l = catmull_rom(lm1, l0, l1, l2, f);
            let mut raw_r = catmull_rom(rm1, r0, r1, r2, f);
            if xf_rem > 0 {
                let xf_idx = (FADE_IN_FRAMES - xf_rem) as usize;
                let alpha = ((xf_idx + 1) as f32) / (FADE_IN_FRAMES as f32);
                let old_l = f32::from(self.xfade_buf[xf_idx * 2]);
                let old_r = f32::from(self.xfade_buf[xf_idx * 2 + 1]);
                raw_l = old_l * (1.0 - alpha) + raw_l * alpha;
                raw_r = old_r * (1.0 - alpha) + raw_r * alpha;
                xf_rem -= 1;
            }
            let gain_scale = cg * env;
            let l = (raw_l * gain_scale).round().clamp(-32768.0, 32767.0) as i16;
            let r = (raw_r * gain_scale).round().clamp(-32768.0, 32767.0) as i16;
            out_lr[i * 2] = l;
            out_lr[i * 2 + 1] = r;
            let slot = (self.plc_write % PLC_FRAMES) * 2;
            self.plc_buf[slot] = l;
            self.plc_buf[slot + 1] = r;
            self.plc_write = self.plc_write.wrapping_add(1);
            pos += self.rate;
        }

        let consumed = (pos as usize).min(avail);
        consumer.advance(consumed);
        self.frac_pos = pos - (consumed as f64);
        self.cur_gain = cg;
        self.fade_in_rem = fi_rem;
        self.xfade_rem = xf_rem;

        let level = compute_rms_level(out_lr);
        let buf_ms = ((avail - consumed) / 48) as i32;
        (level, buf_ms)
    }
}
