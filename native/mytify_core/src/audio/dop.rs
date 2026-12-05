//! DSF -> DoP 1.1 framing, independent of the float PCM playback pipeline.
//! Stereo DSD64/128 only. No output device is opened by this module.
//! Never send these words through DSP, a shared mixer, or an unverified DAC.
use anyhow::{ensure, Result};
use std::io::{Read, Seek, SeekFrom};

const BLOCK: usize = 4096;
const DATA_OFFSET: u64 = 92;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DsfInfo {
    pub dsd_rate: u32,
    pub dsd_samples_per_channel: u64,
    pub lsb_first: bool,
}
impl DsfInfo {
    pub fn carrier_rate(self) -> u32 { self.dsd_rate / 16 }
    pub fn frames(self) -> u64 { self.dsd_samples_per_channel / 16 }
}
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Container { Packed24, LeftAligned32 }
impl Container {
    pub fn frame_bytes(self) -> usize {
        match self { Self::Packed24 => 6, Self::LeftAligned32 => 8 }
    }
}

/// Marker phase belongs to the output stream, not the file or individual channel.
/// Retain the same packer across reads, seeks and same-rate track joins.
#[derive(Default)]
pub struct Packer { odd: bool }
impl Packer {
    pub fn new() -> Self { Self::default() }
    pub fn frame(&mut self, channels: [[u8;2];2], container: Container, out: &mut [u8]) {
        assert_eq!(out.len(), container.frame_bytes());
        let marker = if self.odd { 0xfa } else { 0x05 };
        let width = container.frame_bytes()/2;
        for (c, [old, new]) in channels.into_iter().enumerate() {
            let at=c*width;
            match container {
                Container::Packed24 => out[at..at+3].copy_from_slice(&[new,old,marker]),
                Container::LeftAligned32 => out[at..at+4].copy_from_slice(&[0,new,old,marker]),
            }
        }
        self.odd=!self.odd;
    }
    /// Conventional balanced DSD idle pattern, not PCM zero. A DAC must
    /// already be known to support DoP; this pattern does not make PCM safe.
    pub fn idle(&mut self, container:Container, out:&mut [u8])->Result<()> {
        let width=container.frame_bytes();
        ensure!(out.len()%width==0, "DoP idle buffer is not frame aligned");
        for frame in out.chunks_exact_mut(width){self.frame([[0x69;2];2],container,frame);}
        Ok(())
    }
}

