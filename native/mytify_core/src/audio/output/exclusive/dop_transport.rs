//! Engineering-only DoP transport. No ordinary device discovery or player
//! command can activate it. Test with a known DoP DAC and externally muted
//! amplifier; WASAPI's PCM-format support is not proof of DoP decoding.
use super::{client, Com, Format};
use crate::audio::dop::{Container, Dsf, Packer};
use anyhow::{anyhow, ensure, bail, Result};
use std::{
    fs::File,
    path::PathBuf,
    sync::{atomic::{AtomicBool,AtomicU64,Ordering},Arc,mpsc,Mutex},
    thread::{self,JoinHandle},
    time::{Duration,Instant},
};
use windows::Win32::Media::Audio::{IAudioClient,IAudioRenderClient,AUDCLNT_SHAREMODE_EXCLUSIVE};

#[derive(Clone,Copy,Debug,PartialEq,Eq)]
pub struct Carrier { pub rate:u32, pub container:Container }
impl Carrier {
    fn format(self)->Format{
        Format{rate:self.rate,bits:24,container:match self.container{Container::Packed24=>24,Container::LeftAligned32=>32}}
    }
    fn valid(self)->bool{matches!(self.rate,176_400|352_800)}
}
fn check_format(audio:&IAudioClient,carrier:Carrier)->bool{
    if !carrier.valid(){return false}
    let wave=carrier.format().wave();
    unsafe{audio.IsFormatSupported(AUDCLNT_SHAREMODE_EXCLUSIVE,std::ptr::addr_of!(wave.Format),None).0==0}
}

/// Silent capability probe. No automatic fallback to another rate or endpoint.
pub fn probe(endpoint:String,rate:u32)->Result<Vec<Carrier>>{
    ensure!(!endpoint.is_empty() && !endpoint.contains('\0'),"Explicit WASAPI endpoint required");
    ensure!(matches!(rate,176_400|352_800),"Unsupported DoP carrier rate");
    thread::spawn(move||{
        let _com=Com::enter()?;
        let audio=client(&endpoint)?;
        Ok([Container::Packed24,Container::LeftAligned32].into_iter()
            .map(|container|Carrier{rate,container})
            .filter(|f|check_format(&audio,*f)).collect())
    }).join().map_err(|_|anyhow!("DoP format probe interrupted"))?
}

