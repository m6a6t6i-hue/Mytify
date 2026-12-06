use super::{
    decoder::{Converter, NativeSource, SourceInfo, Stereo, StereoInput},
    Data,
};
use crate::catalog::Catalog;
use anyhow::Result;
use std::{
    collections::VecDeque,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc, Mutex,
    },
};
fn set_info(data: &Mutex<Data>, cancel: &Cancel, index: usize, change: impl FnOnce(&mut SourceInfo)) {
    let mut d = data.lock().unwrap();
    if !cancel.load(Ordering::Acquire) {
        if let Some(info) = d.infos.get_mut(index) {
            change(info);
        }
    }
}
#[derive(Clone)]
struct Plan {
    ids: Vec<String>,
    order: Vec<usize>,
    repeat: bool,
}
struct Opened {
    source: NativeSource,
    first: Stereo,
    cursor: usize,
    seek_ms: u64,
}
struct Segment {
    index: usize,
    start_native: u64,
    start_output: u64,
    seek_ms: u64,
}
struct QueueInput {
    catalog: Arc<Catalog>,
    data: Arc<Mutex<Data>>,
    plan: Arc<Plan>,
    source: NativeSource,
    first: Option<Stereo>,
    cursor: usize,
    rate: u32,
    output_rate: u32,
    native_frames: u64,
    segments: VecDeque<Segment>,
    pending: Option<Opened>,
    finished: bool,
    cancel: Cancel,
}
/// Set when the player moved on. Checked while holding the player data, so a late reader
/// never writes into a newer queue.
pub type Cancel = Arc<AtomicBool>;
/// Tracks in a row that a silent server may fail before the queue stops.
const MAX_SILENT: usize = 3;
impl QueueInput {
    fn report(data: &Mutex<Data>, cancel: &Cancel, message: impl ToString) {
        let mut d = data.lock().unwrap();
        if cancel.load(Ordering::Acquire) {
            return;
        }
        d.error = Some(message.to_string());
        d.error_serial += 1;
    }
    /// `wait`: when the first track lives on a NAS that does not answer, give up with the
    /// reason instead of skipping to the next track, so the caller can reach the NAS and retry.
    fn open(
        catalog: &Arc<Catalog>,
        data: &Arc<Mutex<Data>>,
        plan: &Plan,
        mut cursor: usize,
        mut seek_ms: u64,
        wait: bool,
        cancel: &Cancel,
    ) -> std::result::Result<Option<Opened>, String> {
        let mut silent = 0;
        for attempt in 0..plan.order.len() {
            if cancel.load(Ordering::Acquire) {
                return Ok(None);
            }
            let Some(&index) = plan.order.get(cursor) else {
                return Ok(None);
            };
            let id = &plan.ids[index];
            let result = catalog
                .open_audio(id)
                .and_then(|input| NativeSource::open_reader(input.reader, &input.name, seek_ms))
                .and_then(|mut source| {
                    if let Some(m)=super::loudness::cached(&catalog.root,id){super::loudness::supplement(&mut source.info.replay_gain,m);}
                    if let Some(m)=super::loudness::cached_album(&catalog.root,id){super::loudness::supplement_album(&mut source.info.replay_gain,m);}
                    source.next().map(|first| (source, first))
                });
            match result {
                Ok((source, Some(first))) => {
                    return Ok(Some(Opened {
                        source,
                        first,
                        cursor,
                        seek_ms,
                    }))
                }
                Ok(_) => Self::report(data, cancel, "Pominięto pusty utwór audio."),
                Err(e) if wait && attempt == 0 && catalog.network_only(id) => return Err(format!("{e:#}")),
                Err(e) => {
                    Self::report(data, cancel, format!("Nie można odtworzyć utworu: {e:#}"));
                    // A server that is down fails every track the same way, each after a long wait.
                    if catalog.network_only(id) {
                        silent += 1;
                        if silent >= MAX_SILENT {
                            return Ok(None);
                        }
                    }
                }
            }
            if cursor + 1 < plan.order.len() {
                cursor += 1;
            } else if plan.repeat {
                cursor = 0;
            } else {
                return Ok(None);
            }
            seek_ms = 0;
        }
        Ok(None)
    }
    fn new(
        catalog: Arc<Catalog>,
        data: Arc<Mutex<Data>>,
        plan: Arc<Plan>,
        opened: Opened,
        output_rate: u32,
        cancel: Cancel,
    ) -> Self {
        let rate = opened.source.info.sample_rate;
        let index = plan.order[opened.cursor];
        let mut info = opened.source.info.clone();
        info.resampled = rate != output_rate;
        set_info(&data, &cancel, index, |i| *i = info);
        Self {
            catalog,
            data,
            plan,
            source: opened.source,
            first: Some(opened.first),
            cursor: opened.cursor,
            rate,
            output_rate,
            native_frames: 0,
            segments: VecDeque::from([Segment {
                index,
                start_native: 0,
                start_output: 0,
                seek_ms: opened.seek_ms,
            }]),
            pending: None,
            finished: false,
            cancel,
        }
    }
    fn finish_track(&mut self) {
        let segment = self.segments.back().unwrap();
        let duration =
            segment.seek_ms + (self.native_frames - segment.start_native) * 1000 / self.rate as u64;
        set_info(&self.data, &self.cancel, segment.index, |i| i.duration_ms = duration);
    }
    fn tag(&mut self, output_frame: u64) -> (usize, u64) {
        while self.segments.len() > 1 && self.segments[1].start_output <= output_frame {
            self.segments.pop_front();
        }
        let s = self.segments.front().unwrap();
        (
            s.index,
            output_frame.saturating_sub(s.start_output)
                + s.seek_ms * self.output_rate as u64 / 1000,
        )
    }
}
impl StereoInput for QueueInput {
    fn next_input(&mut self) -> Result<Option<Stereo>> {
        if self.finished {
            return Ok(None);
        }
        loop {
            let frame = if let Some(first) = self.first.take() {
                Some(first)
            } else {
                match self.source.next() {
                    Ok(v) => v,
                    Err(e) => {
                        Self::report(&self.data, &self.cancel, format!("Błąd dekodowania: {e:#}"));
                        None
                    }
                }
            };
            if let Some(frame) = frame {
                self.native_frames += 1;
                return Ok(Some(frame));
            }
            self.finish_track();
            let cursor = if self.cursor + 1 < self.plan.order.len() {
                self.cursor + 1
            } else if self.plan.repeat {
                0
            } else {
                self.finished = true;
                return Ok(None);
            };
            let Some(opened) = Self::open(&self.catalog, &self.data, &self.plan, cursor, 0, false, &self.cancel).unwrap_or(None) else {
                self.finished = true;
                return Ok(None);
            };
            if opened.source.info.sample_rate != self.rate {
                self.pending = Some(opened);
                self.finished = true;
                return Ok(None);
            }
            let index = self.plan.order[opened.cursor];
            let mut info: SourceInfo = opened.source.info.clone();
            info.resampled = self.rate != self.output_rate;
            set_info(&self.data, &self.cancel, index, |i| *i = info);
            self.segments.push_back(Segment {
                index,
                start_native: self.native_frames,
                start_output: (self.native_frames as f64 * self.output_rate as f64
                    / self.rate as f64)
                    .round() as u64,
                seek_ms: 0,
            });
            self.source = opened.source;
            self.first = Some(opened.first);
            self.cursor = opened.cursor;
        }
    }
}
pub struct TaggedFrame {
    pub sample: Stereo,
    pub index: usize,
    pub position: u64,
}
/// Adjacent files at the same source rate share one sinc state and fractional phase.
/// This avoids zero-padding/filter resets at album boundaries, including 44.1 -> 48 kHz.
/// What opening the queue gave: sound, nothing left, or a NAS that does not answer (yet).
pub enum Opening {
    Ready(SequenceSource),
    Ended,
    Unreachable(String),
}
pub struct SequenceSource {
    converter: Converter<QueueInput>,
    position: u64,
    output_rate: u32,
}
impl SequenceSource {
    pub fn open(
        catalog: Arc<Catalog>,
        data: Arc<Mutex<Data>>,
        cursor: usize,
        seek_ms: u64,
        output_rate: u32,
        wait: bool,
        cancel: Cancel,
    ) -> Result<Opening> {
        let plan = {
            let d = data.lock().unwrap();
            if cancel.load(Ordering::Acquire) {
                return Ok(Opening::Ended);
            }
            Arc::new(Plan {
                ids: d.ids.clone(),
                order: d.order.clone(),
                repeat: d.repeat,
            })
        };
        let opened = match QueueInput::open(&catalog, &data, &plan, cursor, seek_ms, wait, &cancel) {
            Ok(Some(opened)) => opened,
            Ok(None) => return Ok(Opening::Ended),
            Err(reason) => return Ok(Opening::Unreachable(reason)),
        };
        let input = QueueInput::new(catalog, data, plan, opened, output_rate, cancel);
        let rate = input.rate;
        Ok(Opening::Ready(Self {
            converter: Converter::new(input, rate, output_rate)?,
            position: 0,
            output_rate,
        }))
    }
    /// The decoded first track, not a filename/tag guess.
    pub fn initial_rate(&self) -> u32 { self.converter.input.rate }

