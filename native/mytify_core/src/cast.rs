//! Experimental Cast V2 sender foundation. Never auto-connect to a discovered
//! receiver: discovery is unauthenticated. A caller must supply a trusted TLS
//! leaf fingerprint. This is not Google's device-authentication protocol.
use anyhow::{anyhow,ensure,bail,Result};
use serde_json::{json,Value};
use sha2::{Digest,Sha256};
use std::{io::{Read,Write},net::{IpAddr,SocketAddr,TcpStream},sync::Arc,time::{Duration,Instant}};
use rustls::{ClientConfig,ClientConnection,StreamOwned,SignatureScheme,DigitallySignedStruct};
use rustls::client::danger::{ServerCertVerifier,ServerCertVerified,HandshakeSignatureValid};
use rustls::pki_types::{CertificateDer,ServerName,UnixTime};

const MAX_FRAME:usize=64*1024;
const CONNECTION:&str="urn:x-cast:com.google.cast.tp.connection";
const HEARTBEAT:&str="urn:x-cast:com.google.cast.tp.heartbeat";
const RECEIVER:&str="urn:x-cast:com.google.cast.receiver";
const MEDIA:&str="urn:x-cast:com.google.cast.media";
const APP:&str="CC1AD845";
#[derive(Clone,Debug)]
pub struct Receiver{pub id:String,pub name:String,pub address:SocketAddr}
pub fn discover()->Result<Vec<Receiver>>{
    let daemon=mdns_sd::ServiceDaemon::new()?;
    let rx=daemon.browse("_googlecast._tcp.local.")?;
    let until=Instant::now()+Duration::from_secs(3);
    let mut found=std::collections::BTreeMap::new();
    while Instant::now()<until{
        if let Ok(mdns_sd::ServiceEvent::ServiceResolved(s))=rx.recv_timeout(Duration::from_millis(100)){
            let prop=|k|s.txt_properties.get_property_val_str(k).unwrap_or("");
            let id=prop("id").replace("-","").to_ascii_lowercase();
            if id.len()!=32||!id.bytes().all(|b|b.is_ascii_hexdigit())||s.port==0{continue;}
            let Some(ip)=s.addresses.iter().find_map(|a|{
                a.to_ip_addr().to_string().parse::<IpAddr>().ok().filter(|ip|ip.is_ipv4()&&crate::network::lan(*ip))
            })else{continue;};
            let name=prop("fn").chars().filter(|c|!c.is_control()).take(128).collect::<String>();
            found.insert(id.clone(),Receiver{id,name:if name.is_empty(){"Chromecast".into()}else{name},address:SocketAddr::new(ip,s.port)});
            if found.len()>=64{break;}
        }
    }
    let _=daemon.shutdown();
    Ok(found.into_values().collect())
}

#[derive(Debug)]
struct PinnedCert{fingerprint:[u8;32],provider:Arc<rustls::crypto::CryptoProvider>}
impl ServerCertVerifier for PinnedCert{
    fn verify_server_cert(&self,end:&CertificateDer<'_>,_:&[CertificateDer<'_>],_:&ServerName<'_>,_:&[u8],_:UnixTime)->std::result::Result<ServerCertVerified,rustls::Error>{
        let digest:[u8;32]=Sha256::digest(end.as_ref()).into();
        if digest!=self.fingerprint{return Err(rustls::Error::General("Cast receiver certificate mismatch".into()));}
        Ok(ServerCertVerified::assertion())
    }
    fn verify_tls12_signature(&self,message:&[u8],cert:&CertificateDer<'_>,dss:&DigitallySignedStruct)->std::result::Result<HandshakeSignatureValid,rustls::Error>{
        rustls::crypto::verify_tls12_signature(message,cert,dss,&self.provider.signature_verification_algorithms)
    }
    fn verify_tls13_signature(&self,message:&[u8],cert:&CertificateDer<'_>,dss:&DigitallySignedStruct)->std::result::Result<HandshakeSignatureValid,rustls::Error>{
        rustls::crypto::verify_tls13_signature(message,cert,dss,&self.provider.signature_verification_algorithms)
    }
    fn supported_verify_schemes(&self)->Vec<SignatureScheme>{self.provider.signature_verification_algorithms.supported_schemes()}
}

