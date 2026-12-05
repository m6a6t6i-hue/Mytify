//! Offline mono/stereo integrated loudness (BS.1770 K weighting and gates).
//! Measurement at 48 kHz, with sample peak from the original decoded stream.
//! Not a certified R128 or true-peak meter.
use super::decoder::{Converter, NativeSource, Stereo, StereoInput};
use anyhow::{bail, Context, Result};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};

const RATE:u32=48000;
const HOP:usize=4800;
const TARGET:f64=-18.0; // ReplayGain 2.0-style music playback target; not broadcast -23 LUFS.
#[derive(Clone,Copy,Debug,Serialize,Deserialize)]
#[serde(rename_all="camelCase")]
pub struct Measurement {
    pub lufs:f64,
    pub sample_peak:f32,
    pub gain_db:f32,
}
#[derive(Clone,Copy,Default)]
struct Biquad { z1:f64,z2:f64 }
impl Biquad {
    fn run(&mut self,x:f64,b:[f64;3],a:[f64;2])->f64 {
        let y=b[0]*x+self.z1;
        self.z1=b[1]*x-a[0]*y+self.z2;
        self.z2=b[2]*x-a[1]*y;
        y
    }
}
#[derive(Default)]
struct Channel { shelf:Biquad, highpass:Biquad }
impl Channel {
    fn filter(&mut self,x:f32)->f64 {
        let y=self.shelf.run(x as f64,[1.53512485958697,-2.69169618940638,1.19839281085285],[-1.69065929318241,0.73248077421585]);
        self.highpass.run(y,[1.0,-2.0,1.0],[-1.99004745483398,0.99007225036621])
    }
}
struct Meter {
    channels:usize,
    filter:[Channel;2],
    energy:f64,
    count:usize,
    hops:[f64;4],
    hop_count:usize,
    blocks:Vec<f64>,
    peak:f32,
}
impl Meter {
    fn new(channels:usize)->Self {Self{channels,filter:Default::default(),energy:0.0,count:0,hops:[0.0;4],hop_count:0,blocks:vec![],peak:0.0}}
    fn push(&mut self,frame:Stereo){
        for (i,&sample) in frame.iter().take(self.channels).enumerate(){
            let y=self.filter[i].filter(sample);
            self.energy+=y*y;
            self.peak=self.peak.max(sample.abs());
        }
        self.count+=1;
        if self.count==HOP {
            self.hops[self.hop_count%4]=self.energy/HOP as f64;
            self.hop_count+=1;
            if self.hop_count>=4 {self.blocks.push(self.hops.iter().sum::<f64>()/4.0);}
            self.energy=0.0;self.count=0;
        }
    }
    fn finish(&self,native_peak:f32)->Result<Measurement>{
        fn mean_above(blocks:&[f64],threshold:f64)->Option<f64>{
            let (mut sum,mut count)=(0.0,0usize);
            for &e in blocks {if e>threshold {sum+=e;count+=1;}}
            if count==0{None}else{Some(sum/count as f64)}
        }
        let absolute=10f64.powf((-70.0+0.691)/10.0);
        let initial=mean_above(&self.blocks,absolute).context("No complete audible 400 ms block")?;
        let gated=mean_above(&self.blocks,absolute.max(initial/10.0)).context("No gated loudness")?;
        let lufs=-0.691+10.0*gated.log10();
        let peak=native_peak.max(self.peak);
        if !lufs.is_finite() || !peak.is_finite() || peak<=0.0 {bail!("Invalid loudness measurement");}
        Ok(Measurement{lufs,sample_peak:peak,gain_db:(TARGET-lufs).clamp(-60.0,30.0) as f32})
    }
}
struct PeakReader { inner:NativeSource,peak:f32 }
impl StereoInput for PeakReader {
    fn next_input(&mut self)->Result<Option<Stereo>> {
        let frame=self.inner.next()?;
        if let Some(f)=frame {self.peak=self.peak.max(f[0].abs()).max(f[1].abs());}
        Ok(frame)
    }
}
pub fn measure(path:&Path)->Result<Measurement>{
    let source=NativeSource::open(path,0)?;
    let rate=source.info.sample_rate;let channels=source.info.channels;
    let input=PeakReader{inner:source,peak:0.0};
    let mut converter=Converter::new(input,rate,RATE)?;
    let mut meter=Meter::new(channels);
    let mut frames=0u64;
    while let Some(frame)=converter.next()? {
        frames+=1;
        if frames>RATE as u64*3600*12 {bail!("Track exceeds 12 hour analysis limit");}
        meter.push(frame);
    }
    meter.finish(converter.input.peak)
}
fn cache_path(root:&Path,id:&str)->Option<PathBuf>{
    if id.len()!=64 || !id.bytes().all(|b|b.is_ascii_hexdigit()){return None;}
    Some(root.join("loudness-v1").join(format!("{id}.json")))
}
pub fn cached(root:&Path,id:&str)->Option<Measurement>{
    let m:Measurement=serde_json::from_slice(&std::fs::read(cache_path(root,id)?).ok()?).ok()?;
    if m.lufs.is_finite() && m.sample_peak.is_finite() && m.sample_peak>0.0 && m.sample_peak<=64.0 && m.gain_db.is_finite() && (-60.0..=30.0).contains(&m.gain_db){Some(m)}else{None}
}
pub fn store(root:&Path,id:&str,m:Measurement)->Result<()>{
    let path=cache_path(root,id).context("Invalid track id")?;
    std::fs::create_dir_all(path.parent().unwrap())?;
    if cached(root,id).is_some(){return Ok(());}
    let temp=path.with_extension("tmp");
    std::fs::write(&temp,serde_json::to_vec(&m)?)?;
    if path.exists(){std::fs::remove_file(&path)?;}
    std::fs::rename(temp,path)?;
    Ok(())
}
pub fn supplement(tags:&mut super::replaygain::Tags,m:Measurement){
    if tags.track_gain.is_none(){tags.track_gain=Some(m.gain_db);tags.track_peak=Some(m.sample_peak);}
}
#[cfg(test)]
mod tests{
    use super::*;
    fn tone(amplitude:f32,channels:usize,silent_seconds:usize)->Measurement{
        let mut m=Meter::new(channels);
        for i in 0..RATE as usize*3 {
            let x=amplitude*(2.0*std::f32::consts::PI*997.0*i as f32/RATE as f32).sin();
            m.push([x,x]);
        }
        for _ in 0..RATE as usize*silent_seconds{m.push([0.0,0.0]);}
        m.finish(amplitude).unwrap()
    }
    #[test]fn calibration_and_channel_weights(){
        let mono=tone(1.0,1,0);let stereo=tone(1.0,2,0);
        assert!((mono.lufs+3.01).abs()<0.15,"{}",mono.lufs);
        assert!((stereo.lufs-mono.lufs-3.0103).abs()<0.02);
        assert!((tone(0.5,1,0).lufs-mono.lufs+6.0206).abs()<0.02);
        assert!((tone(1.0,1,15).lufs-mono.lufs).abs()<0.5);
    }
    #[test]fn silence_and_too_short_do_not_create_gain(){
        let mut m=Meter::new(2);
        for _ in 0..RATE {m.push([0.0,0.0]);}
        assert!(m.finish(0.0).is_err());
        let mut short=Meter::new(1);short.push([1.0,1.0]);assert!(short.finish(1.0).is_err());
    }
    #[test]fn stored_tags_never_overwrite_existing_gain(){
        let m=tone(0.1,2,0);
        let mut tags=super::super::replaygain::Tags{track_gain:Some(-7.0),..Default::default()};
        supplement(&mut tags,m);
        assert_eq!(tags.track_gain,Some(-7.0));
    }
}
