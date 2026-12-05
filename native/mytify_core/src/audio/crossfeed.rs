//! Conservative stereo headphone crossfeed: low-pass opposite channel, normalized mix.
pub struct Crossfeed { a:f64, state:[f64;2], mix:f64, target:f64, step:f64 }
impl Crossfeed {
    pub fn new(rate:u32)->Self {
        let r=rate.max(1) as f64;
        Self{a:1.0-(-2.0*std::f64::consts::PI*700.0/r).exp(),state:[0.0;2],mix:0.0,target:0.0,step:1.0/(0.020*r)}
    }
    pub fn set(&mut self,mode:u32){self.target=match mode {1=>0.12,2=>0.22,3=>0.32,_=>0.0};}
    pub fn active(&self)->bool {self.target!=0.0 || self.mix!=0.0}
    pub fn reset(&mut self){self.state=[0.0;2];self.mix=0.0;}
    #[inline] pub fn process(&mut self,x:[f32;2])->[f32;2]{
        if !self.active(){return x;}
        self.mix+=(self.target-self.mix).clamp(-self.step,self.step);
        for (s,v) in self.state.iter_mut().zip(x){*s+=self.a*(v as f64-*s);}
        if self.mix==0.0{self.state=[0.0;2];return x;}
        let m=self.mix;
        [(x[0] as f64*(1.0-m)+self.state[1]*m) as f32,(x[1] as f64*(1.0-m)+self.state[0]*m) as f32]
    }
}
#[cfg(test)]
mod tests {
 use super::*;
 #[test] fn exact_off_and_ramp_back(){
  let mut f=Crossfeed::new(48000);
  assert_eq!(f.process([0.3,-0.7]),[0.3,-0.7]);
  f.set(3);for _ in 0..2000{f.process([1.0,0.0]);}
  f.set(0);for _ in 0..2000{f.process([0.0,0.0]);}
  assert!(!f.active());assert_eq!(f.process([0.3,-0.7]),[0.3,-0.7]);
 }
 #[test] fn symmetry_dc_and_bound(){
  for rate in [44100,48000,96000,192000] {
   let mut a=Crossfeed::new(rate);let mut b=Crossfeed::new(rate);a.set(2);b.set(2);
   for _ in 0..rate/10 {
    let l=a.process([1.0,0.0]);let r=b.process([0.0,1.0]);
    assert_eq!(l,[r[1],r[0]]);assert!(l.iter().all(|v|v.abs()<=1.0));
   }
   let x=a.process([1.0,0.0]);assert!((x[1]-0.22).abs()<0.001);
   for _ in 0..rate/10{a.process([0.5,0.5]);}
   let x=a.process([0.5,0.5]);assert!((x[0]-0.5).abs()<0.001 && (x[1]-0.5).abs()<0.001);
  }
 }
}
