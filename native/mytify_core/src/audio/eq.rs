//! Graphic and parametric EQ, lock-free fixed-capacity callback, f64 biquads.
use serde::{Deserialize, Serialize};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
pub const BANDS: [f32; 10] = [31.0,62.0,125.0,250.0,500.0,1000.0,2000.0,4000.0,8000.0,16000.0];
pub const MAX_DB: f32 = 12.0;
pub const MAX_FILTERS: usize = 20;
#[derive(Clone, Copy, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum FilterKind { #[default] Peak, LowShelf, HighShelf, LowPass, HighPass, Notch }
impl FilterKind {
    fn from_code(n: u32) -> Self { match n { 1=>Self::LowShelf,2=>Self::HighShelf,3=>Self::LowPass,4=>Self::HighPass,5=>Self::Notch,_=>Self::Peak } }
    fn gain_filter(self) -> bool { matches!(self, Self::Peak | Self::LowShelf | Self::HighShelf) }
}
#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Band { pub enabled: bool, pub kind: FilterKind, pub hz: f32, pub db: f32, pub q: f32 }
impl Default for Band { fn default() -> Self { Self { enabled: false, kind: FilterKind::Peak, hz: 1000.0, db: 0.0, q: 1.0 } } }
fn finite(v: f32, lo: f32, hi: f32, fallback: f32) -> f32 { if v.is_finite() { v.clamp(lo,hi) } else { fallback } }
impl Band {
    fn clean(mut self) -> Self {
        self.hz = finite(self.hz,20.0,20000.0,1000.0);
        self.db = finite(self.db,-24.0,24.0,0.0);
        self.q = finite(self.q,0.1,18.0,1.0); self
    }
}
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Parametric { pub bands: Vec<Band>, pub preamp_db: f32 }
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Equalizer {
    pub enabled: bool,
    pub gains: Vec<f32>,
    #[serde(default)] pub parametric: Option<Parametric>,
}
impl Equalizer {
    pub fn clean(mut self) -> Self {
        self.gains.resize(BANDS.len(),0.0);
        for g in &mut self.gains { *g=finite(*g,-MAX_DB,MAX_DB,0.0); }
        if let Some(p) = &mut self.parametric {
            p.bands.truncate(MAX_FILTERS);
            p.bands.iter_mut().for_each(|f| *f=f.clean());
            p.preamp_db=finite(p.preamp_db,-60.0,0.0,0.0);
        }
        self
    }
}
struct AtomicBand { enabled: AtomicBool, kind: AtomicU32, f: AtomicU32, g: AtomicU32, q: AtomicU32 }
impl AtomicBand {
    fn new() -> Self { Self { enabled:AtomicBool::new(false),kind:AtomicU32::new(0),f:AtomicU32::new(1000f32.to_bits()),g:AtomicU32::new(0),q:AtomicU32::new(1f32.to_bits()) } }
    fn set(&self,b:Band) { self.enabled.store(b.enabled,Ordering::Relaxed); self.kind.store(b.kind as u32,Ordering::Relaxed);self.f.store(b.hz.to_bits(),Ordering::Relaxed);self.g.store(b.db.to_bits(),Ordering::Relaxed);self.q.store(b.q.to_bits(),Ordering::Relaxed); }
    fn get(&self)->Band { Band {enabled:self.enabled.load(Ordering::Relaxed),kind:FilterKind::from_code(self.kind.load(Ordering::Relaxed)),hz:f32::from_bits(self.f.load(Ordering::Relaxed)),db:f32::from_bits(self.g.load(Ordering::Relaxed)),q:f32::from_bits(self.q.load(Ordering::Relaxed))} }
}
pub struct Shared {
    enabled: AtomicBool, parametric: AtomicBool, preamp: AtomicU32, bands: [AtomicBand;MAX_FILTERS], version: AtomicU64,
}
impl Shared {
    pub fn new(eq:&Equalizer)->Self { let s=Self {enabled:AtomicBool::new(false),parametric:AtomicBool::new(false),preamp:AtomicU32::new(0),bands:std::array::from_fn(|_|AtomicBand::new()),version:AtomicU64::new(0)};s.set(eq);s }
    // Single control-thread writer; odd generation means publication in progress.
    pub fn set(&self,eq:&Equalizer) {
        let eq=eq.clone().clean();
        self.version.fetch_add(1,Ordering::AcqRel);
        self.enabled.store(eq.enabled,Ordering::Relaxed);self.parametric.store(eq.parametric.is_some(),Ordering::Relaxed);self.preamp.store(eq.parametric.as_ref().map_or(0.0,|p|p.preamp_db).to_bits(),Ordering::Relaxed);
        for (i,b) in self.bands.iter().enumerate() {
            b.set(if let Some(p)=&eq.parametric {p.bands.get(i).copied().unwrap_or_default()} else if i<BANDS.len() {Band {enabled:true,kind:FilterKind::Peak,hz:BANDS[i],db:eq.gains[i],q:1.41}} else {Band::default()});
        }
        self.version.fetch_add(1,Ordering::Release);
    }
}
#[derive(Clone,Copy,Default)]
struct Biquad {b0:f64,b1:f64,b2:f64,a1:f64,a2:f64}
impl Biquad {
    fn make(b:Band,rate:f64)->Self {
        let w=2.0*std::f64::consts::PI*b.hz as f64/rate;
        let (sin,cos)=w.sin_cos(); let q=b.q as f64;
        let a=10f64.powf(b.db as f64/40.0);
        let alpha=sin/(2.0*q);
        // Shelf Q is implemented as alpha = sin(w)/(2Q), like standard PEQ import.
        let beta=2.0*a.sqrt()*alpha;
        let (b0,b1,b2,a0,a1,a2)=match b.kind {
            FilterKind::Peak=>(1.0+alpha*a,-2.0*cos,1.0-alpha*a,1.0+alpha/a,-2.0*cos,1.0-alpha/a),
            FilterKind::LowPass=>((1.0-cos)/2.0,1.0-cos,(1.0-cos)/2.0,1.0+alpha,-2.0*cos,1.0-alpha),
            FilterKind::HighPass=>((1.0+cos)/2.0,-(1.0+cos),(1.0+cos)/2.0,1.0+alpha,-2.0*cos,1.0-alpha),
            FilterKind::Notch=>(1.0,-2.0*cos,1.0,1.0+alpha,-2.0*cos,1.0-alpha),
            FilterKind::LowShelf=>(a*((a+1.0)-(a-1.0)*cos+beta),2.0*a*((a-1.0)-(a+1.0)*cos),a*((a+1.0)-(a-1.0)*cos-beta),(a+1.0)+(a-1.0)*cos+beta,-2.0*((a-1.0)+(a+1.0)*cos),(a+1.0)+(a-1.0)*cos-beta),
            FilterKind::HighShelf=>(a*((a+1.0)+(a-1.0)*cos+beta),-2.0*a*((a-1.0)+(a+1.0)*cos),a*((a+1.0)+(a-1.0)*cos-beta),(a+1.0)-(a-1.0)*cos+beta,2.0*((a-1.0)-(a+1.0)*cos),(a+1.0)-(a-1.0)*cos-beta),
        };
        Self{b0:b0/a0,b1:b1/a0,b2:b2/a0,a1:a1/a0,a2:a2/a0}
    }
}
#[derive(Clone)]
struct FilterCore {rate:f64,version:u64,active:bool,preamp:f64,coef:[Biquad;MAX_FILTERS],on:[bool;MAX_FILTERS],z:[[[f64;2];2];MAX_FILTERS],bands:[Band;MAX_FILTERS]}
impl FilterCore {
    pub fn new(rate:u32)->Self {Self{rate:rate.max(1) as f64,version:0,active:false,preamp:1.0,coef:[Biquad::default();MAX_FILTERS],on:[false;MAX_FILTERS],z:[[[0.0;2];2];MAX_FILTERS],bands:[Band::default();MAX_FILTERS]}}
    pub fn update(&mut self,shared:&Shared) {
        let v=shared.version.load(Ordering::Acquire); if v==self.version || v%2!=0{return;}
        let enabled=shared.enabled.load(Ordering::Relaxed);
        let parametric=shared.parametric.load(Ordering::Relaxed);
        let preamp=f32::from_bits(shared.preamp.load(Ordering::Relaxed));
        let bands:[Band;MAX_FILTERS]=std::array::from_fn(|i|shared.bands[i].get());
        if shared.version.load(Ordering::Acquire)!=v{return;}
        self.version=v;
        let mut boost=0f32;let mut any=false;let mut upstream_changed=false;
        for (i,b) in bands.iter().copied().enumerate() {
            let on=enabled && b.enabled && (b.hz as f64)<self.rate*0.45 && (!b.kind.gain_filter() || b.db.abs()>0.05);
            if on { self.coef[i]=Biquad::make(b,self.rate); if b.kind.gain_filter(){boost=if parametric{boost+b.db.max(0.0)}else{boost.max(b.db)};} any=true; }
            if self.on[i]!=on || (on && self.bands[i]!=b) {upstream_changed=true;}
            if upstream_changed || !on {self.z[i]=[[0.0;2];2];}
            self.on[i]=on;
        }
        self.bands=bands;
        let db=if enabled && parametric {preamp.min(-boost)} else {-boost};
        let next_preamp=10f64.powf(db as f64/20.0);if self.preamp!=next_preamp {self.reset();} self.preamp=next_preamp;self.active=any || (enabled && parametric && db<0.0);
    }
    pub fn reset(&mut self) {self.z=[[[0.0;2];2];MAX_FILTERS];}
    fn same_response(&self,other:&Self)->bool {
        self.active==other.active && self.preamp==other.preamp && self.on==other.on &&
            (0..MAX_FILTERS).all(|i| !self.on[i] || self.bands[i]==other.bands[i])
    }
    #[inline] pub fn process(&mut self,sample:[f32;2])->[f32;2] {
        if !self.active{return sample;}
        let mut out=[sample[0] as f64*self.preamp,sample[1] as f64*self.preamp];
        for i in 0..MAX_FILTERS {if !self.on[i]{continue;}let c=self.coef[i];for (ch,x) in out.iter_mut().enumerate(){let z=&mut self.z[i][ch];let y=c.b0**x+z[0];z[0]=c.b1**x-c.a1*y+z[1];z[1]=c.b2**x-c.a2*y;*x=y;}}
        [out[0] as f32,out[1] as f32]
    }
}
/// Two independent stable cascades; never interpolate IIR coefficients.
/// A new edit waits until the current 30 ms transition finishes.
pub struct Filter { current:FilterCore, previous:Option<FilterCore>, frames:u32, total:u32 }
impl Filter {
    pub fn new(rate:u32)->Self {
        Self{current:FilterCore::new(rate),previous:None,frames:0,total:(rate.saturating_mul(30)/1000).max(1)}
    }
    pub fn update(&mut self,shared:&Shared){
        if self.previous.is_some() || self.current.version==shared.version.load(Ordering::Acquire){return;}
        let old=self.current.clone();
        self.current.update(shared);
        if old.version!=0 && old.version!=self.current.version && !old.same_response(&self.current){
            self.previous=Some(old);self.frames=0;
        }
    }
    pub fn reset(&mut self){self.previous=None;self.frames=0;self.current.reset();}
    pub fn is_active(&self)->bool {self.current.active || self.previous.is_some()}
    #[inline] pub fn process(&mut self,x:[f32;2])->[f32;2]{
        let y=self.current.process(x);
        let Some(old)=self.previous.as_mut() else {return y;};
        let z=old.process(x);
        let m=self.frames as f64/self.total as f64;
        let result=std::array::from_fn(|i|(z[i] as f64*(1.0-m)+y[i] as f64*m) as f32);
        self.frames+=1;
        if self.frames>=self.total{self.previous=None;}
        result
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
        let eq = Equalizer { enabled: true, gains, parametric: None, ..Default::default() };
        // 62 Hz: +6 dB boost, -6 dB preamp, so about level.
        assert!(tone_gain(&eq, 62.0).abs() < 0.8, "{}", tone_gain(&eq, 62.0));
        // 4 kHz: untouched by the band, only the preamp.
        assert!((tone_gain(&eq, 4000.0) + 6.0).abs() < 0.5);
    }

    #[test]
    fn disabled_or_flat_is_bit_exact() {
        let eq = Equalizer { enabled: false, gains: vec![9.0; 10], parametric: None, ..Default::default() };
        let mut f = Filter::new(48000);
        f.update(&Shared::new(&eq));
        assert_eq!(f.process([0.3, -0.2]), [0.3, -0.2]);
        let flat = Equalizer { enabled: true, gains: vec![0.0; 10], parametric: None, ..Default::default() };
        f.update(&Shared::new(&flat));
        assert_eq!(f.process([0.3, -0.2]), [0.3, -0.2]);
    }

    #[test]
    fn cut_lowers_the_band() {
        let mut gains = vec![0.0; 10];
        gains[5] = -9.0;
        let eq = Equalizer { enabled: true, gains, parametric: None, ..Default::default() };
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
    fn parametric_peak_cut_and_pass_filters() {
        let mut e=Equalizer {enabled:true,parametric:Some(Parametric { bands:vec![Band {enabled:true,hz:1000.0,db:-9.0,q:2.0,..Default::default()}],preamp_db:0.0 }),..Default::default()};
        assert!((tone_gain(&e,1000.0)+9.0).abs()<0.5);
        let b=&mut e.parametric.as_mut().unwrap().bands[0];
        b.kind=FilterKind::LowPass;b.db=0.0;b.q=0.707;
        assert!(tone_gain(&e,5000.0)< -20.0);
        assert!(tone_gain(&e,100.0).abs()<0.2);
        e.enabled=false;assert!(tone_gain(&e,1000.0).abs()<0.01);
    }
    #[test]
    fn live_eq_switch_fades_and_restores_exact_bypass(){
        let e=Equalizer{enabled:true,gains:vec![0.0;10],parametric:Some(Parametric{bands:vec![],preamp_db:-12.0})};
        let s=Shared::new(&Equalizer::default());
        let mut f=Filter::new(48000);
        f.update(&s);
        s.set(&e);f.update(&s);
        let x=[0.5,-0.5];
        assert_eq!(f.process(x),x);
        let mut last=0.5;
        for _ in 0..1440{let y=f.process(x)[0];assert!((last-y).abs()<0.001);last=y;}
        assert!((f.process(x)[0]-0.1255943).abs()<0.0001);
        s.set(&Equalizer::default());f.update(&s);
        assert!(f.is_active());
        for _ in 0..1440{f.process(x);}
        assert!(!f.is_active());assert_eq!(f.process(x),x);
    }
    #[test]
    fn clean_clamps_and_pads() {
        let eq = Equalizer { enabled: true, gains: vec![30.0, f32::NAN], parametric: None, ..Default::default() }.clean();
        assert_eq!(eq.gains.len(), 10);
        assert_eq!(eq.gains[0], 12.0);
        assert_eq!(eq.gains[1], 0.0);
    }
}
