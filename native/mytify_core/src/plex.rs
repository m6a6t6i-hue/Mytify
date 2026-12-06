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
    pub user_rating:Option<f64>,pub view_count:Option<u64>,pub last_viewed_at:Option<u64>,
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
            }else{0},format,part:key,artwork:if art_key(&art){Some(art)}else{None},
            user_rating:v["userRating"].as_f64().or_else(||v["userRating"].as_str()?.parse().ok()).filter(|r|(0.0..=10.0).contains(r)),
            view_count:v["viewCount"].as_u64().or_else(||v["viewCount"].as_str()?.parse().ok()),
            last_viewed_at:v["lastViewedAt"].as_u64().or_else(||v["lastViewedAt"].as_str()?.parse().ok())})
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
    fn put_action(&self,path:&str,id:&str,rating:Option<&str>)->Result<()>{
        ensure!(numeric(id),"Invalid Plex track ID");
        let mut u=self.url(path);
        u.query_pairs_mut().append_pair("identifier","com.plexapp.plugins.library").append_pair("key",id);
        if let Some(r)=rating{u.query_pairs_mut().append_pair("rating",r);}
        let response=self.client.put(u).header("X-Plex-Token",&self.token).header("X-Plex-Client-Identifier",&self.device)
            .header("X-Plex-Product","Mytify").header("X-Plex-Platform","Windows").send().map_err(|_|anyhow!("Plex write unconfirmed"))?;
        ensure!(response.status().is_success(),"Plex write HTTP {}",response.status().as_u16());Ok(())
    }
    // Return the observed binary rating, or None for a protected intermediate rating.
    pub fn favorite(&self,id:&str,liked:bool)->Result<Option<f64>>{
        let current=self.track(id)?.user_rating;
        if current.is_some_and(|r|r>0.0&&r<10.0){return Ok(None);}
        let wanted=if liked{10.0}else{0.0};
        if current==Some(wanted)||(!liked&&current.is_none()){return Ok(Some(wanted));}
        self.put_action("/:/rate",id,Some(if liked{"10"}else{"0"}))?;
        Ok(Some(wanted))
    }
    pub fn scrobble(&self,id:&str)->Result<()>{self.put_action("/:/scrobble",id,None)}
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
    fn playlist_rows(&self,path:&str,limit:usize)->Result<Vec<Value>>{
        let mut rows=Vec::new();let mut expected=None;
        loop{
            let offset=rows.len();let mut u=self.url(path);
            u.query_pairs_mut().append_pair("X-Plex-Container-Start",&offset.to_string()).append_pair("X-Plex-Container-Size",&PAGE.to_string());
            let v=self.json(u)?;
            let empty=Vec::new();let page=v["Metadata"].as_array().unwrap_or(&empty);
            let total=v["totalSize"].as_u64().or_else(||v["totalSize"].as_str()?.parse().ok()).unwrap_or_else(||number(&v,"size"));
            ensure!(total<=limit as u64&&expected.is_none_or(|t|t==total)&&number(&v,"offset")==offset as u64
                &&number(&v,"size")==page.len() as u64&&page.len()<=PAGE&&offset+page.len()<=total as usize,"Incomplete Plex playlist page");
            // Missing totalSize is acceptable only for a short first page.
            ensure!(v.get("totalSize").is_some()||(offset==0&&page.len()<PAGE),"Unconfirmed Plex playlist page");
            expected=Some(total);rows.extend(page.iter().cloned());
            if rows.len()==total as usize{break;}
            ensure!(!page.is_empty(),"Premature Plex playlist page end");
        }
        Ok(rows)
    }
    fn playlist_items(&self,id:&str)->Result<Vec<String>>{
        ensure!(numeric(id),"Invalid Plex playlist ID");
        self.playlist_rows(&format!("/playlists/{id}/items"),10000)?.iter().map(|row|{
            let item=field(row,"ratingKey");
            ensure!(field(row,"type")=="track"&&numeric(&item),"Unsupported Plex playlist item");Ok(item)
        }).collect()
    }
    pub fn playlists(&self)->Result<Vec<crate::jellyfin::PlaylistSnapshot>>{
        let mut seen=std::collections::HashSet::new();let mut out=Vec::new();
        for row in self.playlist_rows("/playlists",1000)?{
            if field(&row,"playlistType")!="audio"{continue;}
            let id=field(&row,"ratingKey");
            ensure!(numeric(&id)&&seen.insert(id.clone()),"Invalid Plex playlist ID");
            let items=self.playlist_items(&id)?;
            if row.get("leafCount").is_some(){ensure!(number(&row,"leafCount")==items.len() as u64,"Plex playlist changed during scan");}
            out.push(crate::jellyfin::PlaylistSnapshot{id,name:field(&row,"title"),items});
        }
        Ok(out)
    }
    pub fn create_playlist(&self,name:&str,items:&[String])->Result<String>{
        ensure!(!name.trim().is_empty()&&name.chars().count()<=100&&!items.is_empty()&&items.len()<=200&&items.iter().all(|i|numeric(i)),"Invalid Plex playlist (maximum 200 tracks)");
        let machine=self.identity()?;
        let uri=format!("server://{machine}/com.plexapp.plugins.library/library/metadata/{}",items.join(","));
        let mut url=self.url("/playlists");url.query_pairs_mut().append_pair("type","audio").append_pair("title",name).append_pair("smart","0").append_pair("uri",&uri);
        let response=self.client.post(url).header("X-Plex-Token",&self.token).header("X-Plex-Client-Identifier",&self.device)
            .header("X-Plex-Product","Mytify").header("X-Plex-Platform","Windows").header(ACCEPT,"application/json").send()
            .map_err(|_|anyhow!("Plex playlist creation unconfirmed; refresh before retrying"))?;
        ensure!(response.status().is_success(),"Plex playlist creation unconfirmed; refresh before retrying");
        let v:Value=serde_json::from_slice(&Self::bytes(response,1024*1024)?).map_err(|_|anyhow!("Plex playlist creation unconfirmed"))?;
        let rows=v["MediaContainer"]["Metadata"].as_array().filter(|a|a.len()==1).ok_or_else(||anyhow!("Plex playlist creation unconfirmed"))?;
        let id=field(&rows[0],"ratingKey");
        ensure!(numeric(&id)&&field(&rows[0],"playlistType")=="audio","Plex playlist creation unconfirmed");
        ensure!(self.playlist_items(&id)?==items,"Plex playlist contents unconfirmed; refresh before retrying");
        Ok(id)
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

 // PIN sign-in uses the documented legacy access-token flow. Account tokens
 // are never returned to the frontend or written to disk.
struct CloudServer { name:String, machine:String, token:String, origins:Vec<String> }
struct CloudSession { key:String, device:String, pin:String, code:String, expires:std::time::Instant,
    last_poll:Option<std::time::Instant>, servers:Option<Vec<CloudServer>> }
static CLOUD:std::sync::Mutex<Option<CloudSession>>=std::sync::Mutex::new(None);
fn cloud(method:reqwest::Method,host:&str,path:&str,device:&str,token:Option<&str>)->Result<Value>{
    let client=Client::builder().connect_timeout(Duration::from_secs(8)).timeout(Duration::from_secs(20)).redirect(redirect::Policy::none()).build()?;
    let mut req=client.request(method,format!("https://{host}{path}")).header(ACCEPT,"application/json")
        .header("X-Plex-Product","Mytify").header("X-Plex-Platform","Windows").header("X-Plex-Client-Identifier",device);
    if let Some(t)=token{req=req.header("X-Plex-Token",t);}
    let r=req.send().map_err(|_|anyhow!("Plex account connection failed"))?;
    ensure!(r.status().is_success(),"Plex account HTTP {}",r.status().as_u16());
    serde_json::from_slice(&Plex::bytes(r,4*1024*1024)?).map_err(|_|anyhow!("Invalid Plex account response"))
}
fn cloud_device()->Result<String>{
    let key="mytify-plex-cloud-device-v1";
    if let Some(v)=crate::secrets::load(key)?{if opaque(&v,128){return Ok(v);}}
    let v=crate::catalog::hex(crate::catalog::getrandom_bytes()?);
    crate::secrets::store(key,"Mytify",&v)?;Ok(v)
}
fn cloud_servers(v:&Value)->Result<Vec<CloudServer>>{
    let rows=v.as_array().ok_or_else(||anyhow!("Invalid Plex resources"))?;
    ensure!(rows.len()<=1000,"Too many Plex resources");
    let mut out=Vec::new();
    for row in rows{
        if !field(row,"provides").split(',').any(|p|p.trim()=="server"){continue;}
        let machine=field(row,"clientIdentifier");
        let token=row["accessToken"].as_str().unwrap_or_default();
        if !opaque(&machine,128)||!opaque(token,8192)||out.iter().any(|s:&CloudServer|s.machine==machine){continue;}
        let mut origins=Vec::new();
        if let Some(connections)=row["connections"].as_array(){
            for c in connections.iter().take(32){
                if c["relay"].as_bool()==Some(true){continue;}
                let Some(raw)=c["uri"].as_str() else{continue};
                let Ok(u)=Url::parse(raw) else{continue};
                if u.scheme()!="https"||u.host_str().is_none()||!u.username().is_empty()||u.password().is_some()||u.query().is_some()||u.fragment().is_some()||u.path()!="/"{continue;}
                origins.push((c["local"].as_bool()!=Some(true),u.to_string()));
            }
        }
        origins.sort_by_key(|v|v.0);
        let mut urls=Vec::new();
        for (_,u) in origins{if !urls.contains(&u)&&urls.len()<4{urls.push(u);}}
        if !urls.is_empty(){out.push(CloudServer{name:field(row,"name"),machine,token:token.to_owned(),origins:urls});}
    }
    Ok(out)
}
pub fn cloud_action(catalog:&crate::catalog::Catalog,args:&Value)->Result<Value>{
    use serde_json::json;
    let mut lock=CLOUD.lock().map_err(|_|anyhow!("Plex sign-in unavailable"))?;
    if lock.as_ref().is_some_and(|s|std::time::Instant::now()>=s.expires){*lock=None;}
    let action=args["action"].as_str().unwrap_or_default();
    if action=="start"{
        *lock=None;
        let device=cloud_device()?;
        let pin=cloud(reqwest::Method::POST,"plex.tv","/api/v2/pins?strong=true",&device,None)?;
        let id=field(&pin,"id");let code=field(&pin,"code");
        ensure!(numeric(&id)&&opaque(&code,128),"Invalid Plex PIN");
        let key=crate::catalog::hex(crate::catalog::getrandom_bytes()?);
        let seconds=number(&pin,"expiresIn");let seconds=if seconds==0{300}else{seconds.min(600)};
        let mut serializer=url::form_urlencoded::Serializer::new(String::new());
        serializer.append_pair("clientID",&device).append_pair("code",&code).append_pair("context[device][product]","Mytify");
        let query=serializer.finish();
        let login=format!("https://app.plex.tv/auth#?{query}");
        *lock=Some(CloudSession{key:key.clone(),device,pin:id,code,expires:std::time::Instant::now()+Duration::from_secs(seconds),last_poll:None,servers:None});
        return Ok(json!({"session":key,"url":login,"expiresIn":seconds}));
    }
    let key=args["session"].as_str().unwrap_or_default();
    if action=="cancel"{
        if lock.as_ref().is_some_and(|s|s.key==key){*lock=None;}
        return Ok(json!({"ok":true}));
    }
    let s=lock.as_mut().filter(|s|s.key==key).ok_or_else(||anyhow!("Plex sign-in expired"))?;
    if action=="poll"{
        if s.servers.is_none(){
            if s.last_poll.is_some_and(|t|t.elapsed()<Duration::from_secs(1)){return Ok(json!({"pending":true}));}
            s.last_poll=Some(std::time::Instant::now());
            let pin=cloud(reqwest::Method::GET,"plex.tv",&format!("/api/v2/pins/{}",s.pin),&s.device,None)?;
            ensure!(field(&pin,"id")==s.pin&&field(&pin,"code")==s.code,"Unexpected Plex PIN");
            let token=pin["authToken"].as_str().unwrap_or_default();
            if token.is_empty(){return Ok(json!({"pending":true}));}
            ensure!(opaque(token,8192),"Unsupported Plex token");
            let resources=cloud(reqwest::Method::GET,"clients.plex.tv","/api/v2/resources?includeHttps=1&includeRelay=0&includeIPv6=1",&s.device,Some(token))?;
            s.servers=Some(cloud_servers(&resources)?);
            s.expires=std::time::Instant::now()+Duration::from_secs(300);
        }
        let servers=s.servers.as_ref().unwrap();
        return Ok(json!({"pending":false,"servers":servers.iter().map(|v|json!({"id":v.machine,"name":v.name})).collect::<Vec<_>>()}));
    }
    if action=="connect"{
        let selected=args["server"].as_str().unwrap_or_default();
        let server=s.servers.as_ref().and_then(|v|v.iter().find(|r|r.machine==selected)).ok_or_else(||anyhow!("Select a Plex server"))?;
        for origin in &server.origins{
            let config=crate::sources::NetworkConfig{protocol:"plex".into(),url:origin.clone(),name:server.name.clone(),domain:server.machine.clone(),password:Some(server.token.clone()),..Default::default()};
            let ready=crate::sources::plex(None,&config).and_then(|p|p.sections()).is_ok_and(|v|!v.is_empty());
            if !ready{continue;}
            let id=catalog.save_network_source(None,&config)?;
            *lock=None;return Ok(json!({"id":id}));
        }
        return Err(anyhow!("No reachable HTTPS Plex music library"));
    }
    Err(anyhow!("Unknown Plex sign-in operation"))
}
