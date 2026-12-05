//! Experimental WASAPI exclusive, timer-driven render stream. COM interfaces
//! are created and released on their owning thread. No system mixer fallback.
use super::{pcm, Renderer, Signals};
// Isolated engineering-only transport. Not reachable from normal playback.
#[allow(dead_code)]
pub(super) mod dop_transport;
use anyhow::{anyhow, bail, Result};
use std::{
    sync::{atomic::{AtomicBool, Ordering}, mpsc, Arc},
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};
use windows::{
    core::{GUID, PCWSTR},
    Win32::{
        Media::Audio::{
            IAudioClient, IAudioRenderClient, IMMDeviceEnumerator, MMDeviceEnumerator,
            AUDCLNT_SHAREMODE_EXCLUSIVE, WAVEFORMATEX, WAVEFORMATEXTENSIBLE,
            WAVEFORMATEXTENSIBLE_0,
        },
        System::Com::{CoCreateInstance, CoInitializeEx, CoUninitialize, CLSCTX_ALL, COINIT_MULTITHREADED},
    },
};

#[derive(Clone, Copy, Debug)]
pub(super) struct Format {
    pub rate: u32,
    pub bits: u16,
    pub container: u16,
}
impl Format {
    fn wave(self) -> WAVEFORMATEXTENSIBLE {
        let align = 2 * self.container / 8;
        WAVEFORMATEXTENSIBLE {
            Format: WAVEFORMATEX {
                wFormatTag: 0xfffe,
                nChannels: 2,
                nSamplesPerSec: self.rate,
                nAvgBytesPerSec: self.rate * u32::from(align),
                nBlockAlign: align,
                wBitsPerSample: self.container,
                cbSize: 22,
            },
            Samples: WAVEFORMATEXTENSIBLE_0 { wValidBitsPerSample: self.bits },
            dwChannelMask: 3,
            // KSDATAFORMAT_SUBTYPE_PCM
            SubFormat: GUID::from_u128(0x00000001_0000_0010_8000_00aa00389b71),
        }
    }
    pub(super) fn label(self) -> String {
        if self.bits == self.container { format!("PCM{}", self.bits) }
        else { format!("PCM{} / {}-bit container", self.bits, self.container) }
    }
}

struct Com;
impl Com {
    fn enter() -> Result<Self> {
        unsafe { CoInitializeEx(None, COINIT_MULTITHREADED).ok()?; }
        Ok(Self)
    }
}
impl Drop for Com {
    fn drop(&mut self) { unsafe { CoUninitialize(); } }
}

fn client(endpoint: &str) -> Result<IAudioClient> {
    let wide: Vec<u16> = endpoint.encode_utf16().chain(Some(0)).collect();
    unsafe {
        let enumerator: IMMDeviceEnumerator = CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)?;
        let device = enumerator.GetDevice(PCWSTR(wide.as_ptr()))?;
        Ok(device.Activate(CLSCTX_ALL, None)?)
    }
}

/// Prefer the actual decoded source rate, then the device default and common
/// alternatives. Each format is checked explicitly against the endpoint.
pub(super) fn probe(endpoint: String, preferred: u32, default_rate: u32) -> Result<Format> {
    thread::spawn(move || {
        let _com = Com::enter()?;
        let audio = client(&endpoint)?;
        let mut seen = Vec::new();
        for rate in [preferred, default_rate, 48000, 44100, 96000, 88200, 192000, 176400, 384000, 352800] {
            if !(8000..=384000).contains(&rate) || seen.contains(&rate) { continue; }
            seen.push(rate);
            for (bits, container) in [(32, 32), (24, 32), (24, 24), (16, 16)] {
                let f = Format { rate, bits, container };
                let wave = f.wave();
                let hr = unsafe {
                    audio.IsFormatSupported(AUDCLNT_SHAREMODE_EXCLUSIVE, std::ptr::addr_of!(wave.Format), None)
                };
                if hr.0 == 0 { return Ok(f); }
            }
        }
        bail!("Urządzenie nie obsługuje sprawdzonych formatów stereo WASAPI Exclusive.")
    }).join().map_err(|_| anyhow!("WASAPI: format probe failed"))?
}

