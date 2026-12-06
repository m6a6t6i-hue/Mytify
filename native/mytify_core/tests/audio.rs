use mytify_core::{
    audio::{
        decoder::AudioSource,
        render::{pipe, Signals, BLOCK},
        Action, Player,
    },
    catalog::{Catalog, ScanRequest},
};
use std::{
    alloc::{GlobalAlloc, Layout, System},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicUsize, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};
thread_local! {static WATCH:std::cell::Cell<bool>=const{std::cell::Cell::new(false)};}
static ALLOCS: AtomicUsize = AtomicUsize::new(0);
struct CountAlloc;
unsafe impl GlobalAlloc for CountAlloc {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        if WATCH.try_with(|v| v.get()).unwrap_or(false) {
            ALLOCS.fetch_add(1, Ordering::Relaxed);
        }
        System.alloc(layout)
    }
    unsafe fn dealloc(&self, p: *mut u8, layout: Layout) {
        if WATCH.try_with(|v| v.get()).unwrap_or(false) {
            ALLOCS.fetch_add(1, Ordering::Relaxed);
        }
        System.dealloc(p, layout)
    }
}
#[global_allocator]
static ALLOC: CountAlloc = CountAlloc;
fn fixture(name: &str) -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../test/fixtures")
        .join(name)
}
fn decode(name: &str, rate: u32) -> Vec<[f64; 2]> {
    let mut source = AudioSource::open(&fixture(name), rate, 0).unwrap();
    let mut data = vec![];
    while let Some(frame) = source.next_frame().unwrap() {
        data.push(frame);
    }
    data
}
#[test]
fn native_decoders_read_real_music_formats() {
    for name in [
        "sample.wav",
        "sample.flac",
        "sample.mp3",
        "sample.m4a",
        "audio/codec.ogg",
        "audio/codec.m4a",
    ] {
        let data = decode(name, 48000);
        assert!(data.len() > 40000, "{name}: {}", data.len());
        assert!(data.iter().any(|s| s[0].abs() > 0.01), "{name}");
        assert!(data.iter().all(|s| s.iter().all(|v| v.is_finite())));
    }
}
#[test]
fn flac_and_wav_preserve_24bit_samples_without_resampling() {
    let wav = decode("audio/hires-24.wav", 96000);
    let flac = decode("audio/hires-24.flac", 96000);
    assert_eq!(wav.len(), 48000);
    assert_eq!(wav, flac);
    let source = AudioSource::open(&fixture("audio/hires-24.flac"), 96000, 0).unwrap();
    assert_eq!(source.info.bit_depth, 24);
    assert!(!source.info.resampled);
}
#[test]
fn lossless_alac_matches_pcm_reference() {
    assert_eq!(
        decode("audio/codec.m4a", 48000),
        decode("audio/whole.wav", 48000)
    );
}
#[test]
fn mp3_encoder_delay_and_padding_are_trimmed() {
    let wav = decode("sample.wav", 44100);
    let mp3 = decode("sample.mp3", 44100);
    assert_eq!(mp3.len(), wav.len());
}
#[test]
fn sinc_resampling_has_correct_length_and_rejects_out_of_band_alias() {
    let samples = decode("audio/hires-24.wav", 48000);
    assert_eq!(samples.len(), 24000);
    let amplitude = |frequency: f64| {
        let samples = &samples[512..samples.len() - 512];
        let mut re = 0.0;
        let mut im = 0.0;
        let mut weight = 0.0;
        for (i, s) in samples.iter().enumerate() {
            let w = 0.5
                - 0.5 * (2.0 * std::f64::consts::PI * i as f64 / (samples.len() - 1) as f64).cos();
            let phase = 2.0 * std::f64::consts::PI * frequency * i as f64 / 48000.0;
            re += s[0] as f64 * w * phase.cos();
            im += s[0] as f64 * w * phase.sin();
            weight += w;
        }
        2.0 * (re * re + im * im).sqrt() / weight
    };
    let tone = amplitude(1000.0);
    let alias = amplitude(18000.0);
    assert!((tone - 0.5).abs() < 0.002, "Tone {tone}");
    assert!(alias < 0.0001, "Alias amplitude {alias}");
    println!(
        "SRC 96k->48k: tone {tone:0.6}, 30k alias {:0.1} dBFS",
        20.0 * alias.max(1e-12).log10()
    );
}
#[test]
fn sinc_delay_is_compensated_and_last_samples_are_not_dropped() {
    let output = decode("audio/dc-44100.wav", 48000);
    assert_eq!(
        output.len(),
        (12345.0f64 * 48000.0 / 44100.0).round() as usize
    );
    assert!(output[0][0] > 0.1);
    assert!(
        output.last().unwrap()[0] > 0.1,
        "Tail: {:?}; First: {:?}",
        &output[output.len() - 8..],
        &output[..8]
    );
    assert!(output[500..output.len() - 500]
        .iter()
        .all(|f| (f[0] - 0.25).abs() < 0.0001));
}
#[test]
fn decoder_seek_reaches_requested_pcm_sample() {
    let full = decode("audio/whole.wav", 48000);
    let mut source = AudioSource::open(&fixture("audio/whole.wav"), 48000, 350).unwrap();
    let first = source.next_frame().unwrap().unwrap();
    assert_eq!(first, full[16800]);
}
#[test]
fn wav32_keeps_every_low_bit_through_decode_and_exclusive_renderer(){
    let dir=tempfile::tempdir().unwrap();
    let path=dir.path().join("lowbits.wav");
    let values=[i32::MIN,i32::MIN+1,-16777217,-1,0,1,16777217,i32::MAX];
    let bytes=(values.len()*4) as u32;
    let mut wav=Vec::new();
    wav.extend(b"RIFF");wav.extend((36+bytes).to_le_bytes());wav.extend(b"WAVEfmt ");
    wav.extend(16u32.to_le_bytes());wav.extend(1u16.to_le_bytes());wav.extend(2u16.to_le_bytes());
    wav.extend(48000u32.to_le_bytes());wav.extend(384000u32.to_le_bytes());wav.extend(8u16.to_le_bytes());
    wav.extend(32u16.to_le_bytes());wav.extend(b"data");wav.extend(bytes.to_le_bytes());
    for x in values {wav.extend(x.to_le_bytes());}
    std::fs::write(&path,wav).unwrap();
    let mut source=AudioSource::open(&path,48000,0).unwrap();
    assert_eq!(source.info.bit_depth,32);
    let sig=Arc::new(Signals::new(100.0));
    let (mut feeder,mut renderer)=pipe(48000,sig.clone());
    let mut block=feeder.take().unwrap();block.epoch=1;block.len=values.len()/2;
    for (i,pair) in values.chunks_exact(2).enumerate(){
        let x=source.next_frame().unwrap().unwrap();
        assert_eq!(x,[pair[0] as f64/2147483648.0,pair[1] as f64/2147483648.0]);
        block.samples[i]=x;
    }
    assert!(source.next_frame().unwrap().is_none());
    feeder.send(block);sig.ready.store(true,Ordering::Release);sig.paused.store(false,Ordering::Release);
    let mut samples=[0.0f64;8];assert!(renderer.render_exclusive(&mut samples));
    assert_eq!(samples.map(|x|(x*2147483648.0) as i32),values);
}
#[test]
fn recycled_audio_block_cannot_retain_boundary_flags(){
    let sig=Arc::new(Signals::new(100.0));
    let (mut feeder,_renderer)=pipe(8000,sig);
    // Force the reusable spare path to retain a former marker.
    let mut b=feeder.take().unwrap();
    b.drain=true;b.terminal=true;b.len=512;b.replay_track=0.1;b.replay_album=0.2;
    feeder.spare=Some(b);
    let b=feeder.take().unwrap();
    assert!(!b.drain && !b.terminal);assert_eq!(b.len,0);
    assert_eq!(b.replay_track,1.0);assert_eq!(b.replay_album,1.0);
}
#[test]
fn high_rate_twenty_band_dsp_has_no_callback_allocations(){
    use mytify_core::audio::eq::{Band,Equalizer,FilterKind,Parametric};
    let rate=192000;
    let sig=Arc::new(Signals::new(100.0));
    let (mut feeder,mut renderer)=pipe(rate,sig.clone());
    let bands=(0..20).map(|i|Band{enabled:true,kind:FilterKind::Peak,hz:31.0*1.35f32.powi(i),db:if i%2==0{3.0}else{-3.0},q:1.0}).collect();
    sig.eq.set(&Equalizer{enabled:true,gains:vec![],parametric:Some(Parametric{bands,preamp_db:-6.0})});
    sig.crossfeed.store(3,Ordering::Release);
    sig.ready.store(true,Ordering::Release);sig.paused.store(false,Ordering::Release);
    let mut out=[0.0f64;BLOCK*2];
    let mut elapsed=Duration::ZERO;
    for n in 0..750{
        let mut block=feeder.take().unwrap();block.epoch=1;block.track=0;block.start=(n*BLOCK) as u64;block.len=BLOCK;
        for (i,frame) in block.samples.iter_mut().enumerate(){let x=0.1*(i as f64*0.03).sin();*frame=[x,-x];}
        feeder.send(block);
        let before=ALLOCS.load(Ordering::Relaxed);
        WATCH.with(|v|v.set(true));
        let start=Instant::now();
        renderer.render_f64(&mut out,2);
        elapsed+=start.elapsed();
        WATCH.with(|v|v.set(false));
        assert_eq!(ALLOCS.load(Ordering::Relaxed),before);
        assert!(out.iter().all(|v|v.is_finite() && v.abs()<=1.0));
    }
    assert_eq!(sig.underrun_frames.load(Ordering::Relaxed),0);
    assert_eq!(sig.rendered_frames.load(Ordering::Relaxed),750*BLOCK as u64);
    println!("192 kHz / 20-band EQ + Crossfeed: {:.1}x realtime (callback CPU wall time, excludes decode/driver)",2.0/elapsed.as_secs_f64().max(1e-9));
}
#[test]
fn invalid_audio_is_rejected() {
    assert!(AudioSource::open(&fixture("cover.png"), 48000, 0).is_err());
    assert!(AudioSource::open(&fixture("sample.wav"), 1, 0).is_err());
}
#[test]
fn pcm_and_flac_boundary_has_no_inserted_samples_or_callback_allocations() {
    let reference = decode("audio/whole.wav", 48000);
    let signals = Arc::new(Signals::new(100.0));
    let (mut feeder, mut renderer) = pipe(48000, signals.clone());
    for (track, name) in ["audio/part-a.wav", "audio/part-b.flac"].iter().enumerate() {
        let frames = decode(name, 48000);
        for (n, chunk) in frames.chunks(BLOCK).enumerate() {
            let mut b = feeder.take().unwrap();
            b.epoch = 1;
            b.track = track;
            b.start = (n * BLOCK) as u64;
            b.len = chunk.len();
            b.terminal = false;
            b.samples[..chunk.len()].copy_from_slice(chunk);
            feeder.send(b);
        }
    }
    let mut end = feeder.take().unwrap();
    end.epoch = 1;
    end.len = 0;
    end.terminal = true;
    feeder.send(end);
    signals.ready.store(true, Ordering::Release);
    signals.paused.store(false, Ordering::Release);
    let mut result = vec![0f64; (reference.len() + 512) * 2];
    let before = ALLOCS.load(Ordering::Relaxed);
    WATCH.with(|v| v.set(true));
    for chunk in result.chunks_mut(512 * 2) {
        renderer.render_f64(chunk, 2);
    }
    WATCH.with(|v| v.set(false));
    assert_eq!(
        ALLOCS.load(Ordering::Relaxed) - before,
        0,
        "Callback allocated or freed heap memory"
    );
    for (i, sample) in reference.iter().enumerate() {
        assert_eq!(result[i * 2], sample[0], "left frame {i}");
        assert_eq!(result[i * 2 + 1], sample[1], "right frame {i}");
    }
    assert!(result[reference.len() * 2..].iter().all(|v| *v == 0.0));
    assert!(signals.completed.load(Ordering::Acquire));
    assert_eq!(signals.underrun_frames.load(Ordering::Relaxed), 0);
    assert_eq!(signals.active.load(Ordering::Acquire), 1);
}
#[test]
fn exclusive_direct_pcm_keeps_samples_exact_and_never_forces_volume() {
    let sig = Arc::new(Signals::new(100.0));
    let (mut feeder, mut renderer) = pipe(48000, sig.clone());
    let mut block = feeder.take().unwrap();
    block.len = BLOCK;
    block.epoch = 1;
    let sample = [2147483647.0 / 2147483648.0, -2147483647.0 / 2147483648.0];
    block.samples.fill(sample);
    feeder.send(block);
    sig.ready.store(true, Ordering::Release);
    sig.paused.store(false, Ordering::Release);
    let mut output = [0.0f64; 32];
    assert!(renderer.render_exclusive(&mut output));
    assert!(output.chunks_exact(2).all(|s| s == sample.as_slice()));
    assert!(sig.direct_pcm.load(Ordering::Acquire));
    sig.gain.store(0.25f32.to_bits(), Ordering::Release);
    assert!(!renderer.render_exclusive(&mut output));
    assert!(!sig.direct_pcm.load(Ordering::Acquire));
    assert_eq!(sig.gain.load(Ordering::Acquire), 0.25f32.to_bits());
}

