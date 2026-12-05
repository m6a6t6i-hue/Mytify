//! 10-band graphic equalizer applied in the render callback: peaking biquads (RBJ),
//! no allocation, coefficients recomputed only when the settings change.
use serde::{Deserialize, Serialize};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};

pub const BANDS: [f32; 10] = [31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0];
pub const MAX_DB: f32 = 12.0;
/// About one octave per band.
const Q: f32 = 1.41;
pub const MAX_FILTERS: usize = 20;

#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum FilterKind { #[default] Peak, LowShelf, HighShelf, LowPass, HighPass, Notch }
impl FilterKind {
    fn from_code(v: u32) -> Self { match v { 1 => Self::LowShelf, 2 => Self::HighShelf, 3 => Self::LowPass, 4 => Self::HighPass, 5 => Self::Notch, _ => Self::Peak } }
}
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Band { pub kind: FilterKind, pub hz: f32, pub db: f32, pub q: f32, pub enabled: bool }
impl Band {
    fn clean(self) -> Self {
        let safe = |x: f32, default: f32, min: f32, max: f32| if x.is_finite() { x.clamp(min, max) } else { default };
        Self { hz: safe(self.hz, 1000.0, 20.0, 20000.0), db: safe(self.db, 0.0, -24.0, 24.0), q: safe(self.q, 1.0, 0.1, 18.0), ..self }
    }
}
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Parametric { pub bands: Vec<Band>, pub preamp_db: f32 }
impl Parametric {
    fn clean(mut self) -> Self {
        self.bands.truncate(MAX_FILTERS);
        for b in &mut self.bands { *b = b.clean(); }
        self.preamp_db = if self.preamp_db.is_finite() { self.preamp_db.clamp(-60.0, 0.0) } else { 0.0 };
        self
    }
}

#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Equalizer {
    pub enabled: bool,
    /// dB per band, -12..=12.
    pub gains: Vec<f32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub parametric: Option<Parametric>,
}
impl Equalizer {
    pub fn clean(mut self) -> Self {
        self.gains.resize(BANDS.len(), 0.0);
        for g in &mut self.gains {
            *g = if g.is_finite() { g.clamp(-MAX_DB, MAX_DB) } else { 0.0 };
        }
        self.parametric = self.parametric.map(Parametric::clean);
        self
    }
}

/// Settings shared with the callback.
pub struct Shared {
    enabled: AtomicBool,
    gains: [AtomicU32; 10],
    version: AtomicU64,
    parametric: AtomicBool,
    count: AtomicU32,
    preamp_db: AtomicU32,
    bands: [[AtomicU32; 5]; MAX_FILTERS],
}
impl Shared {
    pub fn new(eq: &Equalizer) -> Self {
        let s = Self {
            enabled: AtomicBool::new(false),
            gains: std::array::from_fn(|_| AtomicU32::new(0)),
            version: AtomicU64::new(0),
            parametric: AtomicBool::new(false), count: AtomicU32::new(0), preamp_db: AtomicU32::new(0),
            bands: std::array::from_fn(|_| std::array::from_fn(|_| AtomicU32::new(0))),
        };
        s.set(eq);
        s
    }
    pub fn set(&self, eq: &Equalizer) {
        let eq = eq.clone().clean();
        self.version.fetch_add(1, Ordering::SeqCst);
        for (a, g) in self.gains.iter().zip(&eq.gains) {
            a.store(g.to_bits(), Ordering::Relaxed);
        }
        self.enabled.store(eq.enabled, Ordering::Relaxed);
        self.parametric.store(eq.parametric.is_some(), Ordering::Relaxed);
        if let Some(p) = eq.parametric {
            self.count.store(p.bands.len() as u32, Ordering::Relaxed);
            self.preamp_db.store(p.preamp_db.to_bits(), Ordering::Relaxed);
            for (dst, b) in self.bands.iter().zip(p.bands) {
                for (a, v) in dst.iter().zip([b.kind as u32, b.hz.to_bits(), b.db.to_bits(), b.q.to_bits(), b.enabled as u32]) {
                    a.store(v, Ordering::Relaxed);
                }
            }
        }
        self.version.fetch_add(1, Ordering::SeqCst);
    }
}

