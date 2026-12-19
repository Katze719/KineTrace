use std::sync::mpsc::{self, Receiver, SyncSender};

/// Recycle owned buffers. A live producer can skip a frame without waiting.
/// Offline replay uses take() to apply backpressure to the decoder.
pub struct Pool<T> {
    free: Receiver<T>,
    sender: SyncSender<T>,
}
impl<T> Pool<T> {
    pub fn new(count: usize, mut alloc: impl FnMut() -> T) -> Self {
        let (sender, free) = mpsc::sync_channel(count);
        for _ in 0..count {
            sender.send(alloc()).unwrap();
        }
        Self { free, sender }
    }
    pub fn take(&self, stop: &std::sync::atomic::AtomicBool) -> Option<T> {
        while !stop.load(std::sync::atomic::Ordering::Acquire) {
            if let Ok(frame) = self
                .free
                .recv_timeout(std::time::Duration::from_millis(100))
            {
                return Some(frame);
            }
        }
        None
    }
    pub fn try_take(&self) -> Option<T> {
        self.free.try_recv().ok()
    }
    pub fn recycler(&self) -> SyncSender<T> {
        self.sender.clone()
    }
}

#[derive(Default)]
pub struct Adaptive {
    pub quality: u8,
    hot: u32,
    cool: u32,
}
impl Adaptive {
    /// 0 full, 1 sparse redetection, 2 smaller search and fewer corners.
    pub fn observe(&mut self, latency_us: u64, thermal: i32) -> Option<&'static str> {
        let overloaded = latency_us > 30_000 || thermal >= 3;
        self.hot = if overloaded { self.hot + 1 } else { 0 };
        self.cool = if latency_us < 18_000 && thermal <= 1 {
            self.cool + 1
        } else {
            0
        };
        if self.hot >= 15 && self.quality < 2 {
            self.hot = 0;
            self.quality += 1;
            return Some(if thermal >= 3 { "thermal" } else { "latency" });
        }
        if self.cool >= 150 && self.quality > 0 {
            self.cool = 0;
            self.quality -= 1;
            return Some("stable");
        }
        None
    }
}
pub fn percentiles(us: &mut [u64]) -> [u64; 3] {
    us.sort_unstable();
    [50, 95, 99].map(|p| {
        us.get((p * us.len()).div_ceil(100).saturating_sub(1))
            .copied()
            .unwrap_or(0)
    })
}