#[test]
fn format_boundary_drains_without_completing_queue_or_consuming_next_frames() {
    let sig = Arc::new(Signals::new(100.0));
    let (mut feeder, mut renderer) = pipe(48000, sig.clone());
    let mut music = feeder.take().unwrap();
    music.len = 2;
    music.epoch = 1;
    music.samples[..2].copy_from_slice(&[[0.125, -0.125], [0.25, -0.25]]);
    feeder.send(music);
    let mut marker = feeder.take().unwrap();
    marker.epoch = 1;
    marker.drain = true;
    feeder.send(marker);
    sig.ready.store(true, Ordering::Release);
    sig.paused.store(false, Ordering::Release);
    let mut out = [0.0; 16];
    renderer.render_exclusive(&mut out);
    assert_eq!(&out[..4], &[0.125, -0.125, 0.25, -0.25]);
    assert!(out[4..].iter().all(|v| *v == 0.0));
    assert_eq!(sig.drain_requested.load(Ordering::Acquire), 1);
    assert_eq!(sig.drained.load(Ordering::Acquire), 0);
    assert!(!sig.completed.load(Ordering::Acquire));
    assert!(!sig.paused.load(Ordering::Acquire));
    assert_eq!(sig.underrun_frames.load(Ordering::Acquire), 0);
    // A user seek invalidates the old drain marker, rather than blocking new audio.
    sig.epoch.store(2, Ordering::Release);
    let mut new_music = feeder.take().unwrap();
    new_music.epoch = 2;
    new_music.len = 1;
    new_music.drain = false;
    new_music.samples[0] = [0.5, -0.5];
    feeder.send(new_music);
    sig.ready.store(true, Ordering::Release);
    renderer.render_exclusive(&mut out[..2]);
    assert_eq!(&out[..2], &[0.5, -0.5]);
}

