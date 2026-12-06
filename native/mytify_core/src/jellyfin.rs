//! Read-only Jellyfin connector groundwork. No server writes, no token in URLs.
//! Source integration is intentionally deferred until range seeking is verified.
use anyhow::{anyhow,ensure,Result};
use reqwest::{blocking::{Client,Response},header::{AUTHORIZATION,ACCEPT,ACCEPT_ENCODING,RANGE},redirect,StatusCode};
use serde_json::Value;
use std::{io::{self,Read,Seek,SeekFrom},sync::Arc,time::Duration};
use url::Url;

const PAGE:usize=200;
const MAX_JSON:usize=8*1024*1024;
const MAX_ART:usize=4*1024*1024;

#[derive(Clone,Debug,PartialEq,Eq)]
pub struct Track {
    pub id:String,pub title:String,pub album:String,pub artist:String,pub album_artist:String,
    pub album_id:String,pub duration_ms:u64,pub track:u32,pub disc:u32,pub year:u32,
    pub size:u64,pub format:String,pub sample_rate:u32,pub bit_depth:u8,pub favorite:bool,pub favorite_known:bool,
    pub artwork:Option<String>,
}
fn text(v:&Value,key:&str)->String{v[key].as_str().unwrap_or("").trim().chars().take(2048).collect()}
fn names(v:&Value,key:&str)->String{
    v[key].as_array().map(|a|a.iter().filter_map(Value::as_str).take(16).collect::<Vec<_>>().join(", ")).unwrap_or_default()
}
pub(crate) fn id_ok(s:&str)->bool{!s.is_empty()&&s.len()<=128&&s.bytes().all(|b|b.is_ascii_alphanumeric()||b==b'-'||b==b'_')}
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
            favorite:v["UserData"]["IsFavorite"].as_bool().unwrap_or(false),favorite_known:v["UserData"]["IsFavorite"].is_boolean(),artwork})
    }
}
/// Addresses that do not leave the home network (or a Tailscale one): the password may travel
/// without TLS there, as with Navidrome. Anything on the internet needs HTTPS.
pub(crate) fn home_host(url:&Url)->bool{
    match url.host(){
        Some(url::Host::Ipv4(ip))=>ip.is_private()||ip.is_link_local()||ip.is_loopback()||(ip.octets()[0]==100&&ip.octets()[1]&0xc0==64),
        Some(url::Host::Ipv6(ip))=>ip.is_loopback()||ip.segments()[0]&0xfe00==0xfc00||ip.segments()[0]&0xffc0==0xfe80,
        Some(url::Host::Domain(name))=>{
            let name=name.trim_end_matches('.').to_ascii_lowercase();
            !name.is_empty()&&(!name.contains('.')||[".local",".lan",".home",".home.arpa",".internal"].iter().any(|s|name.ends_with(s)))
        }
        None=>false,
    }
}
pub(crate) fn clean_address(address:&str)->Result<Url>{
    let address=address.trim();
    let with_scheme=if address.contains("://"){address.to_owned()}else{
        // Typed without a scheme: a home server normally has no certificate.
        let home=Url::parse(&format!("http://{address}")).ok().is_some_and(|u|home_host(&u));
        format!("{}://{address}",if home{"http"}else{"https"})
    };
    let mut base=Url::parse(&with_scheme).map_err(|_|anyhow!("Adres serwera jest nieprawidłowy."))?;
    ensure!(base.scheme()!="http"||home_host(&base),"Jellyfin poza siecią domową wymaga adresu https://.");
    ensure!(matches!(base.scheme(),"https"|"http")&&base.host_str().is_some()&&base.username().is_empty()&&base.password().is_none()&&base.query().is_none()&&base.fragment().is_none(),"Adres serwera jest nieprawidłowy.");
    let path=format!("{}/",base.path().trim_end_matches('/'));base.set_path(&path);
    Ok(base)
}
pub struct PlaylistSnapshot{pub id:String,pub name:String,pub items:Vec<String>}
pub struct Jellyfin{client:Client,base:Url,auth:String,user:String}
impl Jellyfin{
    /// Token is issued to a regular Jellyfin user, not an administrative API key.
    /// TLS, or plain HTTP inside the home network (see clean_address).
    pub fn new(address:&str,token:&str,user:&str,device:&str)->Result<Self>{
        let base=clean_address(address)?;
        ensure!(id_ok(user)&&id_ok(device)&&id_ok(token),"Invalid Jellyfin credentials");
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
            .append_pair("SortBy","AlbumArtist,Album,SortName").append_pair("EnableTotalRecordCount","true").append_pair("EnableUserData","true").append_pair("SortOrder","Ascending")
            .append_pair("StartIndex",&offset.to_string()).append_pair("Limit",&PAGE.to_string());
        let bytes=Self::bytes(self.get(u,"application/json",None)?,MAX_JSON)?;
        let value:Value=serde_json::from_slice(&bytes).map_err(|_|anyhow!("Invalid Jellyfin catalog response"))?;
        let rows=value["Items"].as_array().ok_or_else(||anyhow!("Missing Jellyfin Items"))?;
        let total=value["TotalRecordCount"].as_u64().ok_or_else(||anyhow!("Missing Jellyfin total"))?;
        ensure!(rows.len()<=PAGE&&total<=1_000_000,"Invalid Jellyfin page");
        ensure!(value["StartIndex"].as_u64()==Some(offset as u64),"Unexpected Jellyfin page offset");
        Ok((rows.iter().filter_map(Track::parse).collect(),rows.len(),total as usize))
    }
    fn playlist_pages(&self,parts:&[&str],limit:usize,listing:bool)->Result<Vec<Value>>{
        let mut rows=Vec::new();
        let mut total=None;
        loop{
            let mut u=self.endpoint(parts)?;
            u.query_pairs_mut().append_pair("userId",&self.user).append_pair("startIndex",&rows.len().to_string())
                .append_pair("limit",&PAGE.to_string()).append_pair("enableImages","false").append_pair("enableUserData","false");
            if listing{u.query_pairs_mut().append_pair("Recursive","true").append_pair("IncludeItemTypes","Playlist")
                .append_pair("EnableTotalRecordCount","true").append_pair("SortBy","SortName");}
            let v:Value=serde_json::from_slice(&Self::bytes(self.get(u,"application/json",None)?,MAX_JSON)?)
                .map_err(|_|anyhow!("Invalid Jellyfin playlist response"))?;
            let n=v["TotalRecordCount"].as_u64().ok_or_else(||anyhow!("Missing Jellyfin playlist count"))?;
            let page=v["Items"].as_array().ok_or_else(||anyhow!("Missing Jellyfin playlist items"))?;
            ensure!(n<=limit as u64&&total.is_none_or(|t|t==n)&&v["StartIndex"].as_u64()==Some(rows.len() as u64)
                &&page.len()<=PAGE&&rows.len()+page.len()<=n as usize,"Incomplete Jellyfin playlist page");
            total=Some(n);
            ensure!(!page.is_empty()||rows.len()==n as usize,"Premature Jellyfin playlist page end");
            rows.extend(page.iter().cloned());
            if rows.len()==n as usize{return Ok(rows);}
        }
    }
    /// Read all candidate playlist contents before changing local storage.
    /// Never import a truncated or mixed-video playlist as a complete audio list.
    /// Create a private, new playlist in a single request; never mutate an existing ID.
    pub fn create_playlist(&self,name:&str,items:&[String])->Result<String>{
        ensure!(!name.trim().is_empty()&&name.chars().count()<=100&&items.len()<=10000&&!items.is_empty()&&items.iter().all(|id|id_ok(id)),"Invalid Jellyfin playlist");
        let response=self.client.post(self.endpoint(&["Playlists"])?)
            .header(AUTHORIZATION,&self.auth).header(ACCEPT,"application/json")
            .json(&serde_json::json!({"Name":name,"Ids":items,"UserId":self.user,"MediaType":"Audio","IsPublic":false}))
            .send().map_err(|_|anyhow!("Jellyfin playlist creation unconfirmed; refresh before retrying"))?;
        ensure!(response.status().is_success(),"Jellyfin playlist creation HTTP {}; refresh before retrying",response.status().as_u16());
        let v:Value=serde_json::from_slice(&Self::bytes(response,1024*1024)?).map_err(|_|anyhow!("Jellyfin playlist creation unconfirmed; refresh before retrying"))?;
        Ok(v["Id"].as_str().filter(|id|id_ok(id)).ok_or_else(||anyhow!("Jellyfin playlist ID missing; refresh before retrying"))?.to_owned())
    }
    pub fn playlists(&self)->Result<Vec<PlaylistSnapshot>>{
        let listings=self.playlist_pages(&["Items"],1000,true)?;
        let mut out=Vec::new();
        let mut seen=std::collections::HashSet::new();
        let mut budget=100_000usize;
        for v in listings{
            let id=text(&v,"Id");
            ensure!(id_ok(&id)&&v["Type"].as_str()==Some("Playlist")&&seen.insert(id.clone()),"Invalid or duplicate Jellyfin playlist");
            if v["MediaType"].as_str().is_some_and(|s|s=="Video"||s=="Photo"){continue;}
            let items=self.playlist_pages(&["Playlists",&id,"Items"],10_000.min(budget),false)?;
            budget-=items.len();
            if items.iter().any(|i|i["Type"].as_str()!=Some("Audio")){continue;}
            if items.is_empty()&&v["MediaType"].as_str()!=Some("Audio"){continue;}
            let mut ids=Vec::new();
            for item in items{
                let item=text(&item,"Id");ensure!(id_ok(&item),"Invalid Jellyfin playlist track ID");ids.push(item);
            }
            out.push(PlaylistSnapshot{id,name:text(&v,"Name"),items:ids});
        }
        Ok(out)
    }
    pub fn authenticate(address:&str,username:&str,password:&str,device:&str)->Result<(String,String)>{
        let mut url=clean_address(address)?;
        ensure!(!username.trim().is_empty()&&username.len()<=512&&password.len()<=4096&&id_ok(device),"Invalid Jellyfin login");
        {
            let mut segments=url.path_segments_mut().map_err(|_|anyhow!("Invalid Jellyfin server root"))?;
            segments.pop_if_empty().push("Users").push("AuthenticateByName");
        }
        let auth=format!("MediaBrowser Client=\"Mytify\", Device=\"Windows\", DeviceId=\"{device}\", Version=\"0.30\"");
        let client=Client::builder().connect_timeout(Duration::from_secs(8)).timeout(Duration::from_secs(25))
            .redirect(redirect::Policy::none()).build()?;
        let response=client.post(url).header(AUTHORIZATION,auth).header(ACCEPT,"application/json")
            .json(&serde_json::json!({"Username":username,"Pw":password})).send()
            .map_err(|_|anyhow!("Jellyfin connection failed"))?;
        ensure!(response.status().is_success(),"Jellyfin login failed (HTTP {})",response.status().as_u16());
        let value:Value=serde_json::from_slice(&Self::bytes(response,1024*1024)?).map_err(|_|anyhow!("Invalid Jellyfin login response"))?;
        let user=value["User"]["Id"].as_str().filter(|s|id_ok(s)).ok_or_else(||anyhow!("Missing Jellyfin user ID"))?;
        let token=value["AccessToken"].as_str().filter(|s|id_ok(s)).ok_or_else(||anyhow!("Missing Jellyfin session token"))?;
        Ok((user.to_owned(),token.to_owned()))
    }
    pub fn logout(&self)->Result<()>{
        let response=self.client.post(self.endpoint(&["Sessions","Logout"])?).header(AUTHORIZATION,&self.auth)
            .send().map_err(|_|anyhow!("Jellyfin logout failed"))?;
        ensure!(response.status().is_success(),"Jellyfin logout failed");
        Ok(())
    }
    pub fn favorite(&self,id:&str,liked:bool)->Result<()>{
        ensure!(id_ok(id),"Invalid Jellyfin item ID");
        let mut url=self.endpoint(&["UserFavoriteItems",id])?;
        url.query_pairs_mut().append_pair("userId",&self.user);
        let method=if liked{reqwest::Method::POST}else{reqwest::Method::DELETE};
        let response=self.client.request(method,url).header(AUTHORIZATION,&self.auth)
            .send().map_err(|_|anyhow!("Jellyfin favorite sync connection failed"))?;
        ensure!(response.status().is_success(),"Jellyfin favorite sync HTTP {}",response.status().as_u16());
        Ok(())
    }
    pub fn ping(&self)->Result<()>{
        let url=self.endpoint(&["Users","Me"])?;
        let bytes=Self::bytes(self.get(url,"application/json",None)?,1024*1024)?;
        let value:Value=serde_json::from_slice(&bytes).map_err(|_|anyhow!("Invalid Jellyfin user response"))?;
        ensure!(value["Id"].as_str().is_some_and(|id|id.replace("-","").eq_ignore_ascii_case(&self.user.replace("-",""))),"Jellyfin user does not match");
        Ok(())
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
    fn range(&self,id:&str,from:u64,to:u64)->Result<Response>{
        ensure!(id_ok(id)&&to>=from&&to-from<8*1024*1024,"Invalid Jellyfin range");
        let mut u=self.endpoint(&["Audio",id,"stream"])?;
        u.query_pairs_mut().append_pair("static","true").append_pair("UserId",&self.user);
        let response=self.get(u,"audio/*, application/octet-stream",Some(&format!("bytes={from}-{to}")))?;
        ensure!(response.status()==StatusCode::PARTIAL_CONTENT,"Jellyfin server does not support original byte ranges");
        Ok(response)
    }

    /// Probe size from an actual one-byte response, never trust metadata alone.
    pub fn stream(self:&Arc<Self>,id:&str,expected_size:u64)->Result<JellyfinReader>{
        let (bytes,size)=self.read_bytes(id,0,1,None)?;
        ensure!(bytes.len()==1 && (expected_size==0||expected_size==size),"Jellyfin file size changed");
        Ok(JellyfinReader::new(Arc::new(JellyfinFile{client:self.clone(),id:id.to_owned()}),size))
    }
    fn read_bytes(&self,id:&str,start:u64,len:usize,expected:Option<u64>)->Result<(Vec<u8>,u64)>{
        ensure!(len>0&&len<=BLOCK,"Invalid Jellyfin block length");
        let end=start.checked_add(len as u64-1).ok_or_else(||anyhow!("Jellyfin range overflow"))?;
        let response=self.range(id,start,end)?;
        let header=response.headers().get(reqwest::header::CONTENT_RANGE)
            .and_then(|v|v.to_str().ok()).ok_or_else(||anyhow!("Missing Jellyfin Content-Range"))?;
        let total=validate_range(header,start,end,expected)?;
        let count=(end-start+1) as usize;
        ensure!(!response.headers().get(reqwest::header::CONTENT_ENCODING).is_some_and(|v|v.as_bytes()!=b"identity"),"Encoded Jellyfin audio response");
        let kind=response.headers().get(reqwest::header::CONTENT_TYPE).and_then(|v|v.to_str().ok()).unwrap_or("");
        ensure!(!kind.contains("json")&&!kind.contains("xml")&&!kind.contains("html")&&!kind.starts_with("text/"),"Jellyfin returned a non-audio response");
        if let Some(length)=response.headers().get(reqwest::header::CONTENT_LENGTH){
            ensure!(length.to_str().ok().and_then(|s|s.parse::<usize>().ok())==Some(count),"Wrong Jellyfin Content-Length");
        }
        let bytes=Self::bytes(response,count)?;
        ensure!(bytes.len()==count,"Truncated Jellyfin audio response");
        Ok((bytes,total))
    }
}

const BLOCK:usize=512*1024;
/// Strict inclusive byte range validation, including a stable known total.
pub(crate) fn validate_range(header:&str,start:u64,end:u64,expected:Option<u64>)->Result<u64>{
    let (interval,total)=header.strip_prefix("bytes ").and_then(|s|s.split_once('/')).ok_or_else(||anyhow!("Invalid Jellyfin Content-Range"))?;
    let (first,last)=interval.split_once('-').ok_or_else(||anyhow!("Invalid Jellyfin Content-Range"))?;
    let total=total.parse::<u64>().map_err(|_|anyhow!("Unknown Jellyfin stream size"))?;
    ensure!(first.parse::<u64>().ok()==Some(start)&&last.parse::<u64>().ok()==Some(end)&&start<=end&&end<total&&expected.is_none_or(|n|n==total),"Unexpected Jellyfin byte range or size");
    Ok(total)
}
pub(crate) trait ByteSource:Send+Sync{
    fn read(&self,start:u64,len:usize,total:u64)->Result<Vec<u8>>;
}
struct JellyfinFile{client:Arc<Jellyfin>,id:String}
impl ByteSource for JellyfinFile{
    fn read(&self,start:u64,len:usize,total:u64)->Result<Vec<u8>>{
        Ok(self.client.read_bytes(&self.id,start,len,Some(total))?.0)
    }
}

/// Seekable original audio input for Symphonia. One bounded read-ahead block,
/// no temporary full-file download and no transcoding fallback.
pub struct JellyfinReader{
    source:Arc<dyn ByteSource>,size:u64,pos:u64,block_start:u64,block:Vec<u8>,
}
impl JellyfinReader{
    pub(crate) fn new(source:Arc<dyn ByteSource>,size:u64)->Self{
        Self{source,size,pos:0,block_start:0,block:Vec::new()}
    }
    pub fn len(&self)->u64{self.size}
}
impl Read for JellyfinReader{
    fn read(&mut self,out:&mut [u8])->io::Result<usize>{
        if self.pos>=self.size||out.is_empty(){return Ok(0);}
        if self.pos<self.block_start||self.pos-self.block_start>=self.block.len() as u64{
            // Align read-ahead blocks to improve backward seeks within a block.
            let start=self.pos/BLOCK as u64*BLOCK as u64;
            let want=(self.size-start).min(BLOCK as u64) as usize;
            let data=self.source.read(start,want,self.size).map_err(|e|io::Error::other(e.to_string()))?;
            if data.len()!=want{return Err(io::Error::new(io::ErrorKind::UnexpectedEof,"Incomplete Jellyfin block"));}
            self.block=data;self.block_start=start;
        }
        let offset=(self.pos-self.block_start) as usize;
        let n=out.len().min(self.block.len()-offset);
        out[..n].copy_from_slice(&self.block[offset..offset+n]);
        self.pos+=n as u64;Ok(n)
    }
}
impl Seek for JellyfinReader{
    fn seek(&mut self,to:SeekFrom)->io::Result<u64>{
        let pos=match to{
            SeekFrom::Start(n)=>n as i128,
            SeekFrom::Current(n)=>self.pos as i128+n as i128,
            SeekFrom::End(n)=>self.size as i128+n as i128,
        };
        if pos<0||pos>u64::MAX as i128{return Err(io::Error::new(io::ErrorKind::InvalidInput,"Invalid Jellyfin seek"));}
        self.pos=pos as u64;Ok(self.pos)
    }
}
impl symphonia::core::io::MediaSource for JellyfinReader{
    fn is_seekable(&self)->bool{true}
    fn byte_len(&self)->Option<u64>{Some(self.size)}
}

#[cfg(test)]
mod tests{
    use super::*;
    use serde_json::json;
    #[test] fn rejects_unexpected_ranges(){
        assert_eq!(validate_range("bytes 0-0/123",0,0,None).unwrap(),123);
        for header in ["bytes 1-3/123","bytes 0-2/123","bytes 0-3/*","bytes 0-3/124","bytes 0-3/3","items 0-3/123"]{
            assert!(validate_range(header,0,3,Some(123)).is_err(),"{header}");
        }
        assert_eq!(validate_range("bytes 0-3/123",0,3,Some(123)).unwrap(),123);
    }
    struct Fake{data:Vec<u8>,calls:std::sync::atomic::AtomicUsize,short:bool}
    impl ByteSource for Fake{
        fn read(&self,start:u64,len:usize,_:u64)->Result<Vec<u8>>{
            self.calls.fetch_add(1,std::sync::atomic::Ordering::Relaxed);
            let len=if self.short{len-1}else{len};
            Ok(self.data[start as usize..start as usize+len].to_vec())
        }
    }
    #[test] fn seekable_blocks_and_eof(){
        use std::sync::atomic::{AtomicUsize,Ordering};
        let source=Arc::new(Fake{data:(0..BLOCK+17).map(|i|(i%251) as u8).collect(),calls:AtomicUsize::new(0),short:false});
        let mut reader=JellyfinReader::new(source.clone(),source.data.len() as u64);
        let mut b=[0;5];
        reader.read_exact(&mut b).unwrap();
        assert_eq!(&b,&source.data[..5]);
        reader.seek(SeekFrom::Start(123)).unwrap();
        reader.read_exact(&mut b).unwrap();
        assert_eq!(&b,&source.data[123..128]);
        assert_eq!(source.calls.load(Ordering::Relaxed),1);
        reader.seek(SeekFrom::End(-5)).unwrap();
        reader.read_exact(&mut b).unwrap();
        assert_eq!(&b,&source.data[source.data.len()-5..]);
        assert_eq!(reader.read(&mut b).unwrap(),0);
        assert!(reader.seek(SeekFrom::Start(0)).is_ok());
        assert!(reader.seek(SeekFrom::Current(-1)).is_err());
    }
    #[test] fn truncated_block_is_error_not_eof(){
        let source=Arc::new(Fake{data:vec![0;64],calls:std::sync::atomic::AtomicUsize::new(0),short:true});
        let mut reader=JellyfinReader::new(source,64);
        assert_eq!(reader.read(&mut [0;1]).unwrap_err().kind(),io::ErrorKind::UnexpectedEof);
    }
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
        for (typed,url) in [("http://192.168.1.20:8096","http://192.168.1.20:8096/"),("192.168.1.20:8096","http://192.168.1.20:8096/"),
            ("nas.local:8096/jellyfin","http://nas.local:8096/jellyfin/"),("jellyfin","http://jellyfin/"),("http://100.100.1.2","http://100.100.1.2/"),
            ("music.example.com","https://music.example.com/"),("https://10.0.0.5","https://10.0.0.5/")]{
            assert_eq!(clean_address(typed).unwrap().as_str(),url);
        }
        for bad in ["http://8.8.8.8","http://100.128.0.1","http://local.example.com","http://172.32.0.1","ftp://nas","http://u:p@nas",""]{assert!(clean_address(bad).is_err(),"{bad}");}
        assert!(Jellyfin::new("https://nas.example","bad\"token","user","device").is_err());
    }
}