fn varint(out:&mut Vec<u8>,mut v:u64){
    while v>=128{out.push((v as u8&127)|128);v>>=7;}out.push(v as u8);
}
fn bytes(out:&mut Vec<u8>,field:u64,b:&[u8]){
    varint(out,field<<3|2);varint(out,b.len() as u64);out.extend_from_slice(b);
}
fn read_varint(data:&[u8],at:&mut usize)->Result<u64>{
    let mut v=0u64;
    for shift in (0..70).step_by(7){
        let b=*data.get(*at).ok_or_else(||anyhow!("Truncated Cast varint"))?;*at+=1;
        ensure!(shift<63||b<=1,"Cast varint overflow");
        v|=((b&127)as u64)<<shift;
        if b&128==0{return Ok(v);}
    }
    bail!("Cast varint overflow")
}
#[derive(Debug)]
struct Message{source:String,dest:String,namespace:String,payload:Value}
fn encode(source:&str,dest:&str,namespace:&str,payload:&Value)->Result<Vec<u8>>{
    let data=serde_json::to_vec(payload)?;
    let mut out=vec![8,0];bytes(&mut out,2,source.as_bytes());bytes(&mut out,3,dest.as_bytes());
    bytes(&mut out,4,namespace.as_bytes());out.extend_from_slice(&[40,0]);bytes(&mut out,6,&data);
    ensure!(out.len()<=MAX_FRAME,"Cast frame too large");Ok(out)
}
fn decode(data:&[u8])->Result<Message>{
    ensure!(data.len()<=MAX_FRAME,"Cast frame too large");
    let mut at=0;let mut source=None;let mut dest=None;let mut namespace=None;let mut payload=None;let mut version=None;let mut kind=None;
    while at<data.len(){
        let key=read_varint(data,&mut at)?;let field=key>>3;
        match key&7{
            0=>{let v=read_varint(data,&mut at)?;match field{1=>{ensure!(version.replace(v).is_none(),"Duplicate Cast version");},5=>{ensure!(kind.replace(v).is_none(),"Duplicate Cast type");},_=>{}}}
            2=>{
                let n=usize::try_from(read_varint(data,&mut at)?)?;
                let end=at.checked_add(n).filter(|e|*e<=data.len()).ok_or_else(||anyhow!("Truncated Cast field"))?;
                let b=&data[at..end];at=end;
                match field{
                    2=>{ensure!(source.replace(std::str::from_utf8(b)?.to_owned()).is_none(),"Duplicate Cast source");}
                    3=>{ensure!(dest.replace(std::str::from_utf8(b)?.to_owned()).is_none(),"Duplicate Cast destination");}
                    4=>{ensure!(namespace.replace(std::str::from_utf8(b)?.to_owned()).is_none(),"Duplicate Cast namespace");}
                    6=>{ensure!(payload.replace(serde_json::from_slice::<Value>(b)?).is_none(),"Duplicate Cast payload");}
                    7=>bail!("Binary Cast messages not supported in JSON channel"),
                    _=>{}
                }
            }
            _=>bail!("Unsupported Cast wire field")
        }
    }
    ensure!(version==Some(0)&&kind==Some(0),"Unsupported Cast protocol");
    let payload=payload.ok_or_else(||anyhow!("Missing Cast payload"))?;
    ensure!(payload.is_object(),"Invalid Cast JSON");
    Ok(Message{source:source.ok_or_else(||anyhow!("Missing Cast source"))?,dest:dest.ok_or_else(||anyhow!("Missing Cast destination"))?,namespace:namespace.ok_or_else(||anyhow!("Missing Cast namespace"))?,payload})
}

