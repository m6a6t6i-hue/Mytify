# Mytify Next — development and release gate

All development on `wip-mytify-next`; do not merge to main, create public releases/tags, push builds-android/builds-windows, or update Myappz before owner acceptance of the complete roadmap. Existing stable release remains available. Android/Windows workflows run on pushes to this branch (or manual dispatch): Actions artifacts only. Android test package `pl.mytify.app.test`, debug signing, separate app data; updater UI disabled in both test builds. Windows test EXE is portable; close stable Mytify first (desktop singleton is still shared). CI-built test EXE defaults to `%LOCALAPPDATA%/Mytify-Test/library-v2` and port 47174; never pass a production `--data-dir`. Public repo source and Actions artifacts are not confidential.

## Ordered roadmap
1. Audio Engine: truthful source/output diagnostics, WASAPI exclusive, native rate negotiation, bit-perfect validation (no DSP/gain/resampling), USB DAC Android, parametric EQ, AutoEQ per device, ReplayGain, gapless, high-precision DSP, crossfeed/dither and DSD/DoP where supported. Preserve default compatible playback.
2. Lyrics: embedded and sidecar LRC/TXT/TTML, synchronized lyrics, word timing if available, optional LRCLIB, local cache, romanization/translations where available.
3. Library: folders/path/year/track ordering, multi-key sorting, smart playlists, M3U import/export, filters and stats.
4. Visual experience: animated art, visualizers, fullscreen, themes; keep current UI and optional sharp-corner theme.
5. Connectivity: Plex/Jellyfin, optional scrobbling, playlist sync; platform expansion subject to separate feasibility.

## Audio Engine first increment
Do not infer lossy encoding from unknown bit depth, and do not claim no resampling on Android's system output when the mixer path has not been measured. This change is diagnostics only, not a bit-perfect implementation.

## Audio Engine second increment
Signed PCM conversion is now a separately tested component; shared Windows output accepts I24 in addition to F32/I16/I32. Existing 16-bit dither stays enabled; integer conversion tests exercise exact 16-bit and sampled 24-bit roundtrips without dither. These tests are not proof of bit-perfect hardware output. CPAL 0.18 uses shared WASAPI; exclusive output requires a separate native backend and per-track rate renegotiation. Analysis failures must fail CI, not be swallowed.

## Audio Engine third increment
Experimental native Windows WASAPI Exclusive output is selectable as a separate entry per physical WASAPI device. It probes stereo PCM24 (32-bit or packed container) and PCM16, opens an exclusive endpoint stream on its own COM thread and reports the negotiated output format. Shared playback stays the default. It uses the device's preferred rate (or supported fallback), not the track rate yet. DSP, volume, and 16-bit dither remain active; this is explicitly NOT bit-perfect. Switching modes can release the prior output; no silent fallback. Requires Windows build and physical DAC/device testing before relying on this path.

## Audio Engine fourth increment
Exclusive output prefers the decoded first track's sample rate on load, explicit next/previous, jump or seek (when a fresh sequence starts). The converter is rebuilt before the first sample is emitted, retaining the already opened reader. Same-rate album transitions keep their gapless path. Automatic mixed-rate queue transitions still use the existing resampler until a hardware-buffer drain protocol is implemented; no claim of fully automatic native-rate switching yet. Added a sample-exact same-rate boundary test after initial renegotiation. Unsupported native rates use a format the selected endpoint actually accepts and source diagnostics indicate resampling. Full DSP bypass is still outstanding.

## Audio Engine fifth increment
Exclusive rendering can use a direct PCM bypass only at actual unity software gain and with no active equalizer filters. No automatic volume increase, no forced EQ changes. 16-bit dither is skipped only for exactly representable direct samples; nonrepresentable samples still get the normal conversion. UI reports actual callback bypass, never a verified bit-perfect badge. Resampling and channel conversion can still occur upstream; physical DAC verification, mixed-rate drain and strict source format eligibility remain outstanding. Added renderer and PCM representability tests. Exclusive outputs now have a visible distinct label in the device selector.

## Audio Engine sixth increment
Exclusive sequences now stop at a different source sample rate and retain the opened next decoder. A nonterminal epoch-tagged boundary drains queued PCM and asks the exclusive hardware thread to stop submitting buffers. After the endpoint reports zero padding, the worker renegotiates the next track rate and resumes. Seeks/stops invalidate old boundaries through the existing generation counter. Same-rate playback and nonexclusive paths keep their prior behavior. Mixed-rate transitions can contain a short silent gap while the DAC relocks; actual hardware drain and switching still need Windows/DAC validation. Added a renderer boundary test.

