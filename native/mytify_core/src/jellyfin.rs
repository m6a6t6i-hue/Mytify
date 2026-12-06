//! Read-only Jellyfin connector groundwork. No server writes, no token in URLs.
//! Source integration is intentionally deferred until range seeking is verified.
use anyhow::{anyhow,ensure,Result};
use reqwest::{blocking::{Client,Response},header::{AUTHORIZATION,ACCEPT,ACCEPT_ENCODING,RANGE},redirect,StatusCode};
use serde_json::Value;
use std::{io::Read,time::Duration};
use url::Url;

const PAGE:usize=200;
const MAX_JSON:usize=8*1024*1024;
const MAX_ART:usize=4*1024*1024;

#[derive(Clone,Debug,PartialEq,Eq)]
pub struct Track {
    pub id:String,pub title:String,pub album:String,pub artist:String,pub album_artist:String,
    pub album_id:String,pub duration_ms:u64,pub track:u32,pub disc:u32,pub year:u32,
    pub size:u64,pub format:String,pub sample_rate:u32,pub bit_depth:u8,pub favorite:bool,
    pub artwork:Option<String>,
}
fn text(v:&Value,key:&str)->String{v[key].as_str().unwrap_or("").trim().chars().take(2048).collect()}
fn names(v:&Value,key:&str)->String{
    v[key].as_array().map(|a|a.iter().filter_map(Value::as_str).take(16).collect::<Vec<_>>().join(", ")).unwrap_or_default()
}
fn id_ok(s:&str)->bool{!s.is_empty()&&s.len()<=128&&s.bytes().all(|b|b.is_ascii_alphanumeric()||b==b'-'||b==b'_')}
impl Track {
    pub fn parse(v:&Value)->Option<Self>{
        let id=text(v,"Id");
        if !id_ok(&id)||v["Type"].as_str()!=Some("Audio"){return None;}
        let sources=v["MediaSources"].as_array();
        // Multiple versions may have different codec / size; do not guess.
        let source=sources.filter(|s|s.len()==1).and_then(|s|s.first());
        let stream=source.and_then(|s|s["MediaStreams"].as_array()).and_then(|s|s.iter().find(|x|x["Type"].as_str()==Some("Audio")));
        let codec=stream.map(|s|text(s,"Codec").to_lowercase()).unwrap_or_default();
        let container=source.map(|s|text(s,"Container").to_lowercase()).unwrap_or_default();
        let format=match codec.as_str(){
            "flac"=>"FLAC","alac"=>"ALAC","mp3"=>"MP3","aac"=>"AAC","opus"=>"OPUS","vorbis"=>"OGG",
            c if c.starts_with("pcm_") && container=="wav"=>"WAV",
            c if c.starts_with("pcm_") && matches!(container.as_str(),"aiff"|"aif")=>"AIFF",
            _=>"AUDIO",
        }.to_string();
        let lossless=matches!(format.as_str(),"FLAC"|"ALAC"|"WAV"|"AIFF");
        let album_id=text(v,"AlbumId");
        let artwork=if v["ImageTags"]["Primary"].as_str().is_some_and(|s|!s.is_empty()){Some(id.clone())}
            else if id_ok(&album_id)&&v["AlbumPrimaryImageTag"].as_str().is_some_and(|s|!s.is_empty()){Some(album_id.clone())}
            else{None};
        let year=v["ProductionYear"].as_u64().filter(|n|(1000..=9999).contains(n)).unwrap_or(0) as u32;
        Some(Self{id,title:text(v,"Name"),album:text(v,"Album"),artist:names(v,"Artists"),
            album_artist:{let a=names(v,"AlbumArtists");if a.is_empty(){text(v,"AlbumArtist")}else{a}},
            album_id,duration_ms:v["RunTimeTicks"].as_u64().unwrap_or(0)/10000,
            track:v["IndexNumber"].as_u64().unwrap_or(0).min(9999) as u32,
            disc:v["ParentIndexNumber"].as_u64().unwrap_or(0).min(9999) as u32,year,
            size:source.and_then(|s|s["Size"].as_u64()).unwrap_or(0),format,
            sample_rate:stream.and_then(|s|s["SampleRate"].as_u64()).filter(|n|*n<=768000).unwrap_or(0) as u32,
            bit_depth:if lossless{stream.and_then(|s|s["BitDepth"].as_u64()).filter(|n|(1..=64).contains(n)).unwrap_or(0) as u8}else{0},
            favorite:v["UserData"]["IsFavorite"].as_bool().unwrap_or(false),artwork})
    }
}
pub struct Jellyfin{client:Client,base:Url,auth:String,user:String}
impl Jellyfin{
    /// Token is issued to a regular Jellyfin user, not an administrative API key.
    /// Require TLS; explicit local HTTP policy is a future UI decision.
    pub fn new(address:&str,token:&str,user:&str,device:&str)->Result<Self>{
        let mut base=Url::parse(address.trim()).map_err(|_|anyhow!("Invalid Jellyfin address"))?;
        ensure!(base.scheme()=="https"&&base.host_str().is_some()&&base.username().is_empty()&&base.password().is_none()&&base.query().is_none()&&base.fragment().is_none(),"Jellyfin requires an HTTPS server URL without credentials");
        ensure!(id_ok(user)&&id_ok(device)&&id_ok(token),"Invalid Jellyfin credentials");
        let path=format!("{}/",base.path().trim_end_matches('/'));base.set_path(&path);
        let auth=format!("MediaBrowser Client=\"Mytify\", Device=\"Windows\", DeviceId=\"{device}\", Version=\"0.30\", Token=\"{token}\"");
        let client=Client::builder().connect_timeout(Duration::from_secs(8)).timeout(Duration::from_secs(25))
            .redirect(redirect::Policy::none()).build()?;
        Ok(Self{client,base,auth,user:user.to_string()})
    }
    fn endpoint(&self,parts:&[&str])->Result<Url>{
        let mut u=self.base.clone();
        let mut path=u.path_segments_mut().map_err(|_|anyhow!("Invalid Jellyfin server root"))?;
        path.pop_if_empty();
        for p in parts{path.push(p);}
        drop(path);Ok(u)
    }
    fn get(&self,u:Url,accept:&str,range:Option<&str>)->Result<Response>{
        let mut request=self.client.get(u).header(AUTHORIZATION,&self.auth).header(ACCEPT,accept).header(ACCEPT_ENCODING,"identity");
        if let Some(r)=range{request=request.header(RANGE,r);}
        // Avoid including reqwest URLs/headers/server body in diagnostics.
        let response=request.send().map_err(|_|anyhow!("Jellyfin connection failed"))?;
        ensure!(response.status().is_success(),"Jellyfin HTTP {}",response.status().as_u16());
        Ok(response)
    }
    fn bytes(response:Response,limit:usize)->Result<Vec<u8>>{
        let mut bytes=Vec::new();
        response.take(limit as u64+1).read_to_end(&mut bytes).map_err(|_|anyhow!("Jellyfin response interrupted"))?;
        ensure!(bytes.len()<=limit,"Jellyfin response too large");Ok(bytes)
    }
    /// A page of server-indexed audio tracks. Advance using raw item count,
    /// not count after filtering unsupported records.
    pub fn page(&self,offset:usize)->Result<(Vec<Track>,usize,usize)>{
        ensure!(offset<=1_000_000,"Jellyfin library limit");
        let mut u=self.endpoint(&["Items"])?;
        u.query_pairs_mut().append_pair("UserId",&self.user).append_pair("Recursive","true")
            .append_pair("IncludeItemTypes","Audio").append_pair("Fields","MediaSources,MediaStreams")
            .append_pair("SortBy","Id").append_pair("SortOrder","Ascending")
            .append_pair("StartIndex",&offset.to_string()).append_pair("Limit",&PAGE.to_string());
        let bytes=Self::bytes(self.get(u,"application/json",None)?,MAX_JSON)?;
        let value:Value=serde_json::from_slice(&bytes).map_err(|_|anyhow!("Invalid Jellyfin catalog response"))?;
        let rows=value["Items"].as_array().ok_or_else(||anyhow!("Missing Jellyfin Items"))?;
        let total=value["TotalRecordCount"].as_u64().ok_or_else(||anyhow!("Missing Jellyfin total"))?;
        ensure!(rows.len()<=PAGE&&total<=1_000_000,"Invalid Jellyfin page");
        ensure!(value["StartIndex"].as_u64()==Some(offset as u64),"Unexpected Jellyfin page offset");
        Ok((rows.iter().filter_map(Track::parse).collect(),rows.len(),total as usize))
    }
    pub fn artwork(&self,id:&str)->Result<Vec<u8>>{
        ensure!(id_ok(id),"Invalid Jellyfin item ID");
        let mut u=self.endpoint(&["Items",id,"Images","Primary"])?;
        u.query_pairs_mut().append_pair("maxWidth","600").append_pair("maxHeight","600");
        let response=self.get(u,"image/*",None)?;
        ensure!(response.headers().get(reqwest::header::CONTENT_TYPE).and_then(|x|x.to_str().ok()).is_some_and(|s|s.starts_with("image/")),"Invalid Jellyfin artwork");
        Self::bytes(response,MAX_ART)
    }
    /// Original audio only. Never accept a full response in place of a range.
    /// Caller must inspect Content-Range before passing bytes to the decoder.
    pub fn range(&self,id:&str,from:u64,to:u64)->Result<Response>{
        ensure!(id_ok(id)&&to>=from&&to-from<8*1024*1024,"Invalid Jellyfin range");
        let mut u=self.endpoint(&["Audio",id,"stream"])?;
        u.query_pairs_mut().append_pair("static","true").append_pair("UserId",&self.user);
        let response=self.get(u,"audio/*, application/octet-stream",Some(&format!("bytes={from}-{to}")))?;
        ensure!(response.status()==StatusCode::PARTIAL_CONTENT,"Jellyfin server does not support original byte ranges");
        Ok(response)
    }
}