pub struct Dsf<R> {
    input: R,
    pub info: DsfInfo,
    position: u64,
    loaded: Option<u64>,
    block: Box<[u8; BLOCK*2]>,
}
fn le32(b:&[u8])->u32 { u32::from_le_bytes(b.try_into().unwrap()) }
fn le64(b:&[u8])->u64 { u64::from_le_bytes(b.try_into().unwrap()) }
impl<R: Read+Seek> Dsf<R> {
    pub fn open(mut input:R)->Result<Self> {
        let actual=input.seek(SeekFrom::End(0))?;
        input.seek(SeekFrom::Start(0))?;
        let mut h=[0u8;DATA_OFFSET as usize];
        input.read_exact(&mut h)?;
        ensure!(&h[..4]==b"DSD " && le64(&h[4..12])==28, "Invalid DSF header");
        let file_size=le64(&h[12..20]);
        let metadata=le64(&h[20..28]);
        ensure!(file_size==actual, "DSF file size mismatch");
        ensure!(&h[28..32]==b"fmt " && le64(&h[32..40])==52, "Unsupported DSF fmt chunk");
        ensure!(le32(&h[40..44])==1 && le32(&h[44..48])==0, "Unsupported DSF format");
        ensure!(le32(&h[48..52])==2 && le32(&h[52..56])==2, "Stereo DSF required");
        let dsd_rate=le32(&h[56..60]);
        ensure!(matches!(dsd_rate,2_822_400|5_644_800), "Only DSD64/DSD128 supported");
        let order=le32(&h[60..64]);
        ensure!(order==1 || order==8, "Invalid DSF bit order");
        let samples=le64(&h[64..72]);
        ensure!(samples>0 && samples%16==0 && samples<=u64::from(dsd_rate)*12*3600,
            "Unsupported DSF length (must contain complete DoP frames)");
        ensure!(le32(&h[72..76])==BLOCK as u32 && le32(&h[76..80])==0,
            "Unsupported DSF block layout");
        ensure!(&h[80..84]==b"data", "Missing DSF data");
        let blocks=(samples/8).div_ceil(BLOCK as u64);
        let payload=blocks*BLOCK as u64*2;
        ensure!(le64(&h[84..92])==payload+12, "Invalid DSF data length");
        let end=DATA_OFFSET+payload;
        ensure!(end<=actual && (metadata==0 && end==actual || metadata==end && metadata<actual),
            "DSF data overlaps metadata or is truncated");
        Ok(Self{input,info:DsfInfo{dsd_rate,dsd_samples_per_channel:samples,lsb_first:order==1},
            position:0,loaded:None,block:Box::new([0;BLOCK*2])})
    }
    pub fn position(&self)->u64 { self.position }
    pub fn seek_frame(&mut self, frame:u64)->Result<()> {
        ensure!(frame<=self.info.frames(), "DSF seek out of range");
        self.position=frame;
        Ok(())
    }
    fn next_pair(&mut self)->Result<Option<[[u8;2];2]>> {
        if self.position>=self.info.frames(){return Ok(None)}
        let byte=self.position*2;
        let group=byte/BLOCK as u64;
        let at=(byte%BLOCK as u64) as usize;
        if self.loaded!=Some(group){
            self.loaded=None;
            self.input.seek(SeekFrom::Start(DATA_OFFSET+group*BLOCK as u64*2))?;
            self.input.read_exact(&mut *self.block)?;
            self.loaded=Some(group);
        }
        let mut data=[[self.block[at],self.block[at+1]],
            [self.block[BLOCK+at],self.block[BLOCK+at+1]]];
        if self.info.lsb_first {
            for pair in &mut data { for b in pair { *b=b.reverse_bits(); } }
        }
        self.position+=1;
        Ok(Some(data))
    }
    /// Return complete stereo DoP frames, never file padding. Byte order is
    /// little-endian PCM. On any I/O error the caller must discard this buffer.
    pub fn read_dop(&mut self, packer:&mut Packer, container:Container, out:&mut [u8])->Result<usize>{
        let width=container.frame_bytes();
        ensure!(out.len()%width==0, "DoP buffer is not frame aligned");
        let mut frames=0;
        for frame in out.chunks_exact_mut(width){
            match self.next_pair()? {
                Some(pair)=>{packer.frame(pair,container,frame);frames+=1;}
                None=>break,
            }
        }
        Ok(frames)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;
    fn fixture(order:u32,rate:u32,frames:u64)->Vec<u8>{
        let samples=frames*16;
        let payload=(samples/8).div_ceil(BLOCK as u64)*BLOCK as u64*2;
        let mut b=Vec::new();
        b.extend(b"DSD ");b.extend(28u64.to_le_bytes());b.extend((DATA_OFFSET+payload).to_le_bytes());b.extend(0u64.to_le_bytes());
        b.extend(b"fmt ");b.extend(52u64.to_le_bytes());
        for v in [1u32,0,2,2,rate,order]{b.extend(v.to_le_bytes());}
        b.extend(samples.to_le_bytes());b.extend((BLOCK as u32).to_le_bytes());b.extend(0u32.to_le_bytes());
        b.extend(b"data");b.extend((12+payload).to_le_bytes());
        for group in 0..payload/(BLOCK as u64*2){
            for ch in 0..2 {
                for j in 0..BLOCK {
                    let i=group*BLOCK as u64+j as u64;
                    let raw=if i<samples/8 {(i as u8).wrapping_add(if ch==0 {0x12}else{0x34})}else{0};
                    b.push(if order==1{raw.reverse_bits()}else{raw});
                }
            }
        }
        b
    }
    #[test]fn exact_markers_order_and_container(){
        let mut p=Packer::new();let mut b=[0;6];
        p.frame([[0x12,0x34],[0x56,0x78]],Container::Packed24,&mut b);
        assert_eq!(b,[0x34,0x12,0x05,0x78,0x56,0x05]);
        let mut x=[0;8];p.frame([[0x12,0x34],[0x56,0x78]],Container::LeftAligned32,&mut x);
        assert_eq!(x,[0,0x34,0x12,0xfa,0,0x78,0x56,0xfa]);
    }
    #[test]fn idle_keeps_markers_continuous_across_music(){
        let mut p=Packer::new();let mut b=[0;18];
        p.idle(Container::Packed24,&mut b[..6]).unwrap();
        p.frame([[0x12,0x34],[0x56,0x78]],Container::Packed24,&mut b[6..12]);
        p.idle(Container::Packed24,&mut b[12..]).unwrap();
        assert_eq!(b,[0x69,0x69,5,0x69,0x69,5,0x34,0x12,0xfa,0x78,0x56,0xfa,0x69,0x69,5,0x69,0x69,5]);
        assert!(p.idle(Container::Packed24,&mut [0;5]).is_err());
    }
    #[test]fn both_dsf_bit_orders_are_identical(){
        for rate in [2_822_400,5_644_800]{
            let mut a=Dsf::open(Cursor::new(fixture(1,rate,5))).unwrap();
            let mut b=Dsf::open(Cursor::new(fixture(8,rate,5))).unwrap();
            assert_eq!(a.info.carrier_rate(),rate/16);
            let mut x=[0;36];let mut y=[0;36];
            assert_eq!(a.read_dop(&mut Packer::new(),Container::Packed24,&mut x).unwrap(),5);
            assert_eq!(b.read_dop(&mut Packer::new(),Container::Packed24,&mut y).unwrap(),5);
            assert_eq!(x,y);
            assert_eq!(&x[..6],&[0x13,0x12,0x05,0x35,0x34,0x05]);
            assert_eq!(&x[30..],&[0;6]); // no padded DSF samples returned
        }
    }
    #[test]fn read_boundary_seek_and_stream_marker_continuity(){
        let mut src=Dsf::open(Cursor::new(fixture(1,2_822_400,2051))).unwrap();
        src.seek_frame(2047).unwrap();
        let mut p=Packer::new();let mut x=[0;12];
        assert_eq!(src.read_dop(&mut p,Container::Packed24,&mut x).unwrap(),2);
        assert_eq!(x,[0x11,0x10,0x05,0x33,0x32,0x05,0x13,0x12,0xfa,0x35,0x34,0xfa]);
        let mut y=[0;6];
        assert_eq!(src.read_dop(&mut p,Container::Packed24,&mut y).unwrap(),1);
        assert_eq!(y[2],0x05);
        src.seek_frame(0).unwrap();
        src.read_dop(&mut p,Container::Packed24,&mut y).unwrap();
        assert_eq!(y[2],0xfa);assert_eq!(y[5],0xfa);
    }
    #[test]fn malformed_files_rejected(){
        let original=fixture(8,2_822_400,4);
        for (at,value) in [(0,b'X'),(52,1),(60,2),(64,1),(72,0),(84,13)]{
            let mut b=original.clone();b[at]=value;
            // block size low byte is already zero; alter another byte instead.
            if at==72{b[73]=0;}
            assert!(Dsf::open(Cursor::new(b)).is_err(),"offset {at}");
        }
        let mut truncated=original;truncated.pop();
        assert!(Dsf::open(Cursor::new(truncated)).is_err());
    }
}