## Audio Engine seventh increment (Rust DSP)
Added persisted parametric EQ configuration with up to 20 bands, peak/shelf/pass/notch filters, frequency, gain, Q, enable and negative preamp, with f64 coefficients/state, fixed callback storage and exact disabled bypass. Positive gain headroom is estimated from boosts, not a guarantee against resonant overshoot. Graphic EQ remains default. Android now uses the matching persisted configuration and filter math, with a matching method-channel command and native notch test. Flutter controls are still required before the feature is complete. Native response tests added.

## AutoEQ import
Offline paste import for standard AutoEQ Equalizer APO parametric presets. Strict validation, up to 20 filters, preserves preamp and enabled flags. Imported EQ starts disabled to prevent unexpected level changes. No remote headphone search, file picker or per-device automation yet. Corrected Rust negative comparison syntax in response test.

## Device EQ profiles
One named PEQ snapshot per explicitly selected output, saved in UI preferences. Apply on explicit selection; pause around transition and resume only after success. Disable previous bound EQ when moving to an unbound device. System default (auto), DLNA and test sinks are not binding targets. Android local physical Bluetooth/USB routes are not yet exposed individually; OS-driven changes and startup restoration are not implemented. No forced software volume change. Fixed AutoEQ Dart interpolation lint.

## ReplayGain first increment (Windows)
Read standard track/album gain and peak metadata from the existing Symphonia probe and format reader, including WebDAV readers. Carry both gains in the queued PCM block so prefetched album boundaries use the correct tags. Mode is persisted, Off by default, Album falls back to Track, absent gain is unity, absent peak prevents boost. Peak guard is a sample-peak estimate before DSP, not a true-peak limiter. Direct PCM is disabled when normalization is enabled. Shared UI exposes mode when supported. Android metadata and render integration, measurement/tag writer and physical validation remain outstanding.

## ReplayGain Android
Android reads Vorbis comments (FLAC/Ogg) and ID3 TXXX gain/peak tags from Media3's decoded output format metadata on the audio thread, with per-sink state replaced on configure. Modes and peak policy match Windows; normalization precedes EQ and never changes user volume. Buffer retries retain the already processed PCM. No tag guessing, true-peak limiter or scan/tag writer. Format handoff and gapless transitions must be verified on device, and normalization is not applied to DLNA receivers. Mode persists independently of EQ.

## Offline loudness analysis (Windows first increment)
Single local track analysis from Audio settings, on a separate worker thread. Mono/stereo K-weighted 48 kHz measurement with 400 ms blocks, 100 ms hop, -70 LUFS absolute and -10 LU relative gates (BS.1770). Playback target -18 LUFS, sample peak guard (not true peak). Results cached by content ID in loudness-v1; original files untouched; embedded track tags win. Album aggregation, Android analysis, cancellation, conformance/reference corpus testing and hardware validation remain outstanding. No automatic whole-library scan.

## Album loudness (Windows)
Analyze the current album membership from the library view, up to 500 local tracks. Pool K-weighted block energies across independently decoded tracks and apply the absolute and relative gates globally, rather than averaging LUFS. One album gain and peak, with per-track results cached too. Existing embedded album/track tags take precedence. No audio files changed. Progress and cancel during album scan; no album result published on cancellation or unreadable member. Independent track boundary windows and cache by track ID mean a changed album grouping requires reanalysis. Android measurement, reference conformance and true-peak remain outstanding.

## Android loudness analysis
Dedicated local MediaExtractor/MediaCodec decode worker with native-rate K-weighting (De Man coefficient reconstruction), 400 ms/100 ms gated block analysis, pooled album energies, sample peak and -18 LUFS playback target. Single track and album controls, progress and cancellation share the existing Flutter settings. Atomic per-track cache files in app storage. Embedded-tag playback remains unchanged: measured-cache playback integration still needs reliable source identity at the decoder/sink boundary, especially for gapless, and is intentionally not approximated by UI current-track timing. Native codec coverage, encoder trim and cross-platform reference tests remain outstanding.

## Android measured ReplayGain integration
The sink resolves the concrete track using Media3 AudioSinkConfig.timeline and mediaPeriodId. It never consults the UI's current track. Measurements are loaded off the rendering thread into immutable cache snapshots; configure merges measured track/album gain only where embedded tags are absent. New measurements apply on the next sink configuration (reopen/track transition), not instantly to already queued PCM. Unknown identity leaves embedded tags alone. Physical same-format gapless transitions, startup timing and native builds still need validation; no claim of completed end-to-end testing.

