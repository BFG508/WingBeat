#![forbid(unsafe_code)]

use std::sync::Arc;
use std::sync::atomic::{AtomicI16, AtomicU32, Ordering};

pub const RING_CAP: usize = 65_536;
const RING_MASK: usize = RING_CAP - 1;

struct RingInner {
    data: Box<[AtomicI16]>,
    head: AtomicU32,
    tail: AtomicU32,
}

impl RingInner {
    fn new() -> Self {
        let mut v = Vec::with_capacity(RING_CAP * 2);
        for _ in 0..(RING_CAP * 2) {
            v.push(AtomicI16::new(0));
        }
        Self {
            data: v.into_boxed_slice(),
            head: AtomicU32::new(0),
            tail: AtomicU32::new(0),
        }
    }
}

/// Producer half of the strict lock-free SPSC stereo ring buffer.
/// Does NOT implement `Clone`; statically incapable of writing `tail`.
pub struct StereoProducer {
    inner: Arc<RingInner>,
}

/// Consumer half of the strict lock-free SPSC stereo ring buffer.
/// Does NOT implement `Clone`; sole writer of `tail`.
pub struct StereoConsumer {
    inner: Arc<RingInner>,
}

pub fn stereo_ring() -> (StereoProducer, StereoConsumer) {
    let inner = Arc::new(RingInner::new());
    (
        StereoProducer {
            inner: Arc::clone(&inner),
        },
        StereoConsumer { inner },
    )
}

impl StereoProducer {
    /// Pushes stereo interleaved PCM frames (`len == frames * 2`).
    /// Never modifies `tail`; excess frames are dropped cleanly if full.
    pub fn push(&self, frames_lr: &[i16]) -> usize {
        let count = frames_lr.len() / 2;
        if count == 0 {
            return 0;
        }
        let h = self.inner.head.load(Ordering::Relaxed);
        let t = self.inner.tail.load(Ordering::Acquire);
        let used = h.wrapping_sub(t) as usize;
        let free = (RING_CAP - 1).saturating_sub(used);
        let to_write = count.min(free);
        for i in 0..to_write {
            let idx = ((h.wrapping_add(i as u32) as usize) & RING_MASK) * 2;
            self.inner.data[idx].store(frames_lr[i * 2], Ordering::Relaxed);
            self.inner.data[idx + 1].store(frames_lr[i * 2 + 1], Ordering::Relaxed);
        }
        if to_write > 0 {
            self.inner
                .head
                .store(h.wrapping_add(to_write as u32), Ordering::Release);
        }
        to_write
    }
}

impl StereoConsumer {
    #[inline]
    pub fn available(&self) -> usize {
        let h = self.inner.head.load(Ordering::Acquire);
        let t = self.inner.tail.load(Ordering::Relaxed);
        h.wrapping_sub(t) as usize
    }

    #[inline]
    pub fn peek_quad(&self, offset: usize, avail: usize) -> [(f32, f32); 4] {
        let t = self.inner.tail.load(Ordering::Relaxed) as usize;
        let om1 = offset.saturating_sub(1);
        let op1 = if offset + 1 < avail {
            offset + 1
        } else {
            offset
        };
        let op2 = if offset + 2 < avail { offset + 2 } else { op1 };

        let load_pair = |off: usize| -> (f32, f32) {
            let idx = ((t.wrapping_add(off)) & RING_MASK) * 2;
            (
                f32::from(self.inner.data[idx].load(Ordering::Relaxed)),
                f32::from(self.inner.data[idx + 1].load(Ordering::Relaxed)),
            )
        };

        [
            load_pair(om1),
            load_pair(offset),
            load_pair(op1),
            load_pair(op2),
        ]
    }

    #[inline]
    pub fn advance(&self, count: usize) {
        let t = self.inner.tail.load(Ordering::Relaxed);
        self.inner
            .tail
            .store(t.wrapping_add(count as u32), Ordering::Release);
    }
}