/// Per-session approval, bound to the exact endpoint and carrier. No saved
/// preferences, automatic device selection, or implicit fallback.
pub struct TestApproval {
    pub endpoint:String,
    pub carrier:Carrier,
    pub dac_support_confirmed:bool,
    pub external_mute_confirmed:bool,
}
impl TestApproval {
    fn validate(&self)->Result<()>{
        ensure!(!self.endpoint.is_empty() && !self.endpoint.contains('\0') && self.carrier.valid(),"Invalid DoP endpoint/carrier");
        ensure!(self.dac_support_confirmed && self.external_mute_confirmed,"Confirm DoP compatibility and externally mute the amplifier before testing");
        Ok(())
    }
}
#[derive(Default)]
pub struct Status {
    pub played_frames:AtomicU64,
    pub finished:AtomicBool,
    pub error:Mutex<Option<String>>,
}
pub struct Transport {
    stop:Arc<AtomicBool>,
    worker:Option<JoinHandle<()>>,
    pub status:Arc<Status>,
}
impl Drop for Transport{
    fn drop(&mut self){
        self.stop.store(true,Ordering::Release);
        if let Some(worker)=self.worker.take(){let _=worker.join();}
    }
}
/// Isolated, explicit one-file engineering session, not a queue player.
pub fn open(path:PathBuf,approval:TestApproval,start_frame:u64)->Result<Transport>{
    approval.validate()?;
    let stop=Arc::new(AtomicBool::new(false));let cancelled=stop.clone();
    let status=Arc::new(Status::default());let snapshot=status.clone();
    let(tx,rx)=mpsc::sync_channel::<Result<()>>(1);
    let worker=thread::Builder::new().name("mytify-dop-test".into()).spawn(move||{
        let mut started=false;
        let result=run(path,approval,start_frame,&cancelled,&snapshot,||{
            started=true;let _=tx.send(Ok(()));
        });
        if let Err(e)=result {
            if started{*snapshot.error.lock().unwrap()=Some(e.to_string());}
            else{let _=tx.send(Err(e));}
        }
        snapshot.finished.store(true,Ordering::Release);
    })?;
    match rx.recv(){
        Ok(Ok(()))=>Ok(Transport{stop,worker:Some(worker),status}),
        result=>{stop.store(true,Ordering::Release);let _=worker.join();
            match result{Ok(Err(e))=>Err(e),_=>Err(anyhow!("DoP initialization interrupted"))}}
    }
}
fn run(path:PathBuf,approval:TestApproval,start_frame:u64,stop:&AtomicBool,status:&Status,ready:impl FnOnce())->Result<()>{
    approval.validate()?;
    // Open and validate before touching hardware.
    let mut source=Dsf::open(File::open(path)?)?;
    let carrier=approval.carrier;
    ensure!(source.info.carrier_rate()==carrier.rate,"DSF rate does not match approved DoP carrier");
    source.seek_frame(start_frame)?;
    ensure!(start_frame<source.info.frames(),"No remaining DSD frames");
    status.played_frames.store(start_frame,Ordering::Release);
    let _com=Com::enter()?;
    let audio=client(&approval.endpoint)?;
    ensure!(check_format(&audio,carrier),"Exact exclusive DoP carrier format rejected");
    let wave=carrier.format().wave();
    let width=carrier.container.frame_bytes();
    unsafe{
        audio.Initialize(AUDCLNT_SHAREMODE_EXCLUSIVE,0,1_000_000,0,std::ptr::addr_of!(wave.Format),None)?;
        let frames=audio.GetBufferSize()?;
        ensure!(frames>0 && frames<=carrier.rate,"Invalid DoP endpoint buffer size");
        let render:IAudioRenderClient=audio.GetService()?;
        let mut scratch=vec![0u8;frames as usize*width];
        let mut packer=Packer::new();
        // Keep marker phase continuous through idle and music. Do not use
        // AUDCLNT_BUFFERFLAGS_SILENT or zero PCM, which destroys DoP framing.
        packer.idle(carrier.container,&mut scratch)?;
        let ptr=render.GetBuffer(frames)?;
        std::ptr::copy_nonoverlapping(scratch.as_ptr(),ptr,scratch.len());
        render.ReleaseBuffer(frames,0)?;
        audio.Start()?;
        ready();
        let result=(||->Result<()>{
            let mut submitted=u64::from(frames);
            let prime=u64::from(frames);
            let mut music=0u64;
            let mut tail=u64::from(carrier.rate)/10;
            let mut last_padding=frames;
            let mut last_progress=Instant::now();
            let mut draining=false;
            while !stop.load(Ordering::Acquire){
                let padding=audio.GetCurrentPadding()?;
                ensure!(padding<=frames,"Invalid DoP padding");
                let played=submitted.saturating_sub(u64::from(padding)).saturating_sub(prime).min(music);
                status.played_frames.store(start_frame+played,Ordering::Release);
                if padding!=last_padding{last_padding=padding;last_progress=Instant::now();}
                if draining && padding==0{return Ok(())}
                if !draining && padding==0{bail!("DoP buffer underrun; stopped instead of sending PCM fallback")}
                ensure!(last_progress.elapsed()<Duration::from_secs(3),"DoP hardware clock stalled");
                if !draining {
                    let free=frames-padding;
                    if free>0 {
                        let data=&mut scratch[..free as usize*width];
                        // Complete source I/O before acquiring the hardware buffer.
                        let n=source.read_dop(&mut packer,carrier.container,data)?;
                        let idle=(u64::from(free)-n as u64).min(tail) as usize;
                        packer.idle(carrier.container,&mut data[n*width..(n+idle)*width])?;
                        let count=n+idle;
                        if count>0 {
                            ensure!(!stop.load(Ordering::Acquire),"DoP cancelled");
                            let ptr=render.GetBuffer(count as u32)?;
                            std::ptr::copy_nonoverlapping(data.as_ptr(),ptr,count*width);
                            render.ReleaseBuffer(count as u32,0)?;
                            submitted+=count as u64;music+=n as u64;tail-=idle as u64;
                            last_progress=Instant::now();
                        }
                        if source.position()==source.info.frames() && tail==0{draining=true;}
                    }
                }
                thread::sleep(Duration::from_millis(3));
            }
            Ok(())
        })();
        let stop_result=audio.Stop();
        result?;
        stop_result?;
        Ok(())
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn requires_explicit_approval(){
        let mut a=TestApproval{endpoint:"test-dac".into(),carrier:Carrier{rate:176_400,container:Container::Packed24},dac_support_confirmed:false,external_mute_confirmed:false};
        assert!(a.validate().is_err());
        a.dac_support_confirmed=true;assert!(a.validate().is_err());
        a.external_mute_confirmed=true;assert!(a.validate().is_ok());
        a.carrier.rate=192_000;assert!(a.validate().is_err());
    }
    #[test]fn exact_carrier_formats(){
        for rate in [176_400,352_800]{
            let c=Carrier{rate,container:Container::LeftAligned32};
            let f=c.format();
            assert_eq!((f.rate,f.bits,f.container),(rate,24,32));
            let f=Carrier{rate,container:Container::Packed24}.format();
            assert_eq!((f.rate,f.bits,f.container),(rate,24,24));
        }
    }
}