    /// Rebuild the converter before emitting any frame, keeping the opened
    /// reader and its first sample. Never renegotiate a prefetched sequence.
    pub fn with_initial_output_rate(self, output_rate: u32) -> Result<Self> {
        anyhow::ensure!(self.position == 0 && self.converter.input.native_frames == 0,
            "Cannot change rate after decoding has advanced");
        if output_rate == self.output_rate { return Ok(self); }
        let mut input = self.converter.input;
        let rate = input.rate;
        let index = input.plan.order[input.cursor];
        set_info(&input.data, &input.cancel, index, |i| i.resampled = rate != output_rate);
        input.output_rate = output_rate;
        Ok(Self { converter: Converter::new(input, rate, output_rate)?, position: 0, output_rate })
    }

    #[cfg(test)]
    pub fn next(&mut self) -> Result<Option<TaggedFrame>> {
        self.next_inner(false)
    }

    /// Stop at a change of source sample rate, retaining the already opened reader.
    #[cfg(test)]
    pub fn next_until_rate_change(&mut self) -> Result<Option<TaggedFrame>> {
        self.next_inner(true)
    }

    pub fn pending_rate(&self) -> Option<u32> {
        self.converter.input.pending.as_ref().map(|p| p.source.info.sample_rate)
    }

    /// Called only after the previous renderer and device buffers have drained.
    pub fn take_rate_transition(&mut self, cancel: Cancel) -> Result<Option<(usize, usize, SequenceSource)>> {
        let input = &mut self.converter.input;
        let Some(opened) = input.pending.take() else { return Ok(None); };
        let cursor = opened.cursor;
        let index = input.plan.order[cursor];
        let rate = opened.source.info.sample_rate;
        let input = QueueInput::new(input.catalog.clone(), input.data.clone(), input.plan.clone(), opened, rate, cancel);
        Ok(Some((cursor, index, Self { converter: Converter::new(input, rate, rate)?, position: 0, output_rate: rate })))
    }

