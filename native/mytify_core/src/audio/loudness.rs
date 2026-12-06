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
    #[serde(default)] pub true_peak:Option<f32>,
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
    fn filter(&mut self,x:f64)->f64 {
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
            self.peak=self.peak.max(sample.abs() as f32);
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
        integrated(&self.blocks,native_peak.max(self.peak))
    }
}
fn integrated(blocks:&[f64],peak:f32)->Result<Measurement>{
        fn mean_above(blocks:&[f64],threshold:f64)->Option<f64>{
            let (mut sum,mut count)=(0.0,0usize);
            for &e in blocks {if e>threshold {sum+=e;count+=1;}}
            if count==0{None}else{Some(sum/count as f64)}
        }
        let absolute=10f64.powf((-70.0+0.691)/10.0);
        let initial=mean_above(blocks,absolute).context("No complete audible 400 ms block")?;
        let gated=mean_above(blocks,absolute.max(initial/10.0)).context("No gated loudness")?;
        let lufs=-0.691+10.0*gated.log10();
        if !lufs.is_finite() || !peak.is_finite() || peak<=0.0 {bail!("Invalid loudness measurement");}
        Ok(Measurement{lufs,sample_peak:peak,gain_db:(TARGET-lufs).clamp(-60.0,30.0) as f32,true_peak:None})
}
struct PeakReader { inner:NativeSource,peak:f32,true_peak:super::true_peak::TruePeak }
impl StereoInput for PeakReader {
    fn next_input(&mut self)->Result<Option<Stereo>> {
        let frame=self.inner.next()?;
        if let Some(f)=frame {self.peak=self.peak.max(f[0].abs() as f32).max(f[1].abs() as f32);self.true_peak.push(f);}
        Ok(frame)
    }
}
fn measure_blocks(path:&Path,cancel:&std::sync::atomic::AtomicBool)->Result<(Meter,f32,f32)>{
    let source=NativeSource::open(path,0)?;
    let rate=source.info.sample_rate;let channels=source.info.channels;
    let input=PeakReader{inner:source,peak:0.0,true_peak:super::true_peak::TruePeak::new(channels)};
    let mut converter=Converter::new(input,rate,RATE)?;
    let mut meter=Meter::new(channels);
    let mut frames=0u64;
    while let Some(frame)=converter.next()? {
        frames+=1;
        if frames%4096==0 && cancel.load(std::sync::atomic::Ordering::Relaxed){bail!("Analysis cancelled");}
        if frames>RATE as u64*3600*12 {bail!("Track exceeds 12 hour analysis limit");}
        meter.push(frame);
    }
    Ok((meter,converter.input.peak,converter.input.true_peak.finish()))
}
pub fn measure(path:&Path)->Result<Measurement>{
    let (meter,peak,tp)=measure_blocks(path,&std::sync::atomic::AtomicBool::new(false))?;
    let mut m=meter.finish(peak)?;m.true_peak=Some(tp.max(m.sample_peak));Ok(m)
}
/// Pool individual 400 ms block energies, then apply one global relative gate.
/// Independent track boundaries are not joined into artificial windows.
pub fn measure_album(paths:&[(String,PathBuf)], cancel:&std::sync::atomic::AtomicBool,mut progress:impl FnMut(usize))->Result<(Measurement,Vec<(String,Measurement)>)>{
    let mut blocks=Vec::new();let mut peak=0f32;let mut true_peak=0f32;let mut tracks=Vec::new();
    for (i,(id,path)) in paths.iter().enumerate(){
        anyhow::ensure!(!cancel.load(std::sync::atomic::Ordering::Relaxed),"Analysis cancelled");
        let (meter,native_peak,tp)=measure_blocks(path,cancel).with_context(||format!("Track {} of {}",i+1,paths.len()))?;
        if let Ok(mut m)=meter.finish(native_peak){m.true_peak=Some(tp.max(m.sample_peak));tracks.push((id.clone(),m));}
        true_peak=true_peak.max(tp);
        peak=peak.max(native_peak).max(meter.peak);
        anyhow::ensure!(blocks.len()+meter.blocks.len()<=432000,"Album exceeds analysis limit");
        blocks.extend(meter.blocks);progress(i+1);
    }
    let mut album=integrated(&blocks,peak)?;album.true_peak=Some(true_peak.max(peak));Ok((album,tracks))
}
fn cache_path(root:&Path,id:&str)->Option<PathBuf>{
    if id.len()!=64 || !id.bytes().all(|b|b.is_ascii_hexdigit()){return None;}
    Some(root.join("loudness-v1").join(format!("{id}.json")))
}
pub fn cached(root:&Path,id:&str)->Option<Measurement>{
    let m:Measurement=serde_json::from_slice(&std::fs::read(cache_path(root,id)?).ok()?).ok()?;
    if m.lufs.is_finite() && m.sample_peak.is_finite() && m.sample_peak>0.0 && m.sample_peak<=64.0 && m.true_peak.is_none_or(|p|p.is_finite() && p>=m.sample_peak && p<=64.0) && m.gain_db.is_finite() && (-60.0..=30.0).contains(&m.gain_db){Some(m)}else{None}
}
pub fn store(root:&Path,id:&str,m:Measurement)->Result<()>{
    let path=cache_path(root,id).context("Invalid track id")?;
    std::fs::create_dir_all(path.parent().unwrap())?;
    if cached(root,id).is_some_and(|old|old.true_peak.is_some() || m.true_peak.is_none()){return Ok(());}
    let temp=path.with_extension("tmp");
    std::fs::write(&temp,serde_json::to_vec(&m)?)?;
    if path.exists(){std::fs::remove_file(&path)?;}
    std::fs::rename(temp,path)?;
    Ok(())
}
#[derive(Serialize,Deserialize)]
struct AlbumMeasurement { members:Vec<String>, measurement:Measurement }
fn album_path(root:&Path,id:&str)->Option<PathBuf>{
    cache_path(root,id).map(|p|p.with_extension("album.json"))
}
pub fn cached_album(root:&Path,id:&str)->Option<Measurement>{
    let a:AlbumMeasurement=serde_json::from_slice(&std::fs::read(album_path(root,id)?).ok()?).ok()?;
    if !a.members.iter().any(|m|m==id){return None;}
    let m=a.measurement;
    if m.lufs.is_finite() && m.sample_peak.is_finite() && m.sample_peak>0.0 && m.sample_peak<=64.0 && m.true_peak.is_none_or(|p|p.is_finite() && p>=m.sample_peak && p<=64.0) && m.gain_db.is_finite() && (-60.0..=30.0).contains(&m.gain_db){Some(m)}else{None}
}
pub fn store_album(root:&Path,ids:&[String],m:Measurement)->Result<()>{
    let data=serde_json::to_vec(&AlbumMeasurement{members:ids.to_vec(),measurement:m})?;
    std::fs::create_dir_all(root.join("loudness-v1"))?;
    for id in ids{
        let p=album_path(root,id).context("Invalid track id")?;
        let temp=p.with_extension("album.tmp");std::fs::write(&temp,&data)?;
        if p.exists(){std::fs::remove_file(&p)?;}std::fs::rename(temp,p)?;
    }
    Ok(())
}
pub fn supplement_album(tags:&mut super::replaygain::Tags,m:Measurement){
    if tags.album_gain.is_none(){tags.album_gain=Some(m.gain_db);tags.album_peak=Some(m.true_peak.unwrap_or(m.sample_peak));}
}
pub fn supplement(tags:&mut super::replaygain::Tags,m:Measurement){
    if tags.track_gain.is_none(){tags.track_gain=Some(m.gain_db);tags.track_peak=Some(m.true_peak.unwrap_or(m.sample_peak));}
}
#[cfg(test)]
mod tests{
    use super::*;
    fn tone(amplitude:f32,channels:usize,silent_seconds:usize)->Measurement{
        let mut m=Meter::new(channels);
        for i in 0..RATE as usize*3 {
            let x=amplitude*(2.0*std::f32::consts::PI*997.0*i as f32/RATE as f32).sin();
            m.push([x as f64,x as f64]);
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
    #[test]fn ffmpeg_reference_997hz_mono_stereo(){
        for channels in [1,2]{
            let mut m=Meter::new(channels);
            for i in 0..RATE*3{
                let t=i as f64/RATE as f64;
                let fade=(t.min(3.0-t)*100.0).clamp(0.0,1.0);
                let x=0.1*fade*(std::f64::consts::TAU*997.0*t).sin();
                m.push([x,x]);
            }
            let measured=m.finish(0.1).unwrap();
            let reference=if channels==1{-23.0}else{-20.0};
            assert!((measured.lufs-reference).abs()<=0.15,"{} vs {reference}",measured.lufs);
        }
    }
    #[test]fn pooled_album_gate_is_not_mean_of_track_lufs(){
        let equal=integrated(&[0.1,0.1,0.001,0.001],0.8).unwrap();
        let loud=integrated(&[0.1,0.1],0.8).unwrap();
        assert!((equal.lufs-loud.lufs).abs()<0.0001);
        let longer=integrated(&[0.1,0.1,0.05,0.05,0.05,0.05],0.9).unwrap();
        assert!(longer.lufs<loud.lufs);assert_eq!(longer.sample_peak,0.9);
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