pub struct Channel{stream:StreamOwned<ClientConnection,TcpStream>,sender:String,next_id:u32}
impl Channel{
    /// A fingerprint must be established through an explicit trusted pairing
    /// flow, never copied automatically from unauthenticated mDNS.
    pub fn connect(receiver:&Receiver,fingerprint:[u8;32])->Result<Self>{
        ensure!(receiver.address.ip().is_ipv4()&&crate::network::lan(receiver.address.ip()),"Cast requires LAN address");
        let provider=Arc::new(rustls::crypto::ring::default_provider());
        let config=ClientConfig::builder_with_provider(provider.clone()).with_safe_default_protocol_versions()?
            .dangerous().with_custom_certificate_verifier(Arc::new(PinnedCert{fingerprint,provider})).with_no_client_auth();
        let tcp=TcpStream::connect_timeout(&receiver.address,Duration::from_secs(5))?;
        tcp.set_read_timeout(Some(Duration::from_secs(5)))?;tcp.set_write_timeout(Some(Duration::from_secs(5)))?;
        let tls=ClientConnection::new(Arc::new(config),ServerName::IpAddress(receiver.address.ip().into()))?;
        let mut channel=Self{stream:StreamOwned::new(tls,tcp),sender:format!("sender-{}",crate::catalog::hex(crate::catalog::getrandom_bytes()?)),next_id:1};
        channel.send("receiver-0",CONNECTION,&json!({"type":"CONNECT"}))?;
        Ok(channel)
    }
    fn send(&mut self,dest:&str,namespace:&str,payload:&Value)->Result<()>{
        let frame=encode(&self.sender,dest,namespace,payload)?;
        self.stream.write_all(&(frame.len()as u32).to_be_bytes())?;
        self.stream.write_all(&frame)?;self.stream.flush()?;Ok(())
    }
    fn receive(&mut self)->Result<Message>{
        let mut size=[0;4];self.stream.read_exact(&mut size)?;
        let n=u32::from_be_bytes(size)as usize;ensure!(n>0&&n<=MAX_FRAME,"Invalid Cast frame length");
        let mut frame=vec![0;n];self.stream.read_exact(&mut frame)?;decode(&frame)
    }
    fn request(&mut self,dest:&str,namespace:&str,mut payload:Value)->Result<Value>{
        let id=self.next_id;self.next_id=self.next_id.checked_add(1).ok_or_else(||anyhow!("Cast request overflow"))?;
        payload["requestId"]=json!(id);self.send(dest,namespace,&payload)?;
        let deadline=Instant::now()+Duration::from_secs(12);
        for _ in 0..128{
            ensure!(Instant::now()<deadline,"Cast response timeout");
            let m=self.receive()?;
            if m.dest!=self.sender&&m.dest!="*"{continue;}
            if m.namespace==HEARTBEAT&&m.payload["type"]=="PING"{self.send(&m.source,HEARTBEAT,&json!({"type":"PONG"}))?;continue;}
            if m.source!=dest||m.namespace!=namespace||m.payload["requestId"].as_u64()!=Some(id as u64){continue;}
            let ty=m.payload["type"].as_str().unwrap_or("");
            ensure!(!matches!(ty,"INVALID_REQUEST"|"LOAD_FAILED"|"LOAD_CANCELLED"|"LAUNCH_ERROR"),"Cast rejected request: {ty}");
            return Ok(m.payload)
        }
        bail!("Cast response limit")
    }
    pub fn set_volume(&mut self,level:f64)->Result<Value>{
        ensure!(level.is_finite()&&(0.0..=1.0).contains(&level),"Invalid Cast volume");
        self.request("receiver-0",RECEIVER,json!({"type":"SET_VOLUME","volume":{"level":level}}))
    }
    pub fn close_app(&mut self,app:&AppSession)->Result<()>{
        self.request("receiver-0",RECEIVER,json!({"type":"STOP","sessionId":app.session}))?;
        Ok(())
    }
    pub fn receiver_status(&mut self)->Result<Value>{self.request("receiver-0",RECEIVER,json!({"type":"GET_STATUS"}))}
    pub fn launch(&mut self)->Result<AppSession>{
        let v=self.request("receiver-0",RECEIVER,json!({"type":"LAUNCH","appId":APP}))?;
        let app=v["status"]["applications"].as_array().and_then(|a|a.iter().find(|r|r["appId"]==APP)).ok_or_else(||anyhow!("Cast receiver app unavailable"))?;
        let transport=app["transportId"].as_str().filter(|v|!v.is_empty()&&v.len()<=128).ok_or_else(||anyhow!("Missing Cast transport"))?.to_owned();
        let session=app["sessionId"].as_str().filter(|v|!v.is_empty()&&v.len()<=128).ok_or_else(||anyhow!("Missing Cast session"))?.to_owned();
        self.send(&transport,CONNECTION,&json!({"type":"CONNECT"}))?;
        Ok(AppSession{transport,session})
    }
    pub fn load(&mut self,app:&AppSession,url:&str,mime:&str,title:&str,artist:&str,album:&str,position_ms:u64,play:bool)->Result<Value>{
        let u=url::Url::parse(url)?;
        ensure!(u.scheme()=="http"&&u.username().is_empty()&&u.password().is_none()&&u.query().is_none()&&u.fragment().is_none()&&u.host_str().and_then(|h|h.parse::<IpAddr>().ok()).is_some_and(crate::network::lan),"Cast needs a local capability URL");
        ensure!(mime.starts_with("audio/")&&mime.len()<80,"Invalid Cast audio MIME");
        self.request(&app.transport,MEDIA,json!({"type":"LOAD","sessionId":app.session,"autoplay":play,"currentTime":position_ms as f64/1000.0,"media":{"contentId":url,"streamType":"BUFFERED","contentType":mime,"metadata":{"metadataType":3,"title":title,"artist":artist,"albumName":album}}}))
    }
    pub fn media_status(&mut self,app:&AppSession)->Result<Value>{self.request(&app.transport,MEDIA,json!({"type":"GET_STATUS"}))}
    pub fn media_command(&mut self,app:&AppSession,media_session:u64,action:&str,position_ms:Option<u64>)->Result<Value>{
        ensure!(matches!(action,"PLAY"|"PAUSE"|"STOP"|"SEEK"),"Invalid Cast media command");
        let mut p=json!({"type":action,"mediaSessionId":media_session});
        if action=="SEEK"{p["currentTime"]=json!(position_ms.ok_or_else(||anyhow!("Missing seek position"))? as f64/1000.0);}
        self.request(&app.transport,MEDIA,p)
    }
}
pub struct AppSession{transport:String,session:String}

