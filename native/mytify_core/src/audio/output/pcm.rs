//! Signed PCM conversion. Keep integer packing separate from the renderer so
//! exact lossless conversion can be tested independently of a hardware device.

pub(super) struct Tpdf(u32);
impl Tpdf {
    pub(super) fn new(seed: u32) -> Self {
        Self(seed.max(1))
    }

    fn uniform(&mut self) -> f64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 17;
        self.0 ^= self.0 << 5;
        self.0 as f64 / u32::MAX as f64
    }

    fn noise(&mut self) -> f64 {
        self.uniform() - self.uniform()
    }
}

/// Convert normalized float PCM to signed integer PCM. The scale is asymmetric
/// (negative full scale is exactly representable); never wrap on overflow.
/// Dither is only used when requested and leaves digital silence untouched.
pub(super) fn quantize(sample: f64, bits: u32, dither: Option<&mut Tpdf>) -> i32 {
    debug_assert!((2..=32).contains(&bits));
    if !sample.is_finite() || sample == 0.0 {
        return 0;
    }
    let scale = (1u64 << (bits - 1)) as f64;
    let noise = dither.map_or(0.0, Tpdf::noise);
    (sample as f64 * scale + noise)
        .round()
        .clamp(-scale, scale - 1.0) as i32
}

/// Whether integer PCM can carry this normalized sample unchanged. In direct
/// mode only these samples may skip the ordinary 16-bit dither.
pub(super) fn exactly_representable(sample: f64, bits: u32) -> bool {
    if !sample.is_finite() { return false; }
    let scale = (1u64 << (bits - 1)) as f64;
    let scaled = sample as f64 * scale;
    scaled >= -scale && scaled < scale && scaled.fract() == 0.0
}

/// Pack the actual WASAPI output block and report whether every sample was
/// representable at the negotiated valid bit depth. Not hardware verification.
#[cfg(any(windows,test))]
pub(super) fn pack_exclusive(samples:&[f64],out:&mut [u8],bits:u32,container:u32,direct:bool,dither:&mut Tpdf)->bool{
    debug_assert!((16..=32).contains(&bits) && matches!(container,16|24|32) && bits<=container);
    let bytes=(container/8) as usize;
    debug_assert_eq!(out.len(),samples.len()*bytes);
    let mut exact=direct && !samples.is_empty();
    for (dst,&sample) in out.chunks_exact_mut(bytes).zip(samples){
        let representable=direct && exactly_representable(sample,bits);
        exact &= representable;
        let value=quantize(sample,bits,if bits==16 && !representable {Some(&mut *dither)}else{None});
        let packed=(value << (container-bits)).to_le_bytes();
        dst.copy_from_slice(&packed[..bytes]);
    }
    exact
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_roundtrip_for_16bit_pcm() {
        for value in -32768..=32767 {
            assert_eq!(quantize(value as f64 / 32768.0, 16, None), value);
        }
    }

    #[test]
    fn exact_roundtrip_for_24bit_pcm() {
        // Cover boundaries and a deterministic sample spanning the entire range.
        for value in (-8388608..=8388607).step_by(97).chain([-8388608, -1, 0, 1, 8388607]) {
            assert_eq!(quantize(value as f64 / 8388608.0, 24, None), value);
        }
    }

    #[test]
    fn exact_pcm32_including_low_bits(){
        for value in [i32::MIN,i32::MIN+1,-16777217,-1,0,1,16777217,i32::MAX-1,i32::MAX] {
            let normalized=value as f64/2147483648.0;
            assert!(exactly_representable(normalized,32));
            assert_eq!(quantize(normalized,32,None),value);
        }
    }

    #[test]
    fn clipping_and_nonfinite_samples_are_safe() {
        for bits in [16, 24, 32] {
            let scale = 1i64 << (bits - 1);
            assert_eq!(quantize(-2.0, bits, None), -scale as i32);
            assert_eq!(quantize(2.0, bits, None), (scale - 1) as i32);
            assert_eq!(quantize(f64::NAN, bits, None), 0);
            assert_eq!(quantize(f64::INFINITY, bits, None), 0);
        }
    }

    #[test]
    fn representability_distinguishes_16_and_24bit_samples() {
        assert!(exactly_representable(-1.0, 16));
        assert!(exactly_representable(32767.0 / 32768.0, 16));
        assert!(!exactly_representable(1.0, 16));
        assert!(!exactly_representable(1.0 / 8388608.0, 16));
        assert!(exactly_representable(1.0 / 8388608.0, 24));
        assert!(!exactly_representable(f64::NAN, 24));
    }

    #[test]
    fn exclusive_packing_reports_real_precision(){
        let mut d=Tpdf::new(1);
        let x=[i32::MIN+1,i32::MAX,-1,1];
        let samples=x.map(|v|v as f64/2147483648.0);
        let mut out=[0u8;16];
        assert!(pack_exclusive(&samples,&mut out,32,32,true,&mut d));
        for (b,v) in out.chunks_exact(4).zip(x){assert_eq!(b,&v.to_le_bytes());}
        assert!(!pack_exclusive(&samples,&mut out,24,32,true,&mut d));
        assert!(out.chunks_exact(4).all(|b|b[0]==0));
        let pcm24=[-1.0,1.0/8388608.0];
        let mut packed=[0u8;6];
        assert!(pack_exclusive(&pcm24,&mut packed,24,24,true,&mut d));
        assert_eq!(packed,[0,0,128,1,0,0]);
        let mut pcm16=[0u8;4];
        assert!(pack_exclusive(&[-1.0,32767.0/32768.0],&mut pcm16,16,16,true,&mut d));
        assert_eq!(pcm16,[0,128,255,127]);
        assert!(!pack_exclusive(&[0.0,0.0],&mut pcm16,16,16,false,&mut d));
        assert_eq!(pcm16,[0;4]);
        assert!(!pack_exclusive(&[1.0,f64::NAN],&mut pcm16,16,16,true,&mut d));
    }

    #[test]
    fn optional_dither_does_not_add_noise_to_digital_silence() {
        let mut d = Tpdf::new(1);
        for _ in 0..1024 {
            assert_eq!(quantize(0.0, 16, Some(&mut d)), 0);
            assert!((quantize(0.25, 16, Some(&mut d)) - 8192).abs() <= 1);
        }
    }
}