    fn next_inner(&mut self, stop_at_rate_change: bool) -> Result<Option<TaggedFrame>> {
        loop {
            if let Some(sample) = self.converter.next()? {
                let (index, position) = self.converter.input.tag(self.position);
                self.position += 1;
                return Ok(Some(TaggedFrame {
                    sample,
                    index,
                    position,
                }));
            }
            if stop_at_rate_change { return Ok(None); }
            let input = &mut self.converter.input;
            let Some(opened) = input.pending.take() else {
                return Ok(None);
            };
            let input = QueueInput::new(
                input.catalog.clone(),
                input.data.clone(),
                input.plan.clone(),
                opened,
                self.output_rate,
                input.cancel.clone(),
            );
            let rate = input.rate;
            self.converter = Converter::new(input, rate, self.output_rate)?;
            self.position = 0;
        }
    }
}
enum Message {
    /// The first track is open; its own sample rate. The thread waits for the output rate.
    Opened(u32),
    Nothing,
    Unreachable(String),
    Failed(String),
    Frames(Vec<TaggedFrame>),
    /// Decoded to the end (or to a change of sample rate), or failed on the way.
    End(Box<SequenceSource>, Option<String>),
}
/// What the player finds when it looks for sound.
pub enum Supply {
    Frame(TaggedFrame),
    /// Still reading: a slow disk or server. The player stays responsive meanwhile.
    Wait,
    Opened(u32),
    Nothing,
    Unreachable(String),
    End(Option<String>),
}
/// Opens and decodes the queue on its own thread, so a server that does not answer never
/// blocks pause, stop or another track. Dropping it abandons the reader.
pub struct Decode {
    cancel: Cancel,
    messages: mpsc::Receiver<Message>,
    start: Option<mpsc::Sender<u32>>,
    frames: std::vec::IntoIter<TaggedFrame>,
    finished: Option<Option<String>>,
    drained: Option<Box<SequenceSource>>,
}
impl Drop for Decode {
    fn drop(&mut self) {
        self.cancel.store(true, Ordering::Release);
    }
}
const BATCH: usize = super::render::BLOCK;
fn decode(mut source: SequenceSource, stop_at_rate_change: bool, tx: &mpsc::SyncSender<Message>) {
    loop {
        let mut batch = Vec::with_capacity(BATCH);
        let mut end = None;
        while batch.len() < BATCH {
            match source.next_inner(stop_at_rate_change) {
                Ok(Some(frame)) => batch.push(frame),
                Ok(None) => {
                    end = Some(None);
                    break;
                }
                Err(e) => {
                    end = Some(Some(format!("{e:#}")));
                    break;
                }
            }
        }
        if !batch.is_empty() && tx.send(Message::Frames(batch)).is_err() {
            return;
        }
        if let Some(error) = end {
            let _ = tx.send(Message::End(Box::new(source), error));
            return;
        }
    }
}
impl Decode {
    fn with(cancel: Cancel, messages: mpsc::Receiver<Message>, start: Option<mpsc::Sender<u32>>) -> Self {
        Self { cancel, messages, start, frames: Vec::new().into_iter(), finished: None, drained: None }
    }
    pub fn open(catalog: Arc<Catalog>, data: Arc<Mutex<Data>>, cursor: usize, seek_ms: u64, rate: u32, stop_at_rate_change: bool) -> Self {
        let cancel = Cancel::default();
        let (tx, messages) = mpsc::sync_channel(8);
        let (start, rate_rx) = mpsc::channel();
        let flag = cancel.clone();
        std::thread::spawn(move || {
            let message = match SequenceSource::open(catalog, data, cursor, seek_ms, rate, true, flag) {
                Ok(Opening::Ready(source)) => {
                    if tx.send(Message::Opened(source.initial_rate())).is_err() {
                        return;
                    }
                    let Ok(output) = rate_rx.recv() else { return };
                    match source.with_initial_output_rate(output) {
                        Ok(source) => return decode(source, stop_at_rate_change, &tx),
                        Err(e) => Message::Failed(format!("{e:#}")),
                    }
                }
                Ok(Opening::Ended) => Message::Nothing,
                Ok(Opening::Unreachable(reason)) => Message::Unreachable(reason),
                Err(e) => Message::Failed(format!("{e:#}")),
            };
            let _ = tx.send(message);
        });
        Self::with(cancel, messages, Some(start))
    }
    /// Continues with a track that was already opened while the previous one played.
    pub fn resume(source: SequenceSource, cancel: Cancel) -> Self {
        let (tx, messages) = mpsc::sync_channel(8);
        std::thread::spawn(move || decode(source, true, &tx));
        Self::with(cancel, messages, None)
    }
    /// Answers `Supply::Opened` with the rate the output really runs at.
    pub fn begin(&mut self, rate: u32) {
        if let Some(start) = self.start.take() {
            let _ = start.send(rate);
        }
    }
    pub fn next(&mut self) -> Result<Supply> {
        if let Some(frame) = self.frames.next() {
            return Ok(Supply::Frame(frame));
        }
        if let Some(error) = &self.finished {
            return Ok(Supply::End(error.clone()));
        }
        Ok(match self.messages.try_recv() {
            Ok(Message::Frames(batch)) => {
                self.frames = batch.into_iter();
                match self.frames.next() {
                    Some(frame) => Supply::Frame(frame),
                    None => Supply::Wait,
                }
            }
            Ok(Message::Opened(rate)) => Supply::Opened(rate),
            Ok(Message::Nothing) => Supply::Nothing,
            Ok(Message::Unreachable(reason)) => Supply::Unreachable(reason),
            Ok(Message::Failed(e)) => anyhow::bail!(e),
            Ok(Message::End(source, error)) => {
                self.drained = Some(source);
                self.finished = Some(error.clone());
                Supply::End(error)
            }
            Err(mpsc::TryRecvError::Empty) => Supply::Wait,
            Err(mpsc::TryRecvError::Disconnected) => anyhow::bail!("Odczyt utworu został przerwany."),
        })
    }
    pub fn pending_rate(&self) -> Option<u32> {
        self.drained.as_ref().and_then(|s| s.pending_rate())
    }
    /// The already opened next track after a change of sample rate.
    pub fn take_rate_transition(&mut self, cancel: Cancel) -> Result<Option<(usize, usize, SequenceSource)>> {
        match &mut self.drained {
            Some(source) => source.take_rate_transition(cancel),
            None => Ok(None),
        }
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use crate::{audio::decoder::AudioSource, catalog::ScanRequest};
    use std::{path::Path, sync::atomic::AtomicBool};
    fn compare_at_rate(parts: &[&str], whole: Option<&str>, initial_output: u32, output_rate: u32) {
        let src = tempfile::tempdir().unwrap();
        let dest = tempfile::tempdir().unwrap();
        let fixtures = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../test/fixtures/audio");
        for (name, file) in parts.iter().enumerate() {
            std::fs::copy(
                fixtures.join(file),
                src.path().join(format!(
                    "{name}.{}",
                    Path::new(file).extension().unwrap().to_string_lossy()
                )),
            )
            .unwrap();
        }
        let catalog = Arc::new(Catalog::open(dest.path()).unwrap());
        catalog
            .scan(
                ScanRequest {
                    paths: vec![src.path().to_string_lossy().into()],
                    folder: true,
                    ..Default::default()
                },
                &AtomicBool::new(false),
                |_| {},
            )
            .unwrap();
        let mut tracks = catalog.tracks().unwrap();
        tracks.sort_by(|a, b| a.file_name.cmp(&b.file_name));
        let data = Arc::new(Mutex::new(Data {
            ids: tracks.iter().map(|t| t.id.clone()).collect(),
            order: (0..parts.len()).collect(),
            infos: vec![SourceInfo::default(); parts.len()],
            ..Default::default()
        }));
        let Opening::Ready(mut source) = SequenceSource::open(catalog, data.clone(), 0, 0, initial_output, true, Cancel::default()).unwrap() else {
            panic!("the queue did not open")
        };
        let native_rate = source.initial_rate();
        source = source.with_initial_output_rate(output_rate).unwrap();
        assert_eq!(data.lock().unwrap().infos[0].resampled, native_rate != output_rate);
        let mut samples = vec![];
        let mut boundaries = vec![];
        while let Some(frame) = source.next().unwrap() {
            if frame.position == 0 {
                boundaries.push((frame.index, samples.len()));
            }
            samples.push(frame.sample);
        }
        let mut reference = vec![];
        for name in whole.map(|w| vec![w]).unwrap_or_else(|| parts.to_vec()) {
            let mut s = AudioSource::open(&fixtures.join(name), output_rate, 0).unwrap();
            while let Some(f) = s.next_frame().unwrap() {
                reference.push(f);
            }
        }
        assert_eq!(samples.len(), reference.len());
        assert_eq!(samples, reference, "Boundary changed waveform");
        assert_eq!(boundaries.len(), parts.len());
        assert_eq!(boundaries[0], (0, 0));
        assert_eq!(boundaries[1], (1, output_rate as usize / 2));
    }
    fn compare(parts: &[&str], whole: Option<&str>) { compare_at_rate(parts, whole, 48000, 48000); }
    #[test]
    fn initial_rate_switch_preserves_all_samples_and_gapless_same_rate_boundary() {
        compare_at_rate(&["part-44100-a.wav", "part-44100-b.flac"], Some("whole-44100.wav"), 48000, 44100);
    }
    #[test]
    fn shared_sinc_state_keeps_44100_album_boundary_identical_to_unsplit_file() {
        compare(
            &["part-44100-a.wav", "part-44100-b.flac"],
            Some("whole-44100.wav"),
        );
    }
    #[test]
    fn exclusive_mixed_rate_transition_keeps_each_native_sample() {
        let src = tempfile::tempdir().unwrap();
        let dest = tempfile::tempdir().unwrap();
        let fixtures = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../test/fixtures/audio");
        let files = ["part-a.wav", "dc-44100.wav"];
        for (i, file) in files.iter().enumerate() {
            std::fs::copy(fixtures.join(file), src.path().join(format!("{i}.wav"))).unwrap();
        }
        let catalog = Arc::new(Catalog::open(dest.path()).unwrap());
        catalog.scan(ScanRequest { paths: vec![src.path().to_string_lossy().into()], folder: true, ..Default::default() }, &AtomicBool::new(false), |_| {}).unwrap();
        let mut tracks = catalog.tracks().unwrap();
        tracks.sort_by(|a, b| a.file_name.cmp(&b.file_name));
        let data = Arc::new(Mutex::new(Data {
            ids: tracks.iter().map(|t| t.id.clone()).collect(),
            order: vec![0, 1],
            infos: vec![SourceInfo::default(); 2],
            ..Default::default()
        }));
        let Opening::Ready(mut source) = SequenceSource::open(catalog, data, 0, 0, 48000, true, Cancel::default()).unwrap() else { panic!("queue failed"); };
        for (i, file) in files.iter().enumerate() {
            let rate = source.initial_rate();
            let mut reference = AudioSource::open(&fixtures.join(file), rate, 0).unwrap();
            let mut n = 0u64;
            while let Some(frame) = source.next_until_rate_change().unwrap() {
                assert_eq!(frame.index, i);
                assert_eq!(frame.position, n);
                assert_eq!(Some(frame.sample), reference.next_frame().unwrap());
                n += 1;
            }
            assert!(n > 0);
            assert!(reference.next_frame().unwrap().is_none());
            if i == 0 {
                assert_eq!(source.pending_rate(), Some(44100));
                let (cursor, index, next) = source.take_rate_transition(Cancel::default()).unwrap().unwrap();
                assert_eq!((cursor, index), (1, 1));
                source = next;
            } else {
                assert!(source.pending_rate().is_none());
            }
        }
    }

    #[test]
    fn changing_source_rates_has_exact_duration_and_no_inserted_block() {
        compare(&["part-a.wav", "dc-44100.wav"], None);
    }
}