#[cfg(test)]
mod tests{
    use super::*;
    #[test]fn frame_roundtrip(){
        let p=json!({"type":"PING"});let b=encode("sender-1","receiver-0",HEARTBEAT,&p).unwrap();let m=decode(&b).unwrap();
        assert_eq!(m.source,"sender-1");assert_eq!(m.dest,"receiver-0");assert_eq!(m.namespace,HEARTBEAT);assert_eq!(m.payload,p);
    }
    #[test]fn invalid_frames(){
        assert!(decode(&[0x80;10]).is_err());assert!(decode(&[0x12,0xff,0xff,0x01]).is_err());
        let mut b=encode("s","r",MEDIA,&json!({"type":"GET_STATUS"})).unwrap();b.extend_from_slice(&[8,0]);assert!(decode(&b).is_err());
        assert!(decode(&vec![0;MAX_FRAME+1]).is_err());
    }
}

pub fn parse_pin(value:&str)->Result<[u8;32]>{
    let s=value.trim().replace(':',"");
    ensure!(s.len()==64&&s.bytes().all(|b|b.is_ascii_hexdigit()),"Invalid Cast SHA-256 fingerprint");
    let mut pin=[0u8;32];for(i,b)in pin.iter_mut().enumerate(){*b=u8::from_str_radix(&s[i*2..i*2+2],16)?;}Ok(pin)
}
pub fn trusted(receiver:&Receiver)->bool{
    crate::secrets::load(&format!("cast-cert:{}",receiver.id)).is_ok_and(|p|p.is_some())
}
/// The trust pin must come from an independently verified device certificate.
/// Verify proof of possession before saving; do not launch anything at pairing time.
pub fn trust(receiver:&Receiver,value:&str)->Result<()>{
    let pin=parse_pin(value)?;
    let mut channel=Channel::connect(receiver,pin)?;
    channel.receiver_status()?;
    crate::secrets::store(&format!("cast-cert:{}",receiver.id),"", &crate::catalog::hex(pin))
}
pub struct Link{channel:Channel,app:AppSession,media:Option<u64>}
#[derive(Debug,Default)]
pub struct Status{pub playing:bool,pub buffering:bool,pub finished:bool,pub position_ms:Option<u64>,pub volume:Option<f64>}
impl Link{
    pub fn open(receiver:&Receiver)->Result<Self>{
        let pin=crate::secrets::load(&format!("cast-cert:{}",receiver.id))?.ok_or_else(||anyhow!("CAST_CERT_REQUIRED"))?;
        let mut channel=Channel::connect(receiver,parse_pin(&pin)?)?;
        let app=channel.launch()?;
        Ok(Self{channel,app,media:None})
    }
    fn observe(&mut self,v:&Value)->Result<Status>{
        ensure!(v["type"]=="MEDIA_STATUS","Unexpected Cast media response");
        let Some(row)=v["status"].as_array().and_then(|a|a.first())else{return Ok(Status::default());};
        let id=row["mediaSessionId"].as_u64().ok_or_else(||anyhow!("Missing Cast media session"))?;
        if let Some(expected)=self.media{ensure!(expected==id,"Cast session taken over");}
        self.media=Some(id);
        let state=row["playerState"].as_str().unwrap_or("");
        ensure!(!matches!(row["idleReason"].as_str(),Some("ERROR"|"INTERRUPTED")),"Cast playback interrupted");
        Ok(Status{playing:state=="PLAYING",buffering:state=="BUFFERING",finished:state=="IDLE"&&row["idleReason"]=="FINISHED",
            position_ms:row["currentTime"].as_f64().filter(|v|v.is_finite()&&*v>=0.0&&*v<=864000.0).map(|v|(v*1000.0)as u64),volume:None})
    }
    pub fn load(&mut self,url:&str,mime:&str,title:&str,artist:&str,album:&str,pos:u64,play:bool)->Result<Status>{
        self.media=None;
        let v=self.channel.load(&self.app,url,mime,title,artist,album,pos,play)?;
        let s=self.observe(&v)?;ensure!(self.media.is_some(),"Cast load not confirmed");Ok(s)
    }
    pub fn command(&mut self,action:&str,pos:Option<u64>)->Result<()>{
        if action=="STOP"&&self.media.is_none(){return Ok(());}
        let media=self.media.ok_or_else(||anyhow!("No Cast media session"))?;
        let v=self.channel.media_command(&self.app,media,action,pos)?;
        if action=="STOP"{self.media=None;}else{self.observe(&v)?;}Ok(())
    }
    pub fn poll(&mut self)->Result<Status>{
        let v=self.channel.media_status(&self.app)?;
        let mut s=self.observe(&v)?;
        let r=self.channel.receiver_status()?;
        s.volume=r["status"]["volume"]["level"].as_f64().filter(|v|v.is_finite()&&(0.0..=1.0).contains(v)).map(|v|v*100.0);
        Ok(s)
    }
    pub fn volume(&mut self,value:f64)->Result<()>{self.channel.set_volume(value/100.0)?;Ok(())}
    pub fn close(&mut self){let _=self.command("STOP",None);let _=self.channel.close_app(&self.app);}
}
