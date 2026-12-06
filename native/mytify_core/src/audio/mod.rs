pub mod decoder;
pub mod dop;
pub mod eq;
mod output;
pub mod render;
pub mod replaygain;
pub mod crossfeed;
pub mod loudness;
mod true_peak;
pub(crate) mod live;
mod sequence;
pub mod spectrum;
use crate::catalog::{getrandom_bytes, Catalog};
use anyhow::{anyhow, bail, Result};
use decoder::SourceInfo;
use output::{OutputHandle, OutputInfo};
use render::{Feeder, Signals, BLOCK};
use sequence::{Cancel, Decode, Supply, TaggedFrame};
use serde::{Deserialize, Serialize};
use std::{
    path::PathBuf,
    sync::{atomic::Ordering, mpsc, Arc, Mutex},
    time::{Duration, Instant},
};

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Settings {
    device_id: String,
    volume: f32,
    #[serde(default)]
    equalizer: eq::Equalizer,
    #[serde(default)] replay_gain: replaygain::Mode,
    #[serde(default)] crossfeed: u32,
}
impl Default for Settings {
    fn default() -> Self {
        Self {
            device_id: "auto".into(),
            volume: 80.0,
            equalizer: eq::Equalizer::default(),
            replay_gain: replaygain::Mode::Off,
            crossfeed: 0,
        }
    }
}
#[derive(Default)]
struct Data {
    ids: Vec<String>,
    order: Vec<usize>,
    infos: Vec<SourceInfo>,
    output: Option<OutputInfo>,
    selected_device: String,
    repeat: bool,
    shuffled: bool,
    error: Option<String>,
    error_serial: u64,
    revision: u64,
    equalizer: eq::Equalizer,
    radio: Option<RadioNow>,
    /// Stations next/previous walk through while on air (favourites first, chosen by the app).
    radio_list: Vec<RadioEntry>,
    loudness_busy: bool,
    loudness_result: Option<loudness::Measurement>,
    loudness_id: Option<String>,
    loudness_error: Option<String>,
    loudness_members: Vec<String>,
    loudness_progress: Option<(usize,usize)>,
    loudness_cancel: Option<Arc<std::sync::atomic::AtomicBool>>,
}
#[derive(Clone, Debug, Deserialize, Serialize, PartialEq)]
pub struct RadioEntry {
    pub id: String,
    pub url: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub logo: String,
}
impl RadioEntry {
    fn valid(&self) -> bool {
        let http = |u: &str| u.starts_with("http://") || u.starts_with("https://");
        self.id.starts_with("radio:")
            && self.id.len() <= 100
            && self.name.chars().count() <= 300
            && http(&self.url)
            && self.url.len() <= 2048
            && (self.logo.is_empty() || (http(&self.logo) && self.logo.len() <= 2048))
    }
}
#[derive(Clone)]
struct RadioNow {
    id: String,
    name: String,
    url: String,
    logo: String,
    meta: Arc<Mutex<crate::radio::LiveMeta>>,
}
/// The station playing now. `title` is what the station reports (ICY), never guessed.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RadioState {
    pub id: String,
    pub name: String,
    pub url: String,
    pub logo: String,
    pub title: Option<String>,
    pub station: Option<String>,
    pub codec: String,
    pub bitrate: u32,
    pub reconnecting: bool,
    /// What next/previous walk through (kept when the sound moves to a receiver).
    pub stations: Vec<RadioEntry>,
}
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct State {
    pub available: bool,
    pub playing: bool,
    pub completed: bool,
    pub buffering: bool,
    pub queue_ids: Vec<String>,
    pub index: usize,
    pub current_id: Option<String>,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub volume: f32,
    pub repeat: bool,
    pub shuffled: bool,
    pub source: Option<SourceInfo>,
    pub output: Option<OutputInfo>,
    pub selected_device: String,
    pub error: Option<String>,
    pub error_serial: u64,
    pub underrun_frames: u64,
    pub rendered_frames: u64,
    pub direct_pcm: bool,
    pub direct_pcm_exact: bool,
    pub replay_gain: replaygain::Mode,
    pub crossfeed: u32,
    pub loudness_busy: bool,
    pub loudness_result: Option<loudness::Measurement>,
    pub loudness_error: Option<String>,
    pub loudness_progress: Option<(usize,usize)>,
    pub loudness_album: bool,
    pub revision: u64,
    pub equalizer: eq::Equalizer,
    pub radio: Option<RadioState>,
}
#[derive(Clone, Debug, Deserialize)]
#[serde(tag = "action", rename_all = "camelCase", deny_unknown_fields)]
pub enum Action {
    Restore {
        ids: Vec<String>,
        index: usize,
        #[serde(rename = "positionMs")]
        position_ms: u64,
        playing: bool,
    },
    Load {
        ids: Vec<String>,
        index: usize,
    },
    Play,
    Pause,
    Stop,
    Next,
    Previous,
    Seek {
        #[serde(rename = "positionMs")]
        position_ms: u64,
    },
    Volume {
        value: f32,
    },
    Repeat {
        value: bool,
    },
    Shuffle {
        value: bool,
    },
    Device {
        id: String,
    },
    Jump {
        id: String,
    },
    Equalizer {
        enabled: bool,
        gains: Vec<f32>,
    },
    ReplayGain { mode: replaygain::Mode },
    Crossfeed { mode: u32 },
    AnalyzeLoudness,
    AnalyzeAlbumLoudness { ids:Vec<String> },
    CancelLoudness,
    ParametricEqualizer { enabled: bool, bands: Vec<eq::Band>, #[serde(rename = "preampDb")] preamp_db: f32 },
    /// A live station: `id` is "radio:" plus the directory id or a hash of the address.
    Radio {
        id: String,
        url: String,
        name: String,
        #[serde(default)]
        logo: String,
        // Shown by the app; the engine reads the stream itself.
        #[serde(default)]
        codec: String,
        #[serde(default)]
        bitrate: u32,
        #[serde(default)]
        hls: bool,
        #[serde(default)]
        stations: Vec<RadioEntry>,
    },
}
fn persist_settings(root: &std::path::Path, io: &Mutex<()>, settings: &Settings) -> Result<()> {
    let _guard = io
        .lock()
        .map_err(|_| anyhow!("Ustawienia dźwięku są zablokowane."))?;
    let target = root.join("audio-settings.json");
    let temporary = target.with_extension("partial");
    std::fs::write(&temporary, serde_json::to_vec_pretty(settings)?)?;
    if target.exists() {
        std::fs::remove_file(&target)?;
    }
    std::fs::rename(temporary, target)?;
    Ok(())
}
struct Request {
    action: Action,
    reply: mpsc::Sender<Result<(), String>>,
}
pub struct Player {
    tx: mpsc::Sender<Request>,
    signals: Arc<Signals>,
    data: Arc<Mutex<Data>>,
    test: bool,
    root: PathBuf,
    settings_io: Arc<Mutex<()>>,
    scope_seen: Mutex<(u64, std::time::Instant)>,
}
impl Player {
    pub fn new(catalog: Arc<Catalog>, test: bool, capture: Option<PathBuf>) -> Self {
        let test = cfg!(debug_assertions) && test;
        let settings = std::fs::read(catalog.root.join("audio-settings.json"))
            .ok()
            .and_then(|b| serde_json::from_slice::<Settings>(&b).ok())
            .filter(|s| {
                s.volume.is_finite() && (0.0..=100.0).contains(&s.volume) && !s.device_id.is_empty()
            })
            .unwrap_or_default();
        let signals = Arc::new(Signals::new(settings.volume));
        let equalizer = settings.equalizer.clone().clean();
        signals.eq.set(&equalizer);
        signals.replay_gain_mode.store(settings.replay_gain as u32,Ordering::Release);
        signals.crossfeed.store(settings.crossfeed.min(3), Ordering::Release);
        let data = Arc::new(Mutex::new(Data {
            selected_device: settings.device_id.clone(),
            equalizer,
            ..Default::default()
        }));
        let settings_io = Arc::new(Mutex::new(()));
        let worker_io = settings_io.clone();
        let root = catalog.root.clone();
        let (tx, rx) = mpsc::channel();
        let state = data.clone();
        let sig = signals.clone();
        std::thread::spawn(move || {
            Worker::new(catalog, settings, sig, state, test, capture, worker_io).run(rx)
        });
        Self {
            tx,
            signals,
            data,
            test,
            root,
            settings_io,
            scope_seen: Mutex::new((0, std::time::Instant::now())),
        }
    }
    /// Band levels of the sound leaving this computer now, for the seek bar display.
    /// `None` when nothing real is available: paused, buffering, a network receiver
    /// (DLNA decodes itself, AirPlay plays with seconds of delay) or a stalled device.
    pub fn levels(&self) -> Option<Vec<f32>> {
        spectrum::bands(&self.signals,self.scope_rate()?)
    }
    /// Real mono PCM envelope, after local DSP and before output volume.
    pub fn waveform(&self)->Option<serde_json::Value>{
        let rate=self.scope_rate()?;
        let points=spectrum::waveform(&self.signals)?;
        Some(serde_json::json!({"sampleRate":rate,"frames":spectrum::WINDOW,"points":points}))
    }
    fn scope_rate(&self)->Option<u32>{
        if self.signals.paused.load(Ordering::Acquire) || !self.signals.ready.load(Ordering::Acquire) {
            return None;
        }
        let (rate, device) = {
            let data = self.data.lock().unwrap();
            (data.output.as_ref().map(|o| o.sample_rate)?, data.selected_device.clone())
        };
        if device.starts_with("airplay:") || device.starts_with("dlna:") {
            return None;
        }
        let head = self.signals.scope_head.load(Ordering::Acquire);
        {
            let mut seen = self.scope_seen.lock().unwrap();
            if head != seen.0 {
                *seen = (head, std::time::Instant::now());
            } else if seen.1.elapsed() > Duration::from_millis(300) {
                return None;
            }
        }
        Some(rate)
    }
    pub fn flush_settings(&self) -> Result<()> {
        self.signals.paused.store(true, Ordering::Release);
        let (device_id, equalizer) = {
            let data = self.data.lock().unwrap();
            (data.selected_device.clone(), data.equalizer.clone())
        };
        let settings = Settings {
            device_id,
            volume: f32::from_bits(self.signals.gain.load(Ordering::Relaxed)) * 100.0,
            equalizer,
            replay_gain: replaygain::Mode::from_code(self.signals.replay_gain_mode.load(Ordering::Acquire)),
            crossfeed: self.signals.crossfeed.load(Ordering::Acquire),
        };
        persist_settings(&self.root, &self.settings_io, &settings)
    }
    pub fn state(&self) -> State {
        self.state_since(None).0
    }