#[test]
fn pause_keeps_buffer_and_seek_generation_discards_stale_audio() {
    let sig = Arc::new(Signals::new(100.0));
    let (mut feeder, mut renderer) = pipe(48000, sig.clone());
    let mut block = feeder.take().unwrap();
    block.len = 512;
    block.epoch = 1;
    block.samples.fill([0.1, 0.1]);
    feeder.send(block);
    sig.ready.store(true, Ordering::Release);
    let mut output = [9f32; 128];
    renderer.render(&mut output, 2);
    assert!(output.iter().all(|v| *v == 0.0));
    sig.epoch.store(2, Ordering::Release);
    renderer.render(&mut output, 2);
    let mut block = feeder.take().unwrap();
    block.len = 512;
    block.epoch = 2;
    block.track = 2;
    block.start = 24000;
    block.samples.fill([0.75, -0.75]);
    feeder.send(block);
    sig.paused.store(false, Ordering::Release);
    renderer.render(&mut output, 2);
    assert_eq!(&output[..2], &[0.75, -0.75]);
    assert_eq!(sig.position.load(Ordering::Acquire), 24064);
}
fn wait(player: &Player, predicate: impl Fn(&mytify_core::audio::State) -> bool) {
    let start = Instant::now();
    while !predicate(&player.state()) {
        assert!(
            start.elapsed() < Duration::from_secs(8),
            "Player wait timed out: {}",
            serde_json::to_string(&player.state()).unwrap()
        );
        std::thread::sleep(Duration::from_millis(10));
    }
}
fn library() -> (
    tempfile::TempDir,
    tempfile::TempDir,
    Arc<Catalog>,
    Vec<String>,
) {
    let source = tempfile::tempdir().unwrap();
    let data = tempfile::tempdir().unwrap();
    for file in ["part-a.wav", "part-b.flac"] {
        std::fs::copy(fixture(&format!("audio/{file}")), source.path().join(file)).unwrap();
    }
    let c = Arc::new(Catalog::open(data.path()).unwrap());
    c.scan(
        ScanRequest {
            paths: vec![source.path().to_string_lossy().into()],
            folder: true,
            ..Default::default()
        },
        &std::sync::atomic::AtomicBool::new(false),
        |_| {},
    )
    .unwrap();
    let ids = c.tracks().unwrap().into_iter().map(|t| t.id).collect();
    (source, data, c, ids)
}
#[test]
fn rust_player_advances_without_any_ui_polling() {
    let (_source, _data, c, ids) = library();
    let p = Player::new(c, true, None);
    p.command(Action::Load {
        ids: ids.clone(),
        index: 0,
    })
    .unwrap();
    // This checks autonomous queue completion, not OS timer precision.
    // Leave headroom for coarse Windows sleep resolution and concurrent builds.
    std::thread::sleep(Duration::from_millis(3000));
    let state = p.state();
    assert!(state.completed);
    assert_eq!(state.current_id, Some(ids[1].clone()));
    assert_eq!(state.rendered_frames, 48000);
}
#[test]
fn compact_queue_snapshot_omits_unchanged_ids_and_resyncs_after_stop() {
    let (_source, _data, c, ids) = library();
    let durations = c.queue_durations(&ids[..1]).unwrap();
    assert_eq!(durations.len(), 1);
    assert!(durations.contains_key(&ids[0]));
    let p = Player::new(c, true, None);
    p.command(Action::Load { ids: ids.clone(), index: 0 }).unwrap();
    wait(&p, |s| s.queue_ids == ids);
    let initial = p.state();
    let (compact, same) = p.state_since(Some(initial.revision));
    assert!(same);
    assert!(compact.queue_ids.is_empty());
    assert_eq!(compact.current_id, initial.current_id);
    p.command(Action::Stop).unwrap();
    wait(&p, |s| s.queue_ids.is_empty());
    let (cleared, same) = p.state_since(Some(initial.revision));
    assert!(!same);
    assert!(cleared.queue_ids.is_empty());
}

