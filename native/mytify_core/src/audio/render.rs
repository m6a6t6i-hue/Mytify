use super::decoder::Stereo;
use super::eq;
use rtrb::{Consumer, Producer, RingBuffer};
use std::sync::{
    atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicUsize, Ordering},
    Arc,
};
pub const BLOCK: usize = 512;
/// Last mono samples sent to the output, read by the level display. Power of two.
pub const SCOPE: usize = 4096;
pub struct AudioBlock {
    pub samples: [Stereo; BLOCK],
    pub len: usize,
    pub track: usize,
    pub start: u64,
    pub epoch: u64,
    pub terminal: bool,
    /// A nonterminal format boundary; do not mark the queue completed.
    pub drain: bool,
    pub replay_track: f32,
    pub replay_album: f32,
}
impl AudioBlock {
    fn new() -> Box<Self> {
        Box::new(Self {
            samples: [[0.0; 2]; BLOCK],
            len: 0,
            track: 0,
            start: 0,
            epoch: 0,
            terminal: false,
            drain: false,
            replay_track: 1.0,
            replay_album: 1.0,
        })
    }
}
pub struct Signals {
    pub epoch: AtomicU64,
    pub paused: AtomicBool,
    pub ready: AtomicBool,
    pub completed: AtomicBool,
    pub active: AtomicUsize,
    pub position: AtomicU64,
    pub gain: AtomicU32,
    pub underrun_frames: AtomicU64,
    pub rendered_frames: AtomicU64,
    pub device_failed: AtomicBool,
    /// True only after an exclusive callback emitted frames with unity gain and no EQ.
    pub direct_pcm: AtomicBool,
    pub direct_pcm_exact: AtomicBool,
    pub replay_gain_mode: AtomicU32,
    /// Epoch-tagged render boundary and hardware acknowledgement; 0 means none.
    pub drain_requested: AtomicU64,
    pub drained: AtomicU64,
    /// Ring of rendered mono samples (f32 bits, before volume) and the count written so far.
    pub scope: Box<[AtomicU32]>,
    pub scope_head: AtomicU64,
    pub eq: eq::Shared,
    pub crossfeed: AtomicU32,
}
impl Signals {
    pub fn new(volume: f32) -> Self {
        Self {
            epoch: AtomicU64::new(1),
            paused: AtomicBool::new(true),
            ready: AtomicBool::new(false),
            completed: AtomicBool::new(false),
            active: AtomicUsize::new(usize::MAX),
            position: AtomicU64::new(0),
            gain: AtomicU32::new((volume / 100.0).to_bits()),
            underrun_frames: AtomicU64::new(0),
            rendered_frames: AtomicU64::new(0),
            device_failed: AtomicBool::new(false),
            direct_pcm: AtomicBool::new(false),
            direct_pcm_exact: AtomicBool::new(false),
            replay_gain_mode: AtomicU32::new(0),
            drain_requested: AtomicU64::new(0),
            drained: AtomicU64::new(0),
            scope: (0..SCOPE).map(|_| AtomicU32::new(0)).collect(),
            scope_head: AtomicU64::new(0),
            eq: eq::Shared::new(&eq::Equalizer::default()),
            crossfeed: AtomicU32::new(0),
        }
    }
}
pub struct Feeder {
    pub ready: Producer<Box<AudioBlock>>,
    pub free: Consumer<Box<AudioBlock>>,
    pub spare: Option<Box<AudioBlock>>,
    pub pushed: usize,
}
impl Feeder {
    /// Everything sent so far was taken by the output.
    pub fn drained(&self) -> bool {
        self.ready.slots() == self.ready.buffer().capacity()
    }
    pub fn take(&mut self) -> Option<Box<AudioBlock>> {
        let mut block=self.spare.take().or_else(|| self.free.pop().ok())?;
        block.len=0;
        block.terminal=false;
        block.drain=false;
        block.replay_track=1.0;
        block.replay_album=1.0;
        Some(block)
    }
    pub fn send(&mut self, block: Box<AudioBlock>) {
        if let Err(rtrb::PushError::Full(block)) = self.ready.push(block) {
            self.spare = Some(block);
        } else {
            self.pushed += 1;
        }
    }
}
/// Callback core: no allocation, no locks, no disk/network IO. Blocks return to a preallocated pool.
pub struct Renderer {
    ready: Consumer<Box<AudioBlock>>,
    free: Producer<Box<AudioBlock>>,
    current: Option<Box<AudioBlock>>,
    offset: usize,
    pub signals: Arc<Signals>,
    gain: f32,
    step: f32,
    eq: eq::Filter,
    crossfeed: super::crossfeed::Crossfeed,
    crossfeed_epoch: u64,
}
pub fn pipe(rate: u32, signals: Arc<Signals>) -> (Feeder, Renderer) {
    let count = ((rate as usize * 3) / BLOCK).clamp(32, 2048);
    let (ready_tx, ready_rx) = RingBuffer::new(count + 1);
    let (mut free_tx, free_rx) = RingBuffer::new(count + 1);
    for _ in 0..count {
        let _ = free_tx.push(AudioBlock::new());
    }
    (
        Feeder {
            ready: ready_tx,
            free: free_rx,
            spare: None,
            pushed: 0,
        },
        Renderer {
            ready: ready_rx,
            free: free_tx,
            current: None,
            offset: 0,
            gain: f32::from_bits(signals.gain.load(Ordering::Relaxed)),
            step: 1.0 / (rate as f32 * 0.005),
            eq: eq::Filter::new(rate),
            crossfeed: super::crossfeed::Crossfeed::new(rate),
            crossfeed_epoch: 0,
            signals,
        },
    )
}
impl Renderer {
    fn recycle(&mut self, block: Box<AudioBlock>) {
        // Pool accounting guarantees capacity: free + ready + current + worker = fixed count.
        if let Err(rtrb::PushError::Full(block)) = self.free.push(block) {
            std::mem::forget(block);
            self.signals.device_failed.store(true, Ordering::Release);
        }
    }
    fn purge(&mut self, epoch: u64) {
        if self.current.as_ref().is_some_and(|b| b.epoch != epoch) {
            let old = self.current.take().unwrap();
            self.recycle(old);
            self.offset = 0;
        }
        while self.ready.peek().is_ok_and(|b| b.epoch != epoch) {
            if let Ok(old) = self.ready.pop() {
                self.recycle(old);
            } else {
                break;
            }
        }
    }
    pub fn render(&mut self, output: &mut [f32], channels: usize) {
        self.render_inner(output, channels, false, |v| v as f32);
    }