#[cfg(test)]
mod tests{
    use super::*;
    use serde_json::json;
    #[test] fn audio_metadata_and_lossy_depth(){
        let mut v=json!({"Id":"abc","Type":"Audio","Name":"Track","Artists":["Artist"],"Album":"Album","ProductionYear":1995,"RunTimeTicks":1230000000u64,"MediaSources":[{"Container":"flac","Size":12345,"MediaStreams":[{"Type":"Audio","Codec":"flac","BitDepth":24,"SampleRate":96000}]}]});
        let t=Track::parse(&v).unwrap();
        assert_eq!((t.duration_ms,t.year,t.bit_depth,t.sample_rate),(123000,1995,24,96000));
        v["MediaSources"][0]["MediaStreams"][0]["Codec"]=json!("aac");
        assert_eq!(Track::parse(&v).unwrap().bit_depth,0);
        v["Type"]=json!("Movie");assert!(Track::parse(&v).is_none());
    }
    #[test] fn base_path_and_token_not_in_url(){
        let c=Jellyfin::new("https://nas.example/jellyfin","token","user","device").unwrap();
        assert_eq!(c.endpoint(&["Audio","abc","stream"]).unwrap().as_str(),"https://nas.example/jellyfin/Audio/abc/stream");
        assert!(Jellyfin::new("http://nas.example","token","user","device").is_err());
        assert!(Jellyfin::new("https://nas.example","bad\"token","user","device").is_err());
    }
}