    /// The revision is read under the same lock as the queue, so no queue change
    /// can race a compact snapshot.
    pub fn state_since(&self, known: Option<u64>) -> (State, bool) {
        let data = self.data.lock().unwrap();
        let same = known == Some(data.revision);
        let active = self.signals.active.load(Ordering::Acquire);
        let current_id = data.ids.get(active).cloned();
        let index = data.order.iter().position(|i| *i == active).unwrap_or(0);
        let source = data.infos.get(active).cloned();
        let rate = data.output.as_ref().map(|o| o.sample_rate).unwrap_or(48000) as u64;
        (State {
            available: cfg!(windows) || self.test,
            playing: current_id.is_some() && !self.signals.paused.load(Ordering::Acquire),
            completed: self.signals.completed.load(Ordering::Acquire),
            buffering: current_id.is_some()
                && !self.signals.ready.load(Ordering::Acquire)
                && !self.signals.paused.load(Ordering::Acquire),
            queue_ids: if same { Vec::new() } else {
                data.order.iter().filter_map(|&i| data.ids.get(i).cloned()).collect()
            },
            index,
            current_id,
            position_ms: self.signals.position.load(Ordering::Acquire) * 1000 / rate,
            duration_ms: source.as_ref().map(|s| s.duration_ms).unwrap_or(0),
            volume: (f32::from_bits(self.signals.gain.load(Ordering::Relaxed)) * 100.0)
                .clamp(0.0, 100.0),
            repeat: data.repeat,
            shuffled: data.shuffled,
            source,
            output: data.output.clone(),
            selected_device: data.selected_device.clone(),
            error: data.error.clone(),
            error_serial: data.error_serial,
            underrun_frames: self.signals.underrun_frames.load(Ordering::Relaxed),
            rendered_frames: self.signals.rendered_frames.load(Ordering::Relaxed),
            direct_pcm: data.selected_device.starts_with("exclusive:") && self.signals.direct_pcm.load(Ordering::Acquire) && !self.signals.paused.load(Ordering::Acquire) && self.signals.ready.load(Ordering::Acquire),
            direct_pcm_exact: data.selected_device.starts_with("exclusive:") && self.signals.direct_pcm.load(Ordering::Acquire) && self.signals.direct_pcm_exact.load(Ordering::Acquire) && !self.signals.paused.load(Ordering::Acquire) && self.signals.ready.load(Ordering::Acquire),
            replay_gain: replaygain::Mode::from_code(self.signals.replay_gain_mode.load(Ordering::Acquire)),
            crossfeed: self.signals.crossfeed.load(Ordering::Acquire),
            loudness_busy: data.loudness_busy,
            loudness_result: if data.ids.get(active).is_some_and(|id|data.loudness_members.contains(id)) {data.loudness_result} else {None},
            loudness_error: if data.ids.get(active).is_some_and(|id|data.loudness_members.contains(id)) {data.loudness_error.clone()} else {None},
            loudness_progress:data.loudness_progress,
            loudness_album:data.loudness_members.len()>1,
            revision: data.revision,
            equalizer: data.equalizer.clone(),
            radio: data.radio.as_ref().map(|r| {
                let m = r.meta.lock().unwrap();
                RadioState {
                    id: r.id.clone(),
                    name: r.name.clone(),
                    url: r.url.clone(),
                    logo: r.logo.clone(),
                    title: m.title.clone(),
                    station: m.station.clone(),
                    codec: m.codec.clone(),
                    bitrate: m.bitrate,
                    reconnecting: m.reconnecting,
                    stations: data.radio_list.clone(),
                }
            }),
        }, same)
    }
    pub fn devices(&self) -> Result<Vec<output::Device>> {
        output::devices(self.test)
    }
    pub fn command(&self, action: Action) -> Result<()> {
        match &action {
            Action::Load { ids, index } | Action::Restore { ids, index, .. } => {
                if ids.is_empty() || ids.len() > 10000 || *index >= ids.len() {
                    bail!("Nieprawidłowa kolejka.");
                }
                let mut unique = std::collections::HashSet::new();
                if ids.iter().any(|id| {
                    id.len() != 64
                        || !id.bytes().all(|b| b.is_ascii_hexdigit())
                        || !unique.insert(id)
                }) {
                    bail!("Kolejka zawiera nieprawidłowe lub powtórzone utwory.");
                }
            }
            Action::Volume { value } if !value.is_finite() || !(0.0..=100.0).contains(value) => {
                bail!("Głośność musi być od 0 do 100%.")
            }
            Action::Seek { position_ms } if *position_ms > 7 * 24 * 3600 * 1000 => {
                bail!("Nieprawidłowa pozycja.")
            }
            Action::Device { id } if id.is_empty() || id.len() > 4096 => {
                bail!("Nieprawidłowe urządzenie.")
            }
            Action::Radio { id, url, name, logo, stations, .. } => {
                let entry = RadioEntry { id: id.clone(), url: url.clone(), name: name.clone(), logo: logo.clone() };
                if !id.starts_with("radio:") || id.len() > 100 || name.chars().count() > 300 {
                    bail!("Nieprawidłowa stacja.")
                }
                if !entry.valid() {
                    bail!("Nieprawidłowy adres stacji.")
                }
                if stations.len() > 200 {
                    bail!("Za dużo stacji.")
                }
            }
            _ => {}
        }
        let (reply, rx) = mpsc::channel();
        self.tx
            .send(Request { action, reply })
            .map_err(|_| anyhow!("Odtwarzacz jest zatrzymany."))?;
        rx.recv_timeout(Duration::from_secs(15))
            .map_err(|_| anyhow!("Odtwarzacz nie odpowiedział. Spróbuj ponownie."))?
            .map_err(anyhow::Error::msg)
    }
}
struct Worker {
    catalog: Arc<Catalog>,
    settings: Settings,
    signals: Arc<Signals>,
    data: Arc<Mutex<Data>>,
    test: bool,
    capture: Option<PathBuf>,
    output: Option<OutputHandle>,
    feeder: Option<Feeder>,
    rate: u32,
    source: Option<Decode>,
    pending_frame: Option<TaggedFrame>,
    rate_switch_pending: bool,
    ended: bool,
    cursor: usize,
    seek_ms: u64,
    terminal_sent: bool,
    dirty: bool,
    last_save: Instant,
    settings_io: Arc<Mutex<()>>,
    live: Option<live::Live>,
    live_position: u64,
    /// The first track is on a NAS that did not answer: retry until the deadline.
    waiting: Option<Waiting>,
}
struct Waiting {
    deadline: Instant,
    next: Instant,
    probing: Arc<std::sync::atomic::AtomicBool>,
}
impl Worker {
    fn new(
        catalog: Arc<Catalog>,
        settings: Settings,
        signals: Arc<Signals>,
        data: Arc<Mutex<Data>>,
        test: bool,
        capture: Option<PathBuf>,
        settings_io: Arc<Mutex<()>>,
    ) -> Self {
        Self {
            catalog,
            settings,
            signals,
            data,
            test,
            capture,
            output: None,
            feeder: None,
            rate: 48000,
            source: None,
            pending_frame: None,
            rate_switch_pending: false,
            ended: true,
            cursor: 0,
            seek_ms: 0,
            terminal_sent: true,
            dirty: false,
            last_save: Instant::now(),
            settings_io,
            live: None,
            live_position: 0,
            waiting: None,
        }
    }
    fn error(&self, error: impl ToString) {
        let mut data = self.data.lock().unwrap();
        data.error = Some(error.to_string());
        data.error_serial += 1;
    }
    fn current_position(&self) -> u64 {
        self.signals.position.load(Ordering::Acquire) * 1000 / self.rate as u64
    }
    fn reset(&mut self, index: usize, ms: u64) {
        self.signals.ready.store(false, Ordering::Release);
        self.signals.direct_pcm.store(false, Ordering::Release);
        self.signals.completed.store(false, Ordering::Release);
        self.signals.epoch.fetch_add(1, Ordering::AcqRel);
        self.signals.active.store(index, Ordering::Release);
        self.signals
            .position
            .store(ms * self.rate as u64 / 1000, Ordering::Release);
        self.source = None;
        self.rate_switch_pending = false;
        self.waiting = None;
        self.seek_ms = ms;
        self.terminal_sent = false;
        self.pending_frame = None;
        self.ended = false;
        if let Some(feeder) = &mut self.feeder {
            feeder.pushed = 0;
        }
    }
    fn ensure_output(&mut self) -> Result<()> {
        if self.output.is_none() {
            self.open_output(&self.settings.device_id.clone())?;
        }
        Ok(())
    }
    fn open_output(&mut self, id: &str) -> Result<()> {
        self.open_output_rate(id, None)
    }
    fn open_output_rate(&mut self, id: &str, preferred_rate: Option<u32>) -> Result<()> {
        let old_position = self.current_position();
        let was_paused = self.signals.paused.swap(true, Ordering::AcqRel);
        let result = (|| {
            let spec = output::select(id, self.test, preferred_rate)?;
            let info = spec.info.clone();
            // Exclusive cannot acquire a device while our shared stream is still open,
            // nor can shared open while our exclusive handle holds the endpoint.
            if id.starts_with("exclusive:") || self.settings.device_id.starts_with("exclusive:") {
                self.output = None;
                self.feeder = None;
                self.data.lock().unwrap().output = None;
                let current = self.signals.active.load(Ordering::Acquire);
                let position = self.current_position();
                if current != usize::MAX { self.reset(current, position); }
            }
            self.signals.direct_pcm.store(false, Ordering::Release);
            self.signals.ready.store(false, Ordering::Release);
            let (feeder, renderer) = render::pipe(info.sample_rate, self.signals.clone());
            let handle = output::open(spec, renderer, self.signals.clone(), self.capture.clone())?;
            self.output = Some(handle);
            self.feeder = Some(feeder);
            self.rate = info.sample_rate;
            self.signals.position.store(old_position * self.rate as u64 / 1000, Ordering::Release);
            self.data.lock().unwrap().output = Some(info);
            Ok(())
        })();
        // On failure keep playback paused; exclusive transitions may have released the old device.
        // Never silently route to a different device.
        if result.is_ok() {
            self.signals.ready.store(false, Ordering::Release);
            self.signals.device_failed.store(false, Ordering::Release);
            self.signals.paused.store(was_paused, Ordering::Release);
        }
        result
    }
    fn restart_current(&mut self, ms: u64) {
        let current = self.signals.active.load(Ordering::Acquire);
        let cursor = self
            .data
            .lock()
            .unwrap()
            .order
            .iter()
            .position(|i| *i == current);
        if let Some(cursor) = cursor {
            self.cursor = cursor;
            self.reset(current, ms);
        }
    }
    fn radio(&self) -> Option<RadioNow> {
        self.data.lock().unwrap().radio.clone()
    }
    /// Connects again from now: a live stream has nothing to resume or seek.
    /// Clears the output for the station without touching the file player.
    fn idle_radio(&mut self) {
        self.live = None;
        self.reset(0, 0);
        self.terminal_sent = true;
        self.ended = true;
    }
    fn start_live(&mut self) {
        self.idle_radio();
        self.live_position = 0;
        if let Some(r) = self.radio() {
            *r.meta.lock().unwrap() = crate::radio::LiveMeta::default();
            self.live = Some(live::Live::start(r.url, self.rate, r.meta));
        }
    }
    fn end_radio(&mut self) {
        self.live = None;
        self.data.lock().unwrap().radio = None;
    }
    fn apply(&mut self, action: Action) -> Result<()> {
        if self.radio().is_some() && matches!(action, Action::Next | Action::Previous) {
            // On air, next and previous change the station; the list goes round.
            let (list, at) = {
                let data = self.data.lock().unwrap();
                let id = data.radio.as_ref().map(|r| r.id.clone()).unwrap_or_default();
                let at = data.radio_list.iter().position(|e| e.id == id).unwrap_or(0);
                (data.radio_list.clone(), at)
            };
            if list.len() < 2 {
                return Ok(());
            }
            let step = if matches!(action, Action::Next) { 1 } else { list.len() - 1 };
            let e = list[(at + step) % list.len()].clone();
            return self.tune(e);
        }
        if self.radio().is_some()
            && matches!(action, Action::Seek { .. } | Action::Jump { .. } | Action::Shuffle { .. })
        {
            return Ok(());
        }
        match action {
            Action::Radio { id, url, name, logo, stations, .. } => {
                let current = RadioEntry { id, url, name, logo };
                let mut list: Vec<RadioEntry> = Vec::new();
                for e in stations.into_iter().filter(RadioEntry::valid) {
                    if !list.iter().any(|x| x.id == e.id) {
                        list.push(e);
                    }
                }
                match list.iter().position(|x| x.id == current.id) {
                    Some(i) => list[i] = current.clone(),
                    None => list.insert(0, current.clone()),
                }
                self.data.lock().unwrap().radio_list = list;
                self.tune(current)?;
            }
            Action::Restore {
                ids,
                index,
                position_ms,
                playing,
            } => {
                self.apply(Action::Load { ids, index })?;
                self.apply(Action::Seek { position_ms })?;
                if !playing {
                    self.apply(Action::Pause)?;
                }
            }
            _ => self.apply_files(action)?,
        }
        Ok(())
    }
    fn tune(&mut self, e: RadioEntry) -> Result<()> {
        let RadioEntry { id, url, name, logo } = e;
        {
            {
                self.ensure_output()?;
                self.source = None;
                {
                    let mut data = self.data.lock().unwrap();
                    data.ids = vec![id.clone()];
                    data.order = vec![0];
                    data.infos = vec![SourceInfo::default()];
                    data.shuffled = false;
                    data.error = None;
                    data.revision += 1;
                    data.radio = Some(RadioNow {
                        id,
                        name,
                        url,
                        logo,
                        meta: Default::default(),
                    });
                }
                self.cursor = 0;
                self.source = None;
                self.terminal_sent = true;
                self.start_live();
                self.signals.paused.store(false, Ordering::Release);
            }
        }
        Ok(())
    }
    fn apply_files(&mut self, action: Action) -> Result<()> {
        match action {
            Action::Radio { .. } | Action::Restore { .. } => {}
            Action::Load { ids, index } => {
                self.end_radio();
                let by_id = self.catalog.queue_durations(&ids)?;
                if ids.iter().any(|id| !by_id.contains_key(id)) {
                    bail!("W kolejce jest utwór spoza biblioteki. Odśwież listę.");
                }
                self.ensure_output()?;
                // The reader of the old queue stops before the queue changes.
                self.source = None;
                {
                    let mut data = self.data.lock().unwrap();
                    data.infos = ids
                        .iter()
                        .map(|id| SourceInfo {
                            duration_ms: by_id[id].max(0) as u64,
                            ..Default::default()
                        })
                        .collect();
                    data.order = (0..ids.len()).collect();
                    data.ids = ids;
                    data.shuffled = false;
                    data.error = None;
                    data.revision += 1;
                }
                self.cursor = index;
                self.reset(index, 0);
                self.signals.paused.store(false, Ordering::Release);
            }
            Action::Play if self.radio().is_some() => {
                self.ensure_output()?;
                if self.live.is_none() {
                    self.start_live();
                }
                self.signals.paused.store(false, Ordering::Release);
            }
            Action::Play => {
                let previous_position = self.current_position();
                self.ensure_output()?;
                if self.data.lock().unwrap().ids.is_empty() {
                    bail!("Najpierw wybierz utwór.");
                }
                if self.signals.completed.load(Ordering::Acquire) {
                    self.restart_current(0);
                } else if self.source.is_none()
                    && self.terminal_sent
                    && !self.signals.ready.load(Ordering::Acquire)
                {
                    self.restart_current(previous_position);
                }
                self.signals.paused.store(false, Ordering::Release);
            }
            Action::Pause => {
                self.signals.paused.store(true, Ordering::Release);
                if self.radio().is_some() {
                    // Radio is live: resuming later starts from what airs then.
                    self.idle_radio();
                }
            }
            Action::Stop => {
                self.end_radio();
                self.signals.paused.store(true, Ordering::Release);
                self.signals.ready.store(false, Ordering::Release);
                self.signals.epoch.fetch_add(1, Ordering::AcqRel);
                self.signals.completed.store(false, Ordering::Release);
                self.signals.active.store(usize::MAX, Ordering::Release);
                self.signals.position.store(0, Ordering::Release);
                self.source = None;
                self.pending_frame = None;
                self.rate_switch_pending = false;
                self.ended = true;
                self.terminal_sent = true;
                let mut data = self.data.lock().unwrap();
                data.ids.clear();
                data.order.clear();
                data.infos.clear();
                data.shuffled = false;
                data.revision += 1;
            }
            Action::Seek { position_ms } => {
                let active = self.signals.active.load(Ordering::Acquire);
                let duration = self
                    .data
                    .lock()
                    .unwrap()
                    .infos
                    .get(active)
                    .map(|s| s.duration_ms)
                    .unwrap_or(0);
                let position = if duration > 0 {
                    position_ms.min(duration.saturating_sub(1))
                } else {
                    position_ms
                };
                self.restart_current(position);
            }
            Action::Next | Action::Previous => {
                let data = self.data.lock().unwrap();
                let active = self.signals.active.load(Ordering::Acquire);
                let current = data
                    .order
                    .iter()
                    .position(|i| *i == active)
                    .ok_or_else(|| anyhow!("Kolejka jest pusta."))?;
                let previous = matches!(action, Action::Previous);
                let next = if previous {
                    if self.current_position() > 3000 {
                        current
                    } else if current > 0 {
                        current - 1
                    } else if data.repeat {
                        data.order.len() - 1
                    } else {
                        0
                    }
                } else if current + 1 < data.order.len() {
                    current + 1
                } else if data.repeat {
                    0
                } else {
                    drop(data);
                    self.signals.paused.store(true, Ordering::Release);
                    self.signals.completed.store(true, Ordering::Release);
                    self.signals.epoch.fetch_add(1, Ordering::AcqRel);
                    self.source = None;
                    self.rate_switch_pending = false;
                    self.terminal_sent = true;
                    return Ok(());
                };
                let index = data.order[next];
                drop(data);
                self.cursor = next;
                self.reset(index, 0);
                self.signals.paused.store(false, Ordering::Release);
            }
            Action::Jump { id } => {
                let data = self.data.lock().unwrap();
                let base = data
                    .ids
                    .iter()
                    .position(|i| i == &id)
                    .ok_or_else(|| anyhow!("Utworu nie ma w kolejce."))?;
                let cursor = data.order.iter().position(|i| *i == base).unwrap();
                drop(data);
                self.cursor = cursor;
                self.reset(base, 0);
                self.signals.paused.store(false, Ordering::Release);
            }
            Action::AnalyzeLoudness => { self.analyze_loudness(); }
            Action::AnalyzeAlbumLoudness { ids } => { self.analyze_album_loudness(ids)?; }
            Action::CancelLoudness => { if let Some(c)=&self.data.lock().unwrap().loudness_cancel {c.store(true,Ordering::Relaxed);} }
            Action::Crossfeed { mode } => {
                self.settings.crossfeed=mode.min(3);
                self.signals.crossfeed.store(self.settings.crossfeed, Ordering::Release);
                self.signals.direct_pcm.store(false, Ordering::Release);
                self.dirty=true;
            }
            Action::ReplayGain { mode } => {
                self.settings.replay_gain=mode;
                self.signals.replay_gain_mode.store(mode as u32,Ordering::Release);
                self.signals.direct_pcm.store(false,Ordering::Release);
                self.dirty=true;
            }
            Action::Equalizer { enabled, gains } => {
                let eq = eq::Equalizer { enabled, gains, parametric: None }.clean();
                self.signals.eq.set(&eq);
                self.data.lock().unwrap().equalizer = eq.clone();
                self.settings.equalizer = eq;
                self.dirty = true;
            }
            Action::ParametricEqualizer { enabled, bands, preamp_db } => {
                let eq = eq::Equalizer { enabled, gains: self.settings.equalizer.gains.clone(), parametric: Some(eq::Parametric { bands, preamp_db }) }.clean();
                self.signals.eq.set(&eq);
                self.data.lock().unwrap().equalizer = eq.clone();
                self.settings.equalizer = eq;
                self.dirty = true;
            }
            Action::Volume { value } => {
                self.settings.volume = value;
                self.signals
                    .gain
                    .store((value / 100.0).to_bits(), Ordering::Release);
                self.dirty = true;
            }
            Action::Repeat { value } => {
                self.data.lock().unwrap().repeat = value;
                if self.radio().is_none() && !self.signals.completed.load(Ordering::Acquire) {
                    self.restart_current(self.current_position());
                }
            }
            Action::Shuffle { value } => {
                let position = self.current_position();
                let active = self.signals.active.load(Ordering::Acquire);
                let mut data = self.data.lock().unwrap();
                data.shuffled = value;
                data.order = (0..data.ids.len()).collect();
                if value {
                    let bytes = getrandom_bytes()?;
                    let mut rng = u64::from_le_bytes(bytes[..8].try_into().unwrap()).max(1);
                    let mut remaining: Vec<_> = data
                        .order
                        .iter()
                        .copied()
                        .filter(|i| *i != active)
                        .collect();
                    for i in (1..remaining.len()).rev() {
                        rng ^= rng << 13;
                        rng ^= rng >> 7;
                        rng ^= rng << 17;
                        remaining.swap(i, rng as usize % (i + 1));
                    }
                    if active < data.ids.len() {
                        remaining.insert(0, active);
                    }
                    data.order = remaining;
                }
                data.revision += 1;
                drop(data);
                self.restart_current(position);
            }
            Action::Device { id } => {
                let position = self.current_position();
                let paused = self.signals.paused.load(Ordering::Acquire);
                self.open_output(&id)?;
                self.settings.device_id = id.clone();
                {
                    let mut data = self.data.lock().unwrap();
                    data.selected_device = id;
                    data.error = None;
                    data.revision += 1;
                }
                if self.radio().is_some() {
                    self.idle_radio();
                    if !paused {
                        self.start_live();
                    }
                } else {
                    self.restart_current(position);
                }
                self.signals.paused.store(paused, Ordering::Release);
                self.dirty = true;
            }
        }
        Ok(())
    }
    fn analyze_loudness(&self) {
        let active=self.signals.active.load(Ordering::Acquire);
        let id={
            let mut d=self.data.lock().unwrap();
            if d.loudness_busy || d.radio.is_some(){return;}
            let Some(id)=d.ids.get(active).cloned() else{return;};
            d.loudness_busy=true;d.loudness_members=vec![id.clone()];d.loudness_progress=None;d.loudness_id=Some(id.clone());d.loudness_error=None;d.loudness_result=None;id
        };
        let catalog=self.catalog.clone();let data=self.data.clone();
        std::thread::spawn(move || {
            let result=(||->Result<loudness::Measurement>{
                if let Some(m)=loudness::cached(&catalog.root,&id).filter(|m|m.true_peak.is_some()){return Ok(m);}
                anyhow::ensure!(!catalog.network_only(&id),"Analysis requires a local file");
                let path=catalog.audio_path(&id)?;
                let m=loudness::measure(&path)?;
                loudness::store(&catalog.root,&id,m)?;
                Ok(m)
            })();
            let mut d=data.lock().unwrap();d.loudness_busy=false;
            match result {
                Ok(m)=>{
                    d.loudness_result=Some(m);
                    if let Some(i)=d.ids.iter().position(|x|x==&id){
                        if let Some(info)=d.infos.get_mut(i){loudness::supplement(&mut info.replay_gain,m);}
                    }
                }
                Err(e)=>d.loudness_error=Some(e.to_string()),
            }
        });
    }
    fn analyze_album_loudness(&self,ids:Vec<String>)->Result<()> {
        let unique:std::collections::HashSet<_>=ids.iter().collect();
        anyhow::ensure!((2..=500).contains(&ids.len()) && unique.len()==ids.len() && ids.iter().all(|id|id.len()==64 && id.bytes().all(|b|b.is_ascii_hexdigit())),"Invalid album");
        let cancel=Arc::new(std::sync::atomic::AtomicBool::new(false));
        {
            let mut d=self.data.lock().unwrap();
            anyhow::ensure!(!d.loudness_busy,"Analysis already running");
            let active=self.signals.active.load(Ordering::Acquire);
            anyhow::ensure!(d.radio.is_none() && d.ids.get(active).is_some_and(|id|ids.contains(id)),"Album does not contain current track");
            d.loudness_busy=true;d.loudness_members=ids.clone();d.loudness_progress=Some((0,ids.len()));
            d.loudness_result=None;d.loudness_error=None;d.loudness_cancel=Some(cancel.clone());
        }
        let catalog=self.catalog.clone();let data=self.data.clone();
        std::thread::spawn(move || {
            let result=(||->Result<_>{
                let mut paths=Vec::with_capacity(ids.len());
                for id in &ids{
                    anyhow::ensure!(!cancel.load(Ordering::Relaxed),"Analysis cancelled");
                    anyhow::ensure!(!catalog.network_only(id),"Album analysis requires all tracks locally");
                    paths.push((id.clone(),catalog.audio_path(id)?));
                }
                let (album,tracks)=loudness::measure_album(&paths,&cancel,|done|{
                    data.lock().unwrap().loudness_progress=Some((done,ids.len()));
                })?;
                anyhow::ensure!(!cancel.load(Ordering::Relaxed),"Analysis cancelled");
                for (id,m) in &tracks{loudness::store(&catalog.root,id,*m)?;}
                loudness::store_album(&catalog.root,&ids,album)?;
                Ok((album,tracks))
            })();
            let mut d=data.lock().unwrap();d.loudness_busy=false;d.loudness_progress=None;d.loudness_cancel=None;
            match result{
                Ok((album,tracks))=>{
                    d.loudness_result=Some(album);
                    for id in &ids{
                        if let Some(i)=d.ids.iter().position(|x|x==id){
                            if let Some(info)=d.infos.get_mut(i){
                                loudness::supplement_album(&mut info.replay_gain,album);
                                if let Some((_,m))=tracks.iter().find(|(t,_)|t==id){loudness::supplement(&mut info.replay_gain,*m);}
                            }
                        }
                    }
                }
                Err(e)=>d.loudness_error=Some(e.to_string()),
            }
        });
        Ok(())
    }
    fn produce_live(&mut self) -> Result<bool> {
        let Some(live) = &self.live else {
            return Ok(false);
        };
        if let Some(e) = live.failed() {
            self.live = None;
            self.signals.paused.store(true, Ordering::Release);
            self.error(e);
            return Ok(false);
        }
        let Some(feeder) = self.feeder.as_mut() else {
            return Ok(false);
        };
        let available = live.buffered();
        // Half a second in hand before the first sound, so the start does not stutter.
        if available == 0 || (feeder.pushed == 0 && available < self.rate as usize / 2) {
            return Ok(false);
        }
        let Some(mut block) = feeder.take() else {
            return Ok(false);
        };
        block.len = live.take(&mut block.samples);
        block.terminal = false;
        block.drain = false;
        block.epoch = self.signals.epoch.load(Ordering::Acquire);
        block.track = 0;
        block.replay_track=1.0;
        block.replay_album=1.0;
        block.start = self.live_position;
        self.live_position += block.len as u64;
        feeder.send(block);
        if feeder.pushed * BLOCK >= self.rate as usize / 2 {
            self.signals.ready.store(true, Ordering::Release);
        }
        Ok(true)
    }
    fn finish_rate_switch(&mut self) -> Result<bool> {
        let epoch = self.signals.epoch.load(Ordering::Acquire);
        if self.signals.paused.load(Ordering::Acquire)
            || self.signals.drained.load(Ordering::Acquire) != epoch {
            return Ok(false);
        }
        let cancel = Cancel::default();
        let (cursor, index, mut next) = self.source.as_mut()
            .ok_or_else(|| anyhow!("Nie można przejść do następnego utworu."))?
            .take_rate_transition(cancel.clone())?.ok_or_else(|| anyhow!("Nie można przejść do następnego utworu."))?;
        let id = self.settings.device_id.clone();
        let preferred = next.initial_rate();
        // Commit the next track identity before reopening. On failure, a retry
        // must restart this track, not seek to the end of the previous one.
        self.cursor = cursor;
        self.reset(index, 0);
        self.open_output_rate(&id, Some(preferred))?;
        next = next.with_initial_output_rate(self.rate)?;
        self.source = Some(Decode::resume(next, cancel));
        Ok(true)
    }