pub(super) struct Handle {
    stop: Arc<AtomicBool>,
    worker: Option<JoinHandle<()>>,
}
impl Drop for Handle {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        if let Some(worker) = self.worker.take() { let _ = worker.join(); }
    }
}
pub(super) fn open(endpoint: String, format: Format, renderer: Renderer, signals: Arc<Signals>) -> Result<Handle> {
    let stop = Arc::new(AtomicBool::new(false));
    let flag = stop.clone();
    let (tx, rx) = mpsc::sync_channel::<Result<()>>(1);
    let worker = thread::Builder::new().name("mytify-wasapi-exclusive".into()).spawn(move || {
        let mut started = false;
        let result = run(&endpoint, format, renderer, &flag, || {
            started = true;
            let _ = tx.send(Ok(()));
        });
        if let Err(e) = result {
            if started {
                signals.device_failed.store(true, Ordering::Release);
                signals.paused.store(true, Ordering::Release);
            } else { let _ = tx.send(Err(e)); }
        }
    })?;
    match rx.recv() {
        Ok(Ok(())) => Ok(Handle { stop, worker: Some(worker) }),
        result => {
            stop.store(true, Ordering::Release);
            let _ = worker.join();
            match result {
                Ok(Err(e)) => Err(e),
                _ => Err(anyhow!("WASAPI Exclusive: initialization interrupted")),
            }
        }
    }
}

fn run(endpoint: &str, format: Format, mut renderer: Renderer, stop: &AtomicBool, ready: impl FnOnce()) -> Result<()> {
    let _com = Com::enter()?;
    let audio = client(endpoint)?;
    let wave = format.wave();
    unsafe {
        // Non-event mode, 100 ms buffer, default hardware period.
        audio.Initialize(AUDCLNT_SHAREMODE_EXCLUSIVE, 0, 1_000_000, 0, std::ptr::addr_of!(wave.Format), None)?;
        let frames = audio.GetBufferSize()?;
        if frames == 0 || frames > format.rate { bail!("WASAPI Exclusive: invalid buffer size"); }
        let render: IAudioRenderClient = audio.GetService()?;
        let bytes = usize::from(format.container / 8);
        let mut scratch = vec![0f64; frames as usize * 2];
        // Prime with silence before starting the hardware clock.
        let ptr = render.GetBuffer(frames)?;
        std::ptr::write_bytes(ptr, 0, frames as usize * 2 * bytes);
        render.ReleaseBuffer(frames, 0)?;
        audio.Start()?;
        ready();
        let result = (|| -> Result<()> {
            let mut dither = pcm::Tpdf::new(1);
            let mut drain_start: Option<(u64, Instant)> = None;
            while !stop.load(Ordering::Acquire) {
                let padding = audio.GetCurrentPadding()?;
                let epoch = renderer.signals.epoch.load(Ordering::Acquire);
                if renderer.signals.drain_requested.load(Ordering::Acquire) == epoch {
                    // Do not refill with silence forever. Only acknowledge after the
                    // last submitted buffer has actually left the endpoint queue.
                    let since = match drain_start {
                        Some((e, at)) if e == epoch => at,
                        _ => { let at = Instant::now(); drain_start = Some((epoch, at)); at }
                    };
                    if padding == 0 {
                        renderer.signals.drained.store(epoch, Ordering::Release);
                    } else if since.elapsed() > Duration::from_secs(3) {
                        bail!("WASAPI Exclusive: hardware buffer drain timed out");
                    }
                    thread::sleep(Duration::from_millis(5));
                    continue;
                }
                drain_start = None;
                let count = frames.saturating_sub(padding);
                if count > 0 {
                    let samples = &mut scratch[..count as usize * 2];
                    let direct = renderer.render_exclusive(samples);
                    let ptr = render.GetBuffer(count)?;
                    let out = std::slice::from_raw_parts_mut(ptr, samples.len() * bytes);
                    for (dst, sample) in out.chunks_exact_mut(bytes).zip(samples.iter()) {
                        let value = pcm::quantize(*sample, u32::from(format.bits),
                            if format.bits == 16 && !(direct && pcm::exactly_representable(*sample, 16)) { Some(&mut dither) } else { None });
                        let packed = (value << (format.container - format.bits)).to_le_bytes();
                        dst.copy_from_slice(&packed[..bytes]);
                    }
                    render.ReleaseBuffer(count, 0)?;
                }
                thread::sleep(Duration::from_millis(5));
            }
            Ok(())
        })();
        let _ = audio.Stop();
        result
    }
}