    pub fn render_f64(&mut self, output: &mut [f64], channels: usize) {
        self.render_inner(output, channels, false, |v| v);
    }

    /// Returns true only for an exclusive block rendered without gain, EQ or clipping.
    /// Never changes the user's requested volume to make the direct path possible.
    pub fn render_exclusive(&mut self, output: &mut [f64]) -> bool {
        self.signals.direct_pcm_exact.store(false,Ordering::Release);
        self.render_inner(output, 2, true, |v| v)
    }

    fn render_inner<T:Copy>(&mut self, output: &mut [T], channels: usize, exclusive: bool, convert: impl Fn(f64)->T) -> bool {
        output.fill(convert(0.0));
        if channels == 0 {
            return false;
        }
        let epoch = self.signals.epoch.load(Ordering::Acquire);
        self.purge(epoch);
        if self.crossfeed_epoch != epoch { self.crossfeed.reset(); self.eq.reset(); self.crossfeed_epoch=epoch; }
        if self.signals.paused.load(Ordering::Acquire)
            || !self.signals.ready.load(Ordering::Acquire)
            || self.signals.drain_requested.load(Ordering::Acquire) == epoch
        {
            if exclusive { self.signals.direct_pcm.store(false, Ordering::Release); }
            return false;
        }
        let gain = f32::from_bits(self.signals.gain.load(Ordering::Relaxed));
        self.eq.update(&self.signals.eq);
        let crossfeed = if channels == 2 { self.signals.crossfeed.load(Ordering::Acquire) } else { 0 };
        self.crossfeed.set(crossfeed);
        let mode = super::replaygain::Mode::from_code(self.signals.replay_gain_mode.load(Ordering::Acquire));
        let direct = exclusive && channels == 2 && gain == 1.0 && self.gain == 1.0 && !self.eq.is_active() && !self.crossfeed.active() && mode == super::replaygain::Mode::Off;
        let mut last = None;
        let mut rendered = 0;
        let mut head = self.signals.scope_head.load(Ordering::Relaxed);
        for target in output.chunks_exact_mut(channels) {
            loop {
                if self
                    .current
                    .as_ref()
                    .is_some_and(|b| self.offset >= b.len && !b.terminal && !b.drain)
                {
                    let old = self.current.take().unwrap();
                    self.recycle(old);
                    self.offset = 0;
                }
                if self.current.is_none() {
                    self.current = self.ready.pop().ok();
                    self.offset = 0;
                }
                let Some(block) = self.current.as_ref() else {
                    self.signals.underrun_frames.fetch_add(1, Ordering::Relaxed);
                    break;
                };
                if block.epoch != epoch {
                    let old = self.current.take().unwrap();
                    self.recycle(old);
                    continue;
                }
                if block.drain {
                    let old = self.current.take().unwrap();
                    self.recycle(old);
                    self.offset = 0;
                    self.signals.drain_requested.store(epoch, Ordering::Release);
                    self.signals.ready.store(false, Ordering::Release);
                    break;
                }
                if block.terminal {
                    self.signals.completed.store(true, Ordering::Release);
                    self.signals.paused.store(true, Ordering::Release);
                    let old = self.current.take().unwrap();
                    self.recycle(old);
                    break;
                }
                let factor=match mode {super::replaygain::Mode::Off=>1.0,super::replaygain::Mode::Track=>block.replay_track,super::replaygain::Mode::Album=>block.replay_album};
                let mut raw=block.samples[self.offset];
                if factor!=1.0 {raw[0]*=factor as f64;raw[1]*=factor as f64;}
                let mut sample = if direct { raw } else { self.eq.process(raw) };
                if channels == 2 && !direct { sample=self.crossfeed.process(sample); }
                self.signals.scope[(head as usize) & (SCOPE - 1)]
                    .store((((sample[0] + sample[1]) * 0.5) as f32).to_bits(), Ordering::Relaxed);
                head += 1;
                self.gain += (gain - self.gain).clamp(-self.step, self.step);
                let gain = self.gain as f64;
                if direct {
                    target[0]=convert(sample[0]);target[1]=convert(sample[1]);
                } else if channels == 1 {
                    target[0] = convert(((sample[0] + sample[1]) * 0.5 * gain).clamp(-1.0, 1.0));
                } else {
                    target[0] = convert((sample[0] * gain).clamp(-1.0, 1.0));
                    target[1] = convert((sample[1] * gain).clamp(-1.0, 1.0));
                }
                self.offset += 1;
                last = Some((block.track, block.start + self.offset as u64));
                rendered += 1;
                break;
            }
            if self.signals.paused.load(Ordering::Relaxed) || self.signals.drain_requested.load(Ordering::Acquire) == epoch {
                break;
            }
        }
        self.signals.scope_head.store(head, Ordering::Release);
        if let Some((track, position)) = last {
            self.signals.active.store(track, Ordering::Release);
            self.signals.position.store(position, Ordering::Release);
        }
        self.signals
            .rendered_frames
            .fetch_add(rendered, Ordering::Relaxed);
        if exclusive { self.signals.direct_pcm.store(direct && rendered > 0, Ordering::Release); }
        direct && rendered > 0
    }
}
