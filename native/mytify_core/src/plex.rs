//! Experimental original-file Plex client. No cloud login or source registration.
use anyhow::{anyhow,ensure,Result};
use reqwest::{blocking::{Client,Response},header::{ACCEPT,ACCEPT_ENCODING,RANGE},redirect,StatusCode};
use serde_json::Value;
use std::{io::Read,sync::Arc,time::Duration};
use url::Url;
use crate::jellyfin::{ByteSource,JellyfinReader,validate_range};

const PAGE:usize=200;
const BLOCK:usize=512*1024;
fn field(v:&Value,key:&str)->String{
    match &v[key]{Value::String(s)=>s.trim().chars().take(2048).collect(),Value::Number(n)=>n.to_string(),_=>String::new()}
}
fn number(v:&Value,key:&str)->u64{v[key].as_u64().or_else(||v[key].as_str()?.parse().ok()).unwrap_or(0)}
fn numeric(s:&str)->bool{!s.is_empty()&&s.len()<=20&&s.bytes().all(|b|b.is_ascii_digit())}
fn opaque(s:&str,max:usize)->bool{!s.is_empty()&&s.len()<=max&&s.bytes().all(|b|b.is_ascii_alphanumeric()||matches!(b,b'-'|b'_'|b'.'))}
/// Only documented server-local original media and metadata artwork keys.
fn part_key(s:&str)->bool{
    let p:Vec<_>=s.split('/').collect();
    p.len()==6&&p[0].is_empty()&&p[1]=="library"&&p[2]=="parts"&&numeric(p[3])&&numeric(p[4])&&opaque(p[5],128)&&p[5]!="."&&p[5]!=".."
}
fn art_key(s:&str)->bool{
    let p:Vec<_>=s.split('/').collect();
    (p.len()==5||p.len()==6)&&p[0].is_empty()&&p[1]=="library"&&p[2]=="metadata"&&numeric(p[3])&&p[4]=="thumb"&&(p.len()==5||numeric(p[5]))
}
#[derive(Clone,Debug)]
pub struct Section{pub id:String,pub name:String}
#[derive(Clone,Debug)]
pub struct Track{
    pub id:String,pub title:String,pub album:String,pub artist:String,pub album_artist:String,
    pub duration_ms:u64,pub track:u32,pub disc:u32,pub year:u32,pub size:u64,pub format:String,
    pub sample_rate:u32,pub bit_depth:u8,pub part:String,pub artwork:Option<String>,
}
impl Track{
    pub fn parse(v:&Value)->Option<Self>{
        let id=field(v,"ratingKey");
        if !numeric(&id)||v["type"].as_str()!=Some("track"){return None;}
        // Do not guess which version or concatenate multipart audio.
        let media=v["Media"].as_array().filter(|x|x.len()==1)?.first()?;
        let part=media["Part"].as_array().filter(|x|x.len()==1)?.first()?;
        let key=field(part,"key");
        if !part_key(&key){return None;}
        let codec=field(media,"audioCodec").to_lowercase();
        let container=field(media,"container").to_lowercase();
        let format=match codec.as_str(){
            "flac"=>"FLAC","alac"=>"ALAC","mp3"=>"MP3","aac"=>"AAC","opus"=>"OPUS","vorbis"=>"OGG",
            c if c.starts_with("pcm_")&&container=="wav"=>"WAV",
            c if c.starts_with("pcm_")&&matches!(container.as_str(),"aif"|"aiff")=>"AIFF",
            _=>"AUDIO",
        }.to_owned();
        let stream=part["Stream"].as_array().and_then(|a|{
            let mut audio=a.iter().filter(|s|number(s,"streamType")==2);
            let one=audio.next()?;
            if audio.next().is_some(){None}else{Some(one)}
        });
        let art=field(v,"parentThumb");
        let art=if art_key(&art){art}else{field(v,"thumb")};
        let album_artist=field(v,"grandparentTitle");
        let artist=field(v,"originalTitle");
        Some(Self{id,title:field(v,"title"),album:field(v,"parentTitle"),
            artist:if artist.is_empty(){album_artist.clone()}else{artist},album_artist,
            duration_ms:number(v,"duration"),track:number(v,"index").min(9999) as u32,
            disc:number(v,"parentIndex").min(9999) as u32,
            year:{let y=number(v,"year");if (1000..=9999).contains(&y){y as u32}else{0}},
            size:number(part,"size"),sample_rate:stream.map(|s|number(s,"samplingRate")).filter(|n|(1..=768000).contains(n)).unwrap_or(0) as u32,
            bit_depth:if matches!(format.as_str(),"FLAC"|"ALAC"|"WAV"|"AIFF"){
                stream.map(|s|number(s,"bitDepth")).filter(|n|(1..=64).contains(n)).unwrap_or(0) as u8
            }else{0},format,part:key,artwork:if art_key(&art){Some(art)}else{None}})
    }
}
pub struct Plex{client:Client,base:Url,token:String,device:String}
impl Plex{
    pub fn new(address:&str,token:&str,device:&str)->Result<Self>{
        let base=Url::parse(address.trim()).map_err(|_|anyhow!("Invalid Plex server address"))?;
        ensure!(base.scheme()=="https"&&base.host_str().is_some()&&base.username().is_empty()&&base.password().is_none()&&base.query().is_none()&&base.fragment().is_none()&&base.path()=="/","Plex requires an HTTPS server origin");
        ensure!(opaque(token,8192)&&opaque(device,128),"Invalid Plex credentials");
        let client=Client::builder().connect_timeout(Duration::from_secs(8)).timeout(Duration::from_secs(25)).redirect(redirect::Policy::none()).build()?;
        Ok(Self{client,base,token:token.to_owned(),device:device.to_owned()})
    }
    fn url(&self,path:&str)->Url{let mut u=self.base.clone();u.set_path(path);u}
    fn get(&self,url:Url,accept:&str,range:Option<&str>)->Result<Response>{
        let mut req=self.client.get(url).header("X-Plex-Token",&self.token).header("X-Plex-Client-Identifier",&self.device)
            .header("X-Plex-Product","Mytify").header("X-Plex-Platform","Windows").header(ACCEPT,accept).header(ACCEPT_ENCODING,"identity");
        if let Some(r)=range{req=req.header(RANGE,r);}
        let response=req.send().map_err(|_|anyhow!("Plex connection failed"))?;
        ensure!(response.status().is_success(),"Plex HTTP {}",response.status().as_u16());
        Ok(response)
    }
    fn bytes(response:Response,max:usize)->Result<Vec<u8>>{
        let mut b=Vec::new();response.take(max as u64+1).read_to_end(&mut b).map_err(|_|anyhow!("Plex response interrupted"))?;
        ensure!(b.len()<=max,"Plex response too large");Ok(b)
    }
    fn json(&self,url:Url)->Result<Value>{
        let v:Value=serde_json::from_slice(&Self::bytes(self.get(url,"application/json",None)?,8*1024*1024)?).map_err(|_|anyhow!("Invalid Plex JSON"))?;
        ensure!(v["MediaContainer"].is_object(),"Missing Plex MediaContainer");Ok(v["MediaContainer"].clone())
    }
    pub fn identity(&self)->Result<String>{
        let id=field(&self.json(self.url("/identity"))?,"machineIdentifier");
        ensure!(opaque(&id,128),"Invalid Plex server identity");Ok(id)
    }
    pub fn track(&self,id:&str)->Result<Track>{
        ensure!(numeric(id),"Invalid Plex track ID");
        let v=self.json(self.url(&format!("/library/metadata/{id}")))?;
        let rows=v["Metadata"].as_array().filter(|a|a.len()==1).ok_or_else(||anyhow!("Missing Plex track"))?;
        let song=Track::parse(&rows[0]).ok_or_else(||anyhow!("Unsupported Plex track version"))?;
        ensure!(song.id==id,"Unexpected Plex track ID");Ok(song)
    }
    pub fn sections(&self)->Result<Vec<Section>>{
        let v=self.json(self.url("/library/sections"))?;
        let empty=Vec::new();
        let rows=v["Directory"].as_array().unwrap_or(&empty);
        ensure!(rows.len()<=1000&&number(&v,"size")==rows.len() as u64,"Incomplete Plex sections");
        let mut out=Vec::new();let mut seen=std::collections::HashSet::new();
        for row in rows{
            if row["type"].as_str()!=Some("artist"){continue;}
            let id=field(row,"key");ensure!(numeric(&id)&&seen.insert(id.clone()),"Invalid Plex music section");
            out.push(Section{id,name:field(row,"title")});
        }
        Ok(out)
    }
    pub fn page(&self,section:&str,offset:usize)->Result<(Vec<Track>,usize,usize)>{
        ensure!(numeric(section)&&offset<=1_000_000,"Invalid Plex page");
        let mut u=self.url(&format!("/library/sections/{section}/all"));
        u.query_pairs_mut().append_pair("type","10").append_pair("X-Plex-Container-Start",&offset.to_string())
            .append_pair("X-Plex-Container-Size",&PAGE.to_string());
        let v=self.json(u)?;
        let empty=Vec::new();
        let rows=v["Metadata"].as_array().unwrap_or(&empty);
        let total=v["totalSize"].as_u64().or_else(||v["totalSize"].as_str()?.parse().ok()).ok_or_else(||anyhow!("Missing Plex totalSize"))?;
        ensure!(total<=1_000_000&&rows.len()<=PAGE&&number(&v,"offset")==offset as u64&&number(&v,"size")==rows.len() as u64&&offset+rows.len()<=total as usize,"Incomplete Plex track page");
        Ok((rows.iter().filter_map(Track::parse).collect(),rows.len(),total as usize))
    }
    pub fn artwork(&self,key:&str)->Result<Vec<u8>>{
        ensure!(art_key(key),"Invalid Plex artwork key");
        let r=self.get(self.url(key),"image/*",None)?;
        ensure!(r.headers().get(reqwest::header::CONTENT_TYPE).and_then(|x|x.to_str().ok()).is_some_and(|s|s.starts_with("image/")),"Invalid Plex artwork");
        Self::bytes(r,4*1024*1024)
    }
    fn read_bytes(&self,key:&str,start:u64,len:usize,expected:Option<u64>)->Result<(Vec<u8>,u64)>{
        ensure!(part_key(key)&&len>0&&len<=BLOCK,"Invalid Plex part or range");
        let end=start.checked_add(len as u64-1).ok_or_else(||anyhow!("Plex range overflow"))?;
        let r=self.get(self.url(key),"audio/*, application/octet-stream",Some(&format!("bytes={start}-{end}")))?;
        ensure!(r.status()==StatusCode::PARTIAL_CONTENT,"Plex server does not support original byte ranges");
        let h=r.headers().get(reqwest::header::CONTENT_RANGE).and_then(|v|v.to_str().ok()).ok_or_else(||anyhow!("Missing Plex Content-Range"))?;
        let total=validate_range(h,start,end,expected).map_err(|_|anyhow!("Unexpected Plex byte range or size"))?;
        ensure!(!r.headers().get(reqwest::header::CONTENT_ENCODING).is_some_and(|v|v.as_bytes()!=b"identity"),"Encoded Plex response");
        let kind=r.headers().get(reqwest::header::CONTENT_TYPE).and_then(|v|v.to_str().ok()).unwrap_or("").to_ascii_lowercase();
        ensure!(!kind.contains("json")&&!kind.contains("xml")&&!kind.contains("html")&&!kind.starts_with("text/"),"Plex returned non-audio data");
        if let Some(n)=r.headers().get(reqwest::header::CONTENT_LENGTH){ensure!(n.to_str().ok().and_then(|v|v.parse::<usize>().ok())==Some(len),"Wrong Plex Content-Length");}
        let b=Self::bytes(r,len)?;ensure!(b.len()==len,"Truncated Plex file");Ok((b,total))
    }
    pub fn stream(self:&Arc<Self>,key:&str,size:u64)->Result<JellyfinReader>{
        let (_,total)=self.read_bytes(key,0,1,None)?;
        ensure!(size==0||size==total,"Plex file size changed");
        Ok(JellyfinReader::new(Arc::new(PlexFile{client:self.clone(),key:key.to_owned()}),total))
    }
}
struct PlexFile{client:Arc<Plex>,key:String}
impl ByteSource for PlexFile{
    fn read(&self,start:u64,len:usize,total:u64)->Result<Vec<u8>>{Ok(self.client.read_bytes(&self.key,start,len,Some(total))?.0)}
}
#[cfg(test)]
mod tests{
    use super::*;
    #[test] fn only_safe_local_paths(){
        assert!(part_key("/library/parts/123/456/file.flac"));
        assert!(art_key("/library/metadata/123/thumb/456"));
        for k in ["https://evil.invalid/library/parts/1/2/file","//evil.invalid/file","/library/parts/1/2/..","/library/parts/1/2/a%2fb","/library/parts/1/2/a?token=x"]{assert!(!part_key(k));}
        assert!(Plex::new("http://server.invalid","token","device").is_err());
    }
    #[test] fn honest_single_part_metadata(){
        let mut v=serde_json::json!({"ratingKey":"7","type":"track","title":"Song","grandparentTitle":"Artist","parentTitle":"Album","Media":[{"audioCodec":"flac","Part":[{"key":"/library/parts/7/123/file.flac","size":1000,"Stream":[{"streamType":2,"samplingRate":96000,"bitDepth":24}]}]}]});
        let t=Track::parse(&v).unwrap();assert_eq!((t.sample_rate,t.bit_depth,t.size),(96000,24,1000));
        v["Media"][0]["audioCodec"]=serde_json::json!("mp3");assert_eq!(Track::parse(&v).unwrap().bit_depth,0);
        v["Media"][0]["Part"][0]["key"]=serde_json::json!("https://evil.invalid/audio");assert!(Track::parse(&v).is_none());
    }
}