#[derive(Clone, Copy, Default)]
struct Biquad { b0: f64, b1: f64, b2: f64, a1: f64, a2: f64 }
impl Biquad {
    fn new(b: Band, rate: f32) -> Self {
        let a = 10f64.powf(b.db as f64 / 40.0);
        let w = 2.0 * std::f64::consts::PI * b.hz as f64 / rate as f64;
        let c = w.cos();
        let alpha = w.sin() / (2.0 * b.q as f64);
        let beta = 2.0 * a.sqrt() * alpha;
        let (b0,b1,b2,a0,a1,a2) = match b.kind {
            FilterKind::Peak => (1.0+alpha*a,-2.0*c,1.0-alpha*a,1.0+alpha/a,-2.0*c,1.0-alpha/a),
            FilterKind::LowPass => ((1.0-c)/2.0,1.0-c,(1.0-c)/2.0,1.0+alpha,-2.0*c,1.0-alpha),
            FilterKind::HighPass => ((1.0+c)/2.0,-(1.0+c),(1.0+c)/2.0,1.0+alpha,-2.0*c,1.0-alpha),
            FilterKind::Notch => (1.0,-2.0*c,1.0,1.0+alpha,-2.0*c,1.0-alpha),
            FilterKind::LowShelf => (a*((a+1.0)-(a-1.0)*c+beta),2.0*a*((a-1.0)-(a+1.0)*c),a*((a+1.0)-(a-1.0)*c-beta),(a+1.0)+(a-1.0)*c+beta,-2.0*((a-1.0)+(a+1.0)*c),(a+1.0)+(a-1.0)*c-beta),
            FilterKind::HighShelf => (a*((a+1.0)+(a-1.0)*c+beta),-2.0*a*((a-1.0)+(a+1.0)*c),a*((a+1.0)+(a-1.0)*c-beta),(a+1.0)-(a-1.0)*c+beta,2.0*((a-1.0)-(a+1.0)*c),(a+1.0)-(a-1.0)*c-beta),
        };
        Self { b0:b0/a0,b1:b1/a0,b2:b2/a0,a1:a1/a0,a2:a2/a0 }
    }
}

