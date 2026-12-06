//! Offline 4x intersample peak estimate, native-rate 16-tap Hann-windowed sinc.
//! Not a certified BS.1770 meter; no live limiter or playback DSP.
const N:usize=16;
pub struct TruePeak { channels:usize, ring:[[f64;N];2], next:usize, weights:[[f64;N];3], peak:f64, finished:bool }
impl TruePeak {
    pub fn new(channels:usize)->Self {
        let weights=std::array::from_fn(|p|{
            let frac=(p+1) as f64/4.0;
            let mut w:[f64;N]=std::array::from_fn(|i|{
                let d=i as f64-7.0-frac;
                let x=std::f64::consts::PI*d;
                if d.abs()>=8.0 {0.0} else {(x.sin()/x)*(0.5+0.5*(x/8.0).cos())}
            });
            let sum=w.iter().sum::<f64>();for v in &mut w{*v/=sum;}w
        });
        Self{channels:channels.clamp(1,2),ring:[[0.0;N];2],next:0,weights,peak:0.0,finished:false}
    }
    pub fn push(&mut self,frame:[f64;2]){
        debug_assert!(!self.finished);
        for (ch,&s) in frame.iter().take(self.channels).enumerate(){
            let x=s as f64;self.peak=self.peak.max(x.abs());self.ring[ch][self.next]=x;
        }
        self.next=(self.next+1)%N;
        for ch in 0..self.channels{
            for w in &self.weights{
                let mut y=0.0;
                for (i,&v) in w.iter().enumerate(){y+=v*self.ring[ch][(self.next+i)%N];}
                self.peak=self.peak.max(y.abs());
            }
        }
    }
    pub fn finish(&mut self)->f32{
        if !self.finished{for _ in 0..8{self.push([0.0;2]);}self.finished=true;}
        self.peak as f32
    }
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn phase_shifted_quarter_rate_tone(){
        let mut m=TruePeak::new(2);
        for i in 0..4800{
            let s=(std::f64::consts::FRAC_PI_2*i as f64+std::f64::consts::FRAC_PI_4).sin();
            m.push([0.1,s]);
        }
        let p=m.finish();assert!((0.99..1.12).contains(&p),"{p}");assert_eq!(p,m.finish());
    }
    #[test]fn ffmpeg_reference_faded_tones(){
        for rate in [44100,48000,96000]{
            for (relative,phase,reference) in [(0.25,std::f64::consts::FRAC_PI_4,-1.9),(0.4,0.37,if rate==96000{-2.0}else{-1.9}),(0.49,0.37,-1.9)]{
                let mut m=TruePeak::new(2);
                for i in 0..rate*3{
                    let t=i as f64/rate as f64;
                    let fade=(t.min(3.0-t)*100.0).clamp(0.0,1.0);
                    let x=0.8*fade*(std::f64::consts::TAU*relative*i as f64+phase).sin();
                    m.push([x,x]);
                }
                let db=20.0*(m.finish() as f64).log10();
                assert!((db-reference).abs()<0.2,"{rate} {relative}: {db} vs {reference}");
            }
        }
    }
    #[test]fn silence_and_single_sample(){
        let mut m=TruePeak::new(1);m.push([0.0,1.0]);assert_eq!(m.finish(),0.0);
        let mut m=TruePeak::new(1);m.push([-0.8,0.0]);assert!(m.finish()>=0.8);
    }
}
