//! Tagged ReplayGain only. No guessed loudness, no automatic modification of files.
use serde::{Deserialize, Serialize};
use symphonia::core::meta::{StandardTagKey, Tag};
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all="camelCase")]
pub enum Mode { #[default] Off, Track, Album }
impl Mode {
    pub fn from_code(v:u32)->Self {match v{1=>Self::Track,2=>Self::Album,_=>Self::Off}}
}
#[derive(Clone,Copy,Debug,Default,PartialEq,Serialize)]
#[serde(rename_all="camelCase")]
pub struct Tags {
    pub track_gain:Option<f32>,pub track_peak:Option<f32>,
    pub album_gain:Option<f32>,pub album_peak:Option<f32>,
}
fn value(s:&str, peak:bool)->Option<f32>{
    let s=s.trim();let lower=s.to_ascii_lowercase();
    let v=lower.strip_suffix("db").unwrap_or(&lower).trim().parse::<f32>().ok()?;
    if v.is_finite() && if peak {v>0.0 && v<=64.0} else {(-60.0..=30.0).contains(&v)} {Some(v)}else{None}
}
impl Tags {
    pub fn read(&mut self,tags:&[Tag]){
        for t in tags{
            let key=t.key.to_ascii_lowercase();
            let key=key.strip_prefix("txxx:").unwrap_or(&key);
            let slot=match t.std_key{
                Some(StandardTagKey::ReplayGainTrackGain)=>Some((&mut self.track_gain,false)),
                Some(StandardTagKey::ReplayGainTrackPeak)=>Some((&mut self.track_peak,true)),
                Some(StandardTagKey::ReplayGainAlbumGain)=>Some((&mut self.album_gain,false)),
                Some(StandardTagKey::ReplayGainAlbumPeak)=>Some((&mut self.album_peak,true)),
                _=>match key{
                    "replaygain_track_gain"=>Some((&mut self.track_gain,false)),
                    "replaygain_track_peak"=>Some((&mut self.track_peak,true)),
                    "replaygain_album_gain"=>Some((&mut self.album_gain,false)),
                    "replaygain_album_peak"=>Some((&mut self.album_peak,true)),_=>None}
            };
            if let Some((slot,peak))=slot{if let Some(v)=value(&t.value.to_string(),peak){*slot=Some(v);}}
        }
    }
    /// Album mode falls back to track tags when absent. Missing peak: never boost.
    /// This is a sample-peak guard before DSP, not a true-peak limiter.
    pub fn factor(self,mode:Mode)->f32{
        let (db,peak)=match mode{
            Mode::Off=>return 1.0,
            Mode::Track=>(self.track_gain,self.track_peak),
            Mode::Album if self.album_gain.is_some()=>(self.album_gain,self.album_peak),
            Mode::Album=>(self.track_gain,self.track_peak),
        };
        let Some(db)=db else{return 1.0;};
        let gain=10f32.powf(db/20.0);
        gain.min(peak.map_or(1.0,|p|1.0/p))
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn modes_and_peak_protection(){
        let t=Tags{track_gain:Some(6.0),track_peak:Some(0.8),album_gain:Some(-6.0),album_peak:Some(1.1)};
        assert_eq!(t.factor(Mode::Off),1.0);
        assert!((t.factor(Mode::Track)-1.25).abs()<0.0001);
        assert!((t.factor(Mode::Album)-0.501187).abs()<0.0001);
        let missing=Tags{track_gain:Some(6.0),..Default::default()};
        assert_eq!(missing.factor(Mode::Track),1.0);
        assert_eq!(missing.factor(Mode::Album),1.0);
    }
    #[test]fn parses_common_tags(){
        use symphonia::core::meta::Value;
        let mut t=Tags::default();
        t.read(&[Tag::new(None,"REPLAYGAIN_TRACK_GAIN",Value::String("-7.25 dB".into())),
            Tag::new(None,"replaygain_track_peak",Value::String("0.987".into()))]);
        assert_eq!(t.track_gain,Some(-7.25));assert_eq!(t.track_peak,Some(0.987));
        assert_eq!(value("NaN",false),None);assert_eq!(value("-1",true),None);
    }
}