#[test]
fn rust_player_pause_seek_repeat_shuffle_and_stop() {
    let (_source, _data, c, ids) = library();
    let p = Player::new(c, true, None);
    p.command(Action::Load {
        ids: ids.clone(),
        index: 0,
    })
    .unwrap();
    wait(&p, |s| s.position_ms > 50);
    p.command(Action::Pause).unwrap();
    let paused = p.state().position_ms;
    std::thread::sleep(Duration::from_millis(80));
    assert_eq!(p.state().position_ms, paused);
    p.command(Action::Seek { position_ms: 200 }).unwrap();
    wait(&p, |s| !s.buffering);
    assert_eq!(p.state().position_ms, 200);
    p.command(Action::Shuffle { value: true }).unwrap();
    assert_eq!(p.state().queue_ids[0], ids[0]);
    p.command(Action::Repeat { value: true }).unwrap();
    p.command(Action::Play).unwrap();
    wait(&p, |s| s.rendered_frames > 10000);
    assert!(p.state().repeat);
    p.command(Action::Stop).unwrap();
    assert!(p.state().queue_ids.is_empty());
    assert!(!p.state().playing);
}
#[test]
fn failed_device_does_not_persist_or_fall_back_and_volume_survives_restart() {
    let (_source, data, c, ids) = library();
    let p = Player::new(c.clone(), true, None);
    p.command(Action::Load { ids, index: 0 }).unwrap();
    p.command(Action::Volume { value: 37.0 }).unwrap();
    p.command(Action::Device {
        id: "missing-device".into(),
    })
    .unwrap_err();
    assert_eq!(p.state().selected_device, "auto");
    assert!(!p.state().playing);
    p.command(Action::Device {
        id: "test-44100".into(),
    })
    .unwrap();
    assert_eq!(p.state().output.unwrap().sample_rate, 44100);
    p.flush_settings().unwrap();
    drop(p);
    let start = Instant::now();
    while !data.path().join("audio-settings.json").exists() {
        assert!(start.elapsed() < Duration::from_secs(3));
        std::thread::sleep(Duration::from_millis(10));
    }
    let p = Player::new(c, true, None);
    assert!((p.state().volume - 37.0).abs() < 0.001);
    assert_eq!(p.state().selected_device, "test-44100");
    assert!(p.command(Action::Volume { value: 101.0 }).is_err());
}
#[test]
fn missing_source_reports_error_and_finishes_instead_of_looping() {
    let (source, _data, c, ids) = library();
    let p = Player::new(c, true, None);
    std::fs::remove_dir_all(source.path()).unwrap();
    p.command(Action::Repeat { value: true }).unwrap();
    p.command(Action::Load { ids, index: 0 }).unwrap();
    wait(&p, |s| s.completed);
    assert!(p.state().error.is_some());
}
#[test]
fn resampled_impulses_keep_input_alignment_at_both_ends() {
    let frames = decode("audio/impulse-44100.wav", 48000);
    assert_eq!(
        frames.len(),
        (2048.0f64 * 48000.0 / 44100.0).round() as usize
    );
    let peak = frames[530..560]
        .iter()
        .enumerate()
        .max_by(|a, b| a.1[0].abs().total_cmp(&b.1[0].abs()))
        .unwrap()
        .0
        + 530;
    assert!((peak as i64 - 544).abs() <= 1, "Shifted impulse at {peak}");
    assert!(frames[0][0].abs() > 0.3);
    assert!(frames.last().unwrap()[0].abs() > 0.3);
}