/// Callback owns fixed-size filter state; updates are allocation-free.
pub struct Filter {
    rate: f32, version: u64, active: bool, preamp: f64,
    coef: [Biquad; MAX_FILTERS], on: [bool; MAX_FILTERS],
    z: [[[f64; 2]; 2]; MAX_FILTERS],
}
impl Filter {
    pub fn new(rate: u32) -> Self {
        Self { rate: rate.max(1) as f32, version: 0, active: false, preamp: 1.0,
            coef: [Biquad::default(); MAX_FILTERS], on: [false; MAX_FILTERS], z: [[[0.0; 2]; 2]; MAX_FILTERS] }
    }
    pub fn update(&mut self, shared: &Shared) {
        let v = shared.version.load(Ordering::SeqCst);
        if v == self.version || v % 2 != 0 { return; }
        let enabled = shared.enabled.load(Ordering::Relaxed);
        let parametric = shared.parametric.load(Ordering::Relaxed);
        let count = if parametric { (shared.count.load(Ordering::Relaxed) as usize).min(MAX_FILTERS) } else { BANDS.len() };
        let mut coef = [Biquad::default(); MAX_FILTERS];
        let mut on = [false; MAX_FILTERS];
        let mut peak = 0f32;
        let preamp = if parametric { f32::from_bits(shared.preamp_db.load(Ordering::Relaxed)) } else { 0.0 };
        for i in 0..count {
            let b = if parametric {
                let x = &shared.bands[i];
                Band { kind: FilterKind::from_code(x[0].load(Ordering::Relaxed)), hz:f32::from_bits(x[1].load(Ordering::Relaxed)), db:f32::from_bits(x[2].load(Ordering::Relaxed)), q:f32::from_bits(x[3].load(Ordering::Relaxed)), enabled:x[4].load(Ordering::Relaxed)!=0 }.clean()
            } else {
                Band { kind: FilterKind::Peak, hz:BANDS[i], db:f32::from_bits(shared.gains[i].load(Ordering::Relaxed)), q:Q, enabled:true }
            };
            let gain_filter = matches!(b.kind, FilterKind::Peak | FilterKind::LowShelf | FilterKind::HighShelf);
            if enabled && b.enabled && b.hz < self.rate*0.45 && (!gain_filter || b.db.abs()>0.05) {
                on[i] = true;
                coef[i] = Biquad::new(b, self.rate);
                if gain_filter { peak = if parametric { peak+b.db.max(0.0) } else { peak.max(b.db) }; }
            }
        }
        if shared.version.load(Ordering::SeqCst) != v { return; }
        self.version = v;
        for i in 0..MAX_FILTERS { if !on[i] || !self.on[i] { self.z[i] = [[0.0;2];2]; } }
        self.coef = coef; self.on = on;
        let attenuation = if enabled { preamp.min(-peak) } else { 0.0 };
        self.preamp = 10f64.powf(attenuation as f64/20.0);
        self.active = on.iter().any(|x| *x) || attenuation != 0.0;
    }
    pub fn is_active(&self) -> bool { self.active }
    #[inline]
    pub fn process(&mut self, sample: [f32;2]) -> [f32;2] {
        if !self.active { return sample; }
        let mut out = [sample[0] as f64*self.preamp,sample[1] as f64*self.preamp];
        for i in 0..MAX_FILTERS {
            if !self.on[i] { continue; }
            let c = self.coef[i];
            for (ch,x) in out.iter_mut().enumerate() {
                let z = &mut self.z[i][ch];
                let y = c.b0 * *x + z[0];
                z[0] = c.b1 * *x - c.a1*y + z[1];
                z[1] = c.b2 * *x - c.a2*y;
                *x = y;
            }
        }
        [out[0] as f32,out[1] as f32]
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tone_gain(eq: &Equalizer, f: f32) -> f32 {
        let rate = 44100.0;
        let shared = Shared::new(eq);
        let mut filter = Filter::new(rate as u32);
        filter.update(&shared);
        let n = 44100;
        let (mut inp, mut out) = (0f32, 0f32);
        for i in 0..n {
            let x = 0.25 * (2.0 * std::f32::consts::PI * f * i as f32 / rate).sin();
            let y = filter.process([x, x])[0];
            if i > n / 2 {
                inp += x * x;
                out += y * y;
            }
        }
        10.0 * (out / inp).log10()
    }

    #[test]
    fn bass_boost_lifts_lows_not_highs_with_headroom() {
        let mut gains = vec![0.0; 10];
        gains[1] = 6.0;
        let eq = Equalizer { enabled: true, gains, parametric: None };
        // 62 Hz: +6 dB boost, -6 dB preamp, so about level.
        assert!(tone_gain(&eq, 62.0).abs() < 0.8, "{}", tone_gain(&eq, 62.0));
        // 4 kHz: untouched by the band, only the preamp.
        assert!((tone_gain(&eq, 4000.0) + 6.0).abs() < 0.5);
    }

    #[test]
    fn disabled_or_flat_is_bit_exact() {
        let eq = Equalizer { enabled: false, gains: vec![9.0; 10], parametric: None };
        let mut f = Filter::new(48000);
        f.update(&Shared::new(&eq));
        assert_eq!(f.process([0.3, -0.2]), [0.3, -0.2]);
        let flat = Equalizer { enabled: true, gains: vec![0.0; 10], parametric: None };
        f.update(&Shared::new(&flat));
        assert_eq!(f.process([0.3, -0.2]), [0.3, -0.2]);
    }

    #[test]
    fn cut_lowers_the_band() {
        let mut gains = vec![0.0; 10];
        gains[5] = -9.0;
        let eq = Equalizer { enabled: true, gains, parametric: None };
        assert!((tone_gain(&eq, 1000.0) + 9.0).abs() < 0.8);
    }

    #[test]
    fn parametric_notch_and_peak_are_frequency_selective() {
        let band = Band { kind: FilterKind::Notch, hz: 1000.0, db: 0.0, q: 4.0, enabled: true };
        let eq = Equalizer { enabled:true, gains:vec![], parametric:Some(Parametric { bands:vec![band], preamp_db:0.0 }) };
        assert!(tone_gain(&eq, 1000.0) < -45.0);
        assert!(tone_gain(&eq, 4000.0).abs() < 0.5);
        let peak = Equalizer { parametric:Some(Parametric { bands:vec![Band {kind:FilterKind::Peak, db:-8.0, ..band}], preamp_db:0.0 }), ..eq };
        assert!((tone_gain(&peak, 1000.0)+8.0).abs() < 0.5);
    }
    #[test]
    fn clean_clamps_and_pads() {
        let eq = Equalizer { enabled: true, gains: vec![30.0, f32::NAN], parametric: None }.clean();
        assert_eq!(eq.gains.len(), 10);
        assert_eq!(eq.gains[0], 12.0);
        assert_eq!(eq.gains[1], 0.0);
    }
}
