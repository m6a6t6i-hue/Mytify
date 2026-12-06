use super::render::{Renderer, Signals};
#[cfg(any(windows, test))]
mod pcm;
#[cfg(all(windows, feature = "desktop"))]
mod exclusive;
#[cfg(windows)]
use anyhow::anyhow;
use anyhow::{bail, Result};
use serde::Serialize;
use std::sync::{atomic::Ordering, Arc};
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Device {
    pub id: String,
    pub name: String,
}
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct OutputInfo {
    pub device_id: String,
    pub name: String,
    pub sample_rate: u32,
    pub channels: u16,
    pub sample_format: String,
    pub backend: String,
    pub shared: bool,
    pub test_sink: bool,
}
pub struct Spec {
    pub info: OutputInfo,
    network: Option<crate::network::Target>,
    #[cfg(all(windows, feature = "desktop"))]
    exclusive: Option<(String, exclusive::Format)>,
    #[cfg(windows)]
    device: Option<cpal::Device>,
    #[cfg(windows)]
    config: Option<cpal::SupportedStreamConfig>,
}
pub struct OutputHandle {
    _network: Option<crate::airplay::Output>,
    #[cfg(all(windows, feature = "desktop"))]
    _exclusive: Option<exclusive::Handle>,
    #[cfg(windows)]
    _stream: Option<cpal::Stream>,
    #[cfg(debug_assertions)]
    _test: Option<TestClock>,
}
#[cfg(debug_assertions)]
struct TestClock {
    stop: Arc<std::sync::atomic::AtomicBool>,
    thread: Option<std::thread::JoinHandle<()>>,
}
#[cfg(debug_assertions)]
impl Drop for TestClock {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

pub fn devices(test: bool) -> Result<Vec<Device>> {
    let mut result = vec![Device {
        id: "auto".into(),
        name: "Domyślne urządzenie systemu".into(),
    }];
    #[cfg(debug_assertions)]
    if test {
        result.push(Device {
            id: "test-48000".into(),
            name: "Test 48 kHz (bez dźwięku)".into(),
        });
        result.push(Device {
            id: "test-44100".into(),
            name: "Test 44,1 kHz (bez dźwięku)".into(),
        });
        return Ok(result);
    }
    let _ = test;
    #[cfg(windows)]
    {
        use cpal::traits::{DeviceTrait, HostTrait};
        let host = cpal::default_host();
        for d in host.output_devices()? {
            let id = d.id()?.to_string();
            let name = d.description()?.name().to_string();
            result.push(Device { id: id.clone(), name: name.clone() });
            #[cfg(feature = "desktop")]
            if id.starts_with("wasapi:") {
                result.push(Device { id: format!("exclusive:{id}"), name: format!("{name} · WASAPI Exclusive (test)") });
            }
        }
        Ok(result)
    }
    #[cfg(not(windows))]
    {
        let _ = &mut result;
        bail!("Natywne wyjście tej paczki jest dostępne na Windows.")
    }
}
pub fn select(id: &str, test: bool, preferred_rate: Option<u32>) -> Result<Spec> {
    let _ = preferred_rate;
    if let Some(t) = crate::network::target(id).filter(|t| t.kind == "airplay") {
        if t.auth == 1 {
            bail!("Odbiornik wymaga hasła AirPlay. Wybierz DLNA lub wyłącz hasło na odbiorniku.")
        }
        return Ok(Spec {
            info: OutputInfo {
                device_id: id.into(),
                name: t.name.clone(),
                sample_rate: 44100,
                channels: 2,
                sample_format: "PCM16 / ALAC".into(),
                backend: "AirPlay · 16 bit / 44,1 kHz".into(),
                shared: false,
                test_sink: false,
            },
            network: Some(t),
            #[cfg(all(windows, feature = "desktop"))]
            exclusive: None,
            #[cfg(windows)]
            device: None,
            #[cfg(windows)]
            config: None,
        });
    }

    #[cfg(debug_assertions)]
    if test {
        let rate = match id {
            "auto" | "test-48000" => 48000,
            "test-44100" => 44100,
            _ => bail!("Nie znaleziono urządzenia testowego."),
        };
        return Ok(Spec {
            network: None,
            #[cfg(all(windows, feature = "desktop"))]
            exclusive: None,
            info: OutputInfo {
                device_id: id.into(),
                name: "Wyjście testowe — bez dźwięku".into(),
                sample_rate: rate,
                channels: 2,
                sample_format: "F32".into(),
                backend: "test-clock".into(),
                shared: true,
                test_sink: true,
            },
            #[cfg(windows)]
            device: None,
            #[cfg(windows)]
            config: None,
        });
    }
    let _ = test;
    #[cfg(windows)]
    {
        use cpal::traits::{DeviceTrait, HostTrait};
        let host = cpal::default_host();
        #[cfg(feature = "desktop")]
        if let Some(raw) = id.strip_prefix("exclusive:") {
            let endpoint = raw.strip_prefix("wasapi:").ok_or_else(|| anyhow!("Invalid WASAPI endpoint"))?;
            let device = host.device_by_id(&raw.parse::<cpal::DeviceId>()?).ok_or_else(|| anyhow!("WASAPI device unavailable"))?;
            let default_rate = device.default_output_config()?.sample_rate();
            let format = exclusive::probe(endpoint.to_string(), preferred_rate.unwrap_or(default_rate), default_rate)?;
            return Ok(Spec {
                info: OutputInfo {
                    device_id: id.into(), name: device.description()?.name().into(),
                    sample_rate: format.rate, channels: 2, sample_format: format.label(),
                    backend: "Windows WASAPI Exclusive (experimental)".into(), shared: false, test_sink: false,
                },
                network: None, exclusive: Some((endpoint.to_string(), format)), device: None, config: None,
            });
        }
        let device = if id == "auto" {
            host.default_output_device()
        } else {
            host.device_by_id(&id.parse::<cpal::DeviceId>()?)
        }
        .ok_or_else(|| {
            anyhow!("Urządzenie jest niedostępne. Wybierz inne wyjście w ustawieniach dźwięku.")
        })?;
        let default = device.default_output_config()?;
        let rate = default.sample_rate();
        let config = device
            .supported_output_configs()?
            .find(|c| {
                c.channels() == 2
                    && c.sample_format() == cpal::SampleFormat::F32
                    && c.min_sample_rate() <= rate
                    && c.max_sample_rate() >= rate
            })
            .map(|c| c.with_sample_rate(rate))
            .unwrap_or(default);
        if !matches!(
            config.sample_format(),
            cpal::SampleFormat::F32 | cpal::SampleFormat::I16 | cpal::SampleFormat::I24 | cpal::SampleFormat::I32
        ) {
            bail!("Wyjście wymaga nieobsługiwanego formatu próbek. Wybierz inne urządzenie.");
        }
        if !(1..=8).contains(&config.channels()) {
            bail!("Nieobsługiwana liczba kanałów urządzenia.");
        }
        let info = OutputInfo {
            device_id: device.id()?.to_string(),
            name: device.description()?.name().into(),
            sample_rate: config.sample_rate(),
            channels: config.channels(),
            sample_format: format!("{:?}", config.sample_format()),
            backend: "Windows WASAPI / CPAL".into(),
            shared: true,
            test_sink: false,
        };
        Ok(Spec {
            network: None,
            #[cfg(all(windows, feature = "desktop"))]
            exclusive: None,
            info,
            device: Some(device),
            config: Some(config),
        })
    }
    #[cfg(not(windows))]
    {
        let _ = id;
        bail!("Natywne wyjście tej paczki jest dostępne na Windows.")
    }
}
pub fn open(
    spec: Spec,
    mut renderer: Renderer,
    signals: Arc<Signals>,
    capture: Option<std::path::PathBuf>,
) -> Result<OutputHandle> {
    #[cfg(all(windows, feature = "desktop"))]
    if let Some((endpoint, format)) = spec.exclusive {
        return Ok(OutputHandle {
            _network: None, _exclusive: Some(exclusive::open(endpoint, format, renderer, signals)?),
            _stream: None,
            #[cfg(debug_assertions)]
            _test: None,
        });
    }
    if let Some(t) = spec.network {
        return Ok(OutputHandle {
            _network: Some(crate::airplay::open(t, renderer, signals)?),
            #[cfg(all(windows, feature = "desktop"))]
            _exclusive: None,
            #[cfg(windows)]
            _stream: None,
            #[cfg(debug_assertions)]
            _test: None,
        });
    }
    #[cfg(debug_assertions)]
    if spec.info.test_sink {
        let stop = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let flag = stop.clone();
        let rate = spec.info.sample_rate;
        let thread = std::thread::spawn(move || {
            use std::io::Write;
            let mut file = capture.and_then(|p| {
                std::fs::OpenOptions::new()
                    .create(true)
                    .append(true)
                    .open(p)
                    .ok()
            });
            let mut buffer = [0.0f32; 1024];
            let period = std::time::Duration::from_secs_f64(512.0 / rate as f64);
            while !flag.load(Ordering::Acquire) {
                let now = std::time::Instant::now();
                renderer.render(&mut buffer, 2);
                if let Some(file) = &mut file {
                    let mut bytes = [0u8; 4096];
                    for (chunk, sample) in bytes.chunks_exact_mut(4).zip(buffer.iter()) {
                        chunk.copy_from_slice(&sample.to_le_bytes());
                    }
                    let _ = file.write_all(&bytes);
                }
                if let Some(wait) = period.checked_sub(now.elapsed()) {
                    std::thread::sleep(wait);
                }
            }
        });
        return Ok(OutputHandle {
            _network: None,
            #[cfg(all(windows, feature = "desktop"))]
            _exclusive: None,
            #[cfg(windows)]
            _stream: None,
            _test: Some(TestClock {
                stop,
                thread: Some(thread),
            }),
        });
    }
    let _ = capture;
    #[cfg(windows)]
    {
        use cpal::traits::{DeviceTrait, StreamTrait};
        let device = spec.device.ok_or_else(|| anyhow!("Brak urządzenia"))?;
        let supported = spec.config.ok_or_else(|| anyhow!("Brak konfiguracji"))?;
        let channels = supported.channels() as usize;
        let config = supported.config();
        let error = move |_e| {
            signals.device_failed.store(true, Ordering::Release);
            signals.paused.store(true, Ordering::Release);
        };
        let stream = match supported.sample_format() {
            cpal::SampleFormat::F32 => device.build_output_stream(
                config,
                move |data: &mut [f32], _| renderer.render(data, channels),
                error,
                None,
            )?,
            cpal::SampleFormat::I16 => {
                let mut dither = pcm::Tpdf::new(1);
                device.build_output_stream(
                    config,
                    move |data: &mut [i16], _| {
                        let mut scratch = [0f64; 4096];
                        for chunk in data.chunks_mut(512 * channels) {
                            renderer.render_f64(&mut scratch[..chunk.len()], channels);
                            for (dest, &sample) in chunk.iter_mut().zip(scratch.iter()) {
                                *dest = pcm::quantize(sample, 16, Some(&mut dither)) as i16;
                            }
                        }
                    },
                    error,
                    None,
                )?
            }
            cpal::SampleFormat::I24 => device.build_output_stream(
                config,
                move |data: &mut [cpal::I24], _| {
                    let mut scratch = [0f64; 4096];
                    for chunk in data.chunks_mut(512 * channels) {
                        renderer.render_f64(&mut scratch[..chunk.len()], channels);
                        for (dest, &sample) in chunk.iter_mut().zip(scratch.iter()) {
                            *dest = cpal::I24::new_unchecked(pcm::quantize(sample, 24, None));
                        }
                    }
                },
                error,
                None,
            )?,
            cpal::SampleFormat::I32 => device.build_output_stream(
                config,
                move |data: &mut [i32], _| {
                    let mut scratch = [0f64; 4096];
                    for chunk in data.chunks_mut(512 * channels) {
                        renderer.render_f64(&mut scratch[..chunk.len()], channels);
                        for (dest, &sample) in chunk.iter_mut().zip(scratch.iter()) {
                            *dest = pcm::quantize(sample, 32, None);
                        }
                    }
                },
                error,
                None,
            )?,
            _ => bail!("Nieobsługiwany format wyjścia"),
        };
        stream.play()?;
        Ok(OutputHandle {
            _network: None,
            #[cfg(feature = "desktop")]
            _exclusive: None,
            _stream: Some(stream),
            #[cfg(debug_assertions)]
            _test: None,
        })
    }
    #[cfg(not(windows))]
    {
        let _ = (spec, renderer, signals);
        bail!("Brak systemowego wyjścia audio dla tej platformy.")
    }
}