## Android USB DAC first increment
Enumerate attached USB audio outputs, explicit Media3 preferred-device routing, report device-declared rates and Android 14+ BIT_PERFECT mixer capabilities. Requested route is not proof of actual routing; no mixer preference is set and no USB driver is claimed. On disconnect pause playback and clear the route preference instead of automatically playing through the phone speaker. Connection-scoped Android device IDs are excluded from persistent EQ profiles. Actual AudioTrack routing verification and explicit, format-matched bit-perfect mixer activation with safe volume policy are outstanding. Android below 14 has no preferred mixer API.

## USB Direct experimental mixer preference (Android 14+)
Opt-in, external volume warning, no automatic resume or gain increase. Require unity player volume, EQ/ReplayGain off, decoded stereo PCM16 and an exact USB mixer attribute match. Request and read back BIT_PERFECT attributes before sink configuration; reject unsupported PCM/control changes without automatic shared fallback. Release preference on explicit disable, device switch, unplug or service exit. This is a platform mixer preference, not a raw USB driver, not a hardware-verified bit-perfect path. AudioTrack format/routing and physical device tests remain required; higher bit depths/DoP not yet accepted. Never persist the opt-in across restart.

## USB Direct Hi-Res format gate
Negotiate exact stereo integer PCM16/24/32 where the platform exposes a matching BIT_PERFECT attribute. A forwarding Media3 output provider checks the post-processor output config before creating an AudioTrack; reject rate, encoding, channel mask, offload or tunneling mismatch. Observe AudioTrack.routedDevice and pause on a known wrong route. UI separates requested format and OS-reported route from hardware verification. Media3's stock float-output path can convert integer 24/32-bit data to float; such conversion is intentionally blocked. Full high-resolution support needs an integer-preserving output path and hardware tests. No 32-bit precision is inferred from float.

## Reversible PCM24 output adapter
Where Media3 is configured from known integer PCM24 and its internal processing returns float32, an exact grid-checked float-to-packed-24 adapter creates a matching USB PCM24 AudioTrack and maps partial writes in bytes without changing frame counts or timestamps. No rounding, clipping or dither; reject out-of-grid samples. Float-origin and PCM32-to-float paths remain blocked; native integer PCM32 needs a separate path. Tests cover every signed 24-bit integer plus invalid samples and byte packing. This is reversible numeric representation, not proof of unaltered content end-to-end. Validate real Media3 buffering/reuse, codec source precision and DAC routing on hardware.

## Gate
Each phase: automated tests and downloadable Actions artifacts. Final: manual owner acceptance on Android and Windows, regression checks for local playback, network playback, Android Auto, ripping, transfers and library persistence. No release without explicit owner approval. Increment stable version only when preparing approved release. Verify publication and updater paths at merge.

## Integer PCM32 prototype (Android)
Standalone RIFF/WAVE integer PCM32 stereo reader (including extensible PCM with 32 valid bits), frame-aligned read/skip, and isolated AudioTrack PCM32 writer prototype. No float, rounding or dithering. Tests include signed extremes and low bits that float32 cannot retain. The writer is deliberately not wired into playback: mixer preference ownership, confirmed-route startup handshake, focus, queue, seek/pause, drain, and FLAC32 decoding remain outstanding. Existing Media3 PCM32-to-float block remains in force. No claim of working PCM32 playback yet.

## PCM32 session lifecycle prototype
Isolated Android 14+ session controller with explicit consent, local WAV validation, exact mixer preference ownership, audio focus, cancellation and pause/resume. Silence-only startup, require reported USB route before sending music, check route on every nonblocking write, periodically verify mixer preference, drain by unsigned hardware playback head with stall timeouts, then release output/focus/preference. Start-frame offset enables later seek by reopening the source. Standalone only: existing MediaSession queue/controller and FLAC32 decode still need integration; no user-visible playback switch added. No end-to-end DAC verification.

## Experimental PCM32 MediaSession integration
Explicit local WAV32-only mode in Audio settings, separate from Media3 USB Direct. Reuses MediaLibrarySession via SimpleBasePlayer, with play/pause, stop, seek by restart, playlist replacement/add/remove/move, next/previous and repeat. No automatic fallback; invalid files stop with an error. Volume control is external, EQ/ReplayGain hidden in this mode. Exit or change devices only after the native worker releases its output; when busy, stop and retry. Shuffle, FLAC32, gapless transitions, notification/Android Auto behavior and hardware testing remain outstanding. Not persisted on restart.