    fn produce(&mut self) -> Result<bool> {
        if self.live.is_some() {
            return self.produce_live();
        }
        if self.rate_switch_pending { return self.finish_rate_switch(); }
        if self.terminal_sent || self.feeder.is_none() {
            return Ok(false);
        }
        if self.source.is_none() && !self.ended {
            if let Some(w) = &self.waiting {
                if Instant::now() < w.next || w.probing.load(Ordering::Acquire) {
                    return Ok(false);
                }
            }
            let exclusive = self.settings.device_id.starts_with("exclusive:");
            self.source = Some(Decode::open(self.catalog.clone(), self.data.clone(), self.cursor, self.seek_ms, self.rate, exclusive));
        }
        if self.pending_frame.is_none() && !self.ended {
            match self.source.as_mut().unwrap().next()? {
                Supply::Wait => {
                    // The sound ran out before the server answered: show it as buffering.
                    let feeder = self.feeder.as_mut().unwrap();
                    if feeder.pushed > 0 && feeder.drained() {
                        feeder.pushed = 0;
                        self.signals.ready.store(false, Ordering::Release);
                    }
                    return Ok(false);
                }
                Supply::Frame(frame) => self.pending_frame = Some(frame),
                Supply::Opened(native_rate) => {
                    // A fresh sequence has not emitted samples, so the endpoint can be
                    // reopened without discarding buffered music. Same-rate playback
                    // and the existing shared/network paths are unchanged.
                    self.waiting = None;
                    if self.settings.device_id.starts_with("exclusive:") && native_rate != self.rate {
                        let id = self.settings.device_id.clone();
                        // Reopening resets the player, which must not abandon this reader.
                        let source = self.source.take();
                        self.open_output_rate(&id, Some(native_rate))?;
                        self.source = source;
                    }
                    let rate = self.rate;
                    self.source.as_mut().unwrap().begin(rate);
                    return Ok(true);
                }
                Supply::Nothing => {
                    self.ended = true;
                    self.waiting = None;
                }
                Supply::Unreachable(reason) => {
                    // A NAS often needs a moment (waking up, Wi-Fi after sleep): reach it again
                    // and retry for up to 15 s; the app shows a spinner, since nothing is ready.
                    self.source = None;
                    let now = Instant::now();
                    let deadline = self.waiting.as_ref().map(|w| w.deadline).unwrap_or(now + Duration::from_secs(15));
                    if now >= deadline {
                        self.waiting = None;
                        anyhow::bail!("Serwer z muzyką nie odpowiada ({reason}). Sprawdź, czy NAS jest włączony i w tej samej sieci.");
                    }
                    let probing = Arc::new(std::sync::atomic::AtomicBool::new(true));
                    let flag = probing.clone();
                    let catalog = self.catalog.clone();
                    std::thread::spawn(move || {
                        let _ = catalog.probe_network_sources();
                        flag.store(false, Ordering::Release);
                    });
                    self.waiting = Some(Waiting { deadline, next: now + Duration::from_millis(1500), probing });
                    return Ok(false);
                }
                Supply::End(error) => self.track_ended(error),
            }
        }
        let Some(mut block) = self.feeder.as_mut().unwrap().take() else {
            return Ok(false);
        };
        block.epoch = self.signals.epoch.load(Ordering::Acquire);
        while block.len < BLOCK {
            let frame = match self.pending_frame.take() {
                Some(frame) => frame,
                None if self.ended => break,
                None => match self.source.as_mut().unwrap().next()? {
                    Supply::Frame(frame) => frame,
                    Supply::End(error) => {
                        self.track_ended(error);
                        break;
                    }
                    // Nothing more yet: what is decoded goes out now.
                    _ => break,
                },
            };
            if block.len == 0 {
                block.track = frame.index;
                block.start = frame.position;
                let tags=self.data.lock().unwrap().infos[frame.index].replay_gain;
                block.replay_track=tags.factor(replaygain::Mode::Track);
                block.replay_album=tags.factor(replaygain::Mode::Album);
            } else if frame.index != block.track || frame.position != block.start + block.len as u64
            {
                self.pending_frame = Some(frame);
                break;
            }
            block.samples[block.len] = frame.sample;
            block.len += 1;
        }
        if block.len == 0 && self.ended {
            if self.settings.device_id.starts_with("exclusive:") && self.source.as_ref().and_then(Decode::pending_rate).is_some() {
                block.drain = true;
                self.rate_switch_pending = true;
            } else {
                block.terminal = true;
                self.terminal_sent = true;
            }
        }
        self.feeder.as_mut().unwrap().send(block);
        if self.feeder.as_ref().unwrap().pushed >= 4 || self.terminal_sent || self.rate_switch_pending {
            self.signals.ready.store(true, Ordering::Release);
        }
        Ok(true)
    }
    fn track_ended(&mut self, error: Option<String>) {
        if let Some(e) = error {
            self.error(format!("Błąd odtwarzania: {e}"));
        }
        self.ended = true;
    }
    fn save_settings(&mut self) {
        if !self.dirty {
            return;
        }
        let result = persist_settings(&self.catalog.root, &self.settings_io, &self.settings);
        if let Err(e) = result {
            self.error(format!("Nie zapisano ustawień audio: {e}"));
        }
        self.dirty = false;
        self.last_save = Instant::now();
    }
    fn run(mut self, rx: mpsc::Receiver<Request>) {
        loop {
            loop {
                match rx.try_recv() {
                    Ok(request) => {
                        // A refused analysis has nothing to do with the music that is playing.
                        let analysis = matches!(request.action, Action::AnalyzeLoudness | Action::AnalyzeAlbumLoudness { .. } | Action::CancelLoudness);
                        let result = self.apply(request.action);
                        if let (Err(e), false) = (&result, analysis) {
                            self.error(e);
                            self.signals.paused.store(true, Ordering::Release);
                        }
                        let _ = request.reply.send(result.map_err(|e| format!("{e:#}")));
                    }
                    Err(mpsc::TryRecvError::Disconnected) => {
                        self.save_settings();
                        return;
                    }
                    Err(mpsc::TryRecvError::Empty) => break,
                }
            }
            if self.signals.device_failed.swap(false, Ordering::AcqRel) {
                self.signals.paused.store(true, Ordering::Release);
                self.error(
                    "Utracono wyjście audio. Wybierz urządzenie ponownie w ustawieniach dźwięku.",
                );
                self.output = None;
                self.feeder = None;
                self.live = None;
                self.source = None;
                self.pending_frame = None;
                self.rate_switch_pending = false;
                self.ended = true;
                self.terminal_sent = true;
                self.data.lock().unwrap().output = None;
            }
            if self.dirty && self.last_save.elapsed() > Duration::from_millis(400) {
                self.save_settings();
            }
            match self.produce() {
                Ok(true) => {}
                Ok(false) => std::thread::sleep(Duration::from_millis(2)),
                Err(e) => {
                    self.error(e);
                    self.signals.paused.store(true, Ordering::Release);
                    self.signals.ready.store(false, Ordering::Release);
                    self.source = None;
                    self.rate_switch_pending = false;
                    self.terminal_sent = true;
                }
            }
        }
    }
}

pub fn device(id: &str, name: &str) -> output::Device {
    output::Device {
        id: id.into(),
        name: name.into(),
    }
}
