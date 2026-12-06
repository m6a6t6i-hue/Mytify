//! Network music sources. The protocol layer only delivers files and folders;
//! scanning, identity (content hash) and playback stay in the catalog and engine.

use anyhow::{bail, Result};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};

/// Connection settings of a network source. The password is never stored here:
/// it lives in the system credential store and never comes back to the UI.
#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct NetworkConfig {
    pub protocol: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub host: String,
    #[serde(default)]
    pub share: String,
    #[serde(default)]
    pub folder: String,
    #[serde(default)]
    pub user: String,
    #[serde(default)]
    pub domain: String,
    #[serde(default)]
    pub url: String,
    /// Only on input. `None` keeps the stored password when editing.
    #[serde(default, skip_serializing)]
    pub password: Option<String>,
}

/// Protocols that really work in this build. The UI shows nothing else.
pub fn protocols() -> Vec<&'static str> {
    if cfg!(windows) {
        vec!["smb", "webdav", "subsonic", "jellyfin", "plex"]
    } else {
        vec!["webdav", "subsonic", "jellyfin", "plex"]
    }
}

/// What a source of the given kind can do. Not every source does everything.
pub fn capabilities(kind: &str) -> Vec<&'static str> {
    match kind {
        "folder" | "smb" | "webdav" => vec!["browse", "scan", "tags", "artwork", "stream", "seek", "refresh"],
        "files" | "managed" => vec!["tags", "artwork", "stream", "seek", "refresh"],
        // The server keeps its own index: no folders, but favourites, playlists and plays.
        "subsonic" => vec!["search", "tags", "artwork", "stream", "seek", "refresh", "syncLikes", "syncPlaylists", "scrobble"],
        "jellyfin" => vec!["search","tags","artwork","stream","seek","refresh","syncLikes"],
        "plex" => vec!["search","tags","artwork","stream","seek","refresh","syncLikes","scrobble"],
        _ => vec!["stream", "seek"],
    }
}

fn bad_char(c: char) -> bool {
    c.is_control() || matches!(c, '\\' | '/' | ':' | '*' | '?' | '"' | '<' | '>' | '|')
}

/// Accepts "nas", "nas.local", "192.168.1.10". Strips a pasted "\\" or "smb://".
pub fn clean_host(host: &str) -> Result<String> {
    let h = host
        .trim()
        .trim_start_matches("smb://")
        .trim_start_matches(r"\\")
        .trim_end_matches(['/', '\\']);
    if h.is_empty() {
        bail!("Podaj adres serwera.");
    }
    if h.len() > 253
        || !h
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_'))
    {
        bail!("Adres serwera może zawierać tylko litery, cyfry, kropki i myślniki.");
    }
    Ok(h.to_string())
}

pub fn clean_share(share: &str) -> Result<String> {
    let s = share.trim().trim_matches(['/', '\\']);
    if s.is_empty() {
        bail!("Podaj nazwę udziału.");
    }
    if s.len() > 80 || s.chars().any(bad_char) {
        bail!("Nazwa udziału zawiera niedozwolone znaki.");
    }
    Ok(s.to_string())
}

/// Folder inside the share as clean segments. Never allows going up.
pub fn folder_segments(folder: &str) -> Result<Vec<String>> {
    let mut out = Vec::new();
    for part in folder.split(['/', '\\']) {
        let part = part.trim();
        if part.is_empty() || part == "." {
            continue;
        }
        if part == ".." || part.chars().any(bad_char) {
            bail!("Ścieżka folderu jest nieprawidłowa.");
        }
        out.push(part.to_string());
    }
    Ok(out)
}

/// Normalised SMB settings, or a readable reason why they are wrong.
pub fn clean_smb(config: &NetworkConfig) -> Result<NetworkConfig> {
    let host = clean_host(&config.host)?;
    let share = clean_share(&config.share)?;
    let folder = folder_segments(&config.folder)?.join("/");
    let user = config.user.trim().to_string();
    let domain = config.domain.trim().to_string();
    if user.len() > 256 || domain.len() > 256 || user.contains('\\') && !domain.is_empty() {
        bail!("Nazwa użytkownika jest nieprawidłowa.");
    }
    let name = match config.name.trim() {
        "" => folder
            .rsplit('/')
            .next()
            .filter(|s| !s.is_empty())
            .unwrap_or(&share)
            .to_string(),
        n => n.chars().take(80).collect(),
    };
    Ok(NetworkConfig {
        protocol: "smb".into(),
        name,
        host,
        share,
        folder,
        user,
        domain,
        url: String::new(),
        password: config.password.clone(),
    })
}

/// Normalised WebDAV settings. The folder is kept apart from the server address.
pub fn clean_webdav(config: &NetworkConfig) -> Result<NetworkConfig> {
    let url = crate::webdav::clean_url(&config.url)?;
    let folder = folder_segments(&config.folder)?.join("/");
    let user = config.user.trim().to_string();
    if user.len() > 256 {
        bail!("Nazwa użytkownika jest nieprawidłowa.");
    }
    let name = match config.name.trim() {
        "" => folder
            .rsplit('/')
            .next()
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .unwrap_or_else(|| {
                let last = crate::webdav::decoded_name(url.path());
                if last.is_empty() { url.host_str().unwrap_or("WebDAV").to_string() } else { last }
            }),
        n => n.chars().take(80).collect(),
    };
    Ok(NetworkConfig {
        protocol: "webdav".into(),
        name,
        url: url.to_string(),
        folder,
        user,
        password: config.password.clone(),
        ..Default::default()
    })
}

/// Normalised OpenSubsonic / Subsonic settings.
pub fn clean_subsonic(config: &NetworkConfig) -> Result<NetworkConfig> {
    let url = crate::subsonic::clean_url(&config.url)?;
    let user = config.user.trim().to_string();
    if user.is_empty() {
        bail!("Podaj nazwę użytkownika.");
    }
    if user.len() > 256 {
        bail!("Nazwa użytkownika jest nieprawidłowa.");
    }
    let name = match config.name.trim() {
        "" => url.host_str().unwrap_or("Serwer muzyczny").to_string(),
        n => n.chars().take(80).collect(),
    };
    Ok(NetworkConfig {
        protocol: "subsonic".into(),
        name,
        url: url.to_string(),
        user,
        password: config.password.clone(),
        ..Default::default()
    })
}

fn subsonic_clients() -> &'static std::sync::Mutex<std::collections::HashMap<String, std::sync::Arc<crate::subsonic::Subsonic>>> {
    static CLIENTS: std::sync::OnceLock<std::sync::Mutex<std::collections::HashMap<String, std::sync::Arc<crate::subsonic::Subsonic>>>> =
        std::sync::OnceLock::new();
    CLIENTS.get_or_init(Default::default)
}

/// Client of a saved server (cached) or of a form that is not saved yet.
pub fn subsonic(source_id: Option<&str>, config: &NetworkConfig) -> Result<std::sync::Arc<crate::subsonic::Subsonic>> {
    let password = match (&config.password, source_id) {
        (Some(p), _) => p.clone(),
        (None, Some(id)) => crate::secrets::load(id)?.unwrap_or_default(),
        (None, None) => String::new(),
    };
    let make = || -> Result<_> {
        Ok(std::sync::Arc::new(crate::subsonic::Subsonic::new(
            crate::subsonic::clean_url(&config.url)?,
            &config.user,
            &password,
        )?))
    };
    match source_id {
        Some(id) if config.password.is_none() => {
            if let Some(c) = subsonic_clients().lock().unwrap().get(id) {
                return Ok(c.clone());
            }
            let c = make()?;
            subsonic_clients().lock().unwrap().insert(id.to_string(), c.clone());
            Ok(c)
        }
        _ => make(),
    }
}

pub fn forget_clients(id: &str) {
    crate::webdav::forget_client(id);
    subsonic_clients().lock().unwrap().remove(id);
}

/// Logs in and describes the server ("navidrome 0.58", OpenSubsonic extensions).
pub fn describe(source_id: Option<&str>, config: &NetworkConfig) -> Result<String> {
    let config = clean_subsonic(config)?;
    let password = config.password.clone().or(source_id.and_then(|id| crate::secrets::load(id).ok().flatten()));
    let (name, extensions) = subsonic(None, &NetworkConfig { password, ..config })?.ping()?;
    Ok(if extensions.is_empty() {
        format!("Połączono z {name}.")
    } else {
        format!("Połączono z {name} (OpenSubsonic).")
    })
}

pub fn clean(config: &NetworkConfig) -> Result<NetworkConfig> {
    match config.protocol.as_str() {
        "smb" => clean_smb(config),
        "webdav" => clean_webdav(config),
        "subsonic" => clean_subsonic(config),
        "jellyfin" => clean_jellyfin(config),
        "plex" => clean_plex(config),
        _ => bail!("Ten rodzaj źródła nie jest dostępny w tej wersji."),
    }
}

/// Folder URL of a WebDAV source: server address plus the chosen folder, trailing slash.
pub fn webdav_root(config: &NetworkConfig, extra: &str) -> Result<url::Url> {
    let mut url = crate::webdav::clean_url(&config.url)?;
    {
        let mut segments = url
            .path_segments_mut()
            .map_err(|_| anyhow::anyhow!("Adres serwera jest nieprawidłowy."))?;
        segments.pop_if_empty();
        for part in folder_segments(&config.folder)?.into_iter().chain(folder_segments(extra)?) {
            segments.push(&part);
        }
        segments.push("");
    }
    Ok(url)
}

/// WebDAV client of a saved source (cached) or of a form that is not saved yet.
pub fn dav(source_id: Option<&str>, config: &NetworkConfig) -> Result<std::sync::Arc<crate::webdav::Dav>> {
    let make = || {
        let password = match (&config.password, source_id) {
            (Some(p), _) => p.clone(),
            (None, Some(id)) => crate::secrets::load(id)?.unwrap_or_default(),
            (None, None) => String::new(),
        };
        crate::webdav::Dav::new(webdav_root(config, "")?, &config.user, &password)
    };
    match source_id {
        Some(id) if config.password.is_none() => crate::webdav::client(id, make),
        _ => Ok(std::sync::Arc::new(make()?)),
    }
}

/// "\\host\share" as Windows expects it for a network connection.
pub fn share_root(config: &NetworkConfig) -> String {
    format!(r"\\{}\{}", config.host, config.share)
}

/// Readable address shown in the UI, without any credentials.
pub fn smb_address(config: &NetworkConfig) -> String {
    let mut out = share_root(config);
    for part in config.folder.split('/').filter(|s| !s.is_empty()) {
        out.push('\\');
        out.push_str(part);
    }
    out
}

/// Root used for scanning. On Windows the verbatim form lifts the 260 character limit.
pub fn smb_scan_root(config: &NetworkConfig) -> PathBuf {
    let mut root = if cfg!(windows) {
        PathBuf::from(format!(r"\\?\UNC\{}\{}", config.host, config.share))
    } else {
        PathBuf::from(share_root(config))
    };
    for part in config.folder.split('/').filter(|s| !s.is_empty()) {
        root.push(part);
    }
    root
}

pub fn login_name(config: &NetworkConfig) -> String {
    if config.domain.is_empty() {
        config.user.clone()
    } else {
        format!(r"{}\{}", config.domain, config.user)
    }
}

/// Opens (or refreshes) the authenticated session to the share. No drive letter.
pub fn connect(source_id: Option<&str>, config: &NetworkConfig) -> Result<()> {
    match config.protocol.as_str() {
        "smb" => {
            let password = match (&config.password, source_id) {
                (Some(p), _) => p.clone(),
                (None, Some(id)) => crate::secrets::load(id)?.unwrap_or_default(),
                (None, None) => String::new(),
            };
            crate::smb::connect(&share_root(config), &login_name(config), &password)
        }
        "webdav" => {
            let dav = dav(source_id, config)?;
            dav.list(dav.base()).map(|_| ())
        }
        "subsonic" => subsonic(source_id, config)?.ping().map(|_| ()),
        "jellyfin" => jellyfin(source_id,config)?.ping(),
        "plex" => plex(source_id,config)?.sections().map(|_|()),
        _ => bail!("Ten rodzaj źródła nie jest dostępny w tej wersji."),
    }
}

/// Lists subfolders of `path` (relative to the share) for the folder picker.
pub fn browse(source_id: Option<&str>, config: &NetworkConfig, path: &str) -> Result<Vec<String>> {
    if config.protocol == "webdav" {
        let config = clean_webdav(&NetworkConfig { folder: String::new(), ..config.clone() })?;
        let dav = dav(None, &NetworkConfig { password: config.password.clone().or(source_id.and_then(|id| crate::secrets::load(id).ok().flatten())), ..config.clone() })?;
        let mut names: Vec<String> = dav
            .list(&webdav_root(&config, path)?)?
            .into_iter()
            .filter(|e| e.dir && !e.name.starts_with('.') && !e.name.starts_with('#') && e.name != "@eaDir")
            .map(|e| e.name)
            .collect();
        names.sort_by_key(|s| crate::catalog::search_key(s));
        return Ok(names);
    }
    let config = clean_smb(config)?;
    connect(source_id, &config)?;
    let mut root = smb_scan_root(&NetworkConfig {
        folder: String::new(),
        ..config.clone()
    });
    for part in folder_segments(path)? {
        root.push(part);
    }
    list_dirs(&root)
}

fn list_dirs(path: &Path) -> Result<Vec<String>> {
    let mut out = Vec::new();
    for entry in std::fs::read_dir(path).map_err(|e| anyhow::anyhow!(crate::smb::io_message(&e)))? {
        let entry = entry?;
        let name = entry.file_name().to_string_lossy().into_owned();
        if name.starts_with('.') || name.starts_with('#') || name == "@eaDir" {
            continue;
        }
        if entry.file_type().map(|t| t.is_dir()).unwrap_or(false) {
            out.push(name);
        }
    }
    out.sort_by_key(|s| crate::catalog::search_key(s));
    Ok(out)
}

/// Connection test used by the form: logs in and reads the chosen folder.
pub fn test(source_id: Option<&str>, config: &NetworkConfig) -> Result<Vec<String>> {
    if config.protocol == "webdav" {
        let config = clean_webdav(config)?;
        let password = config.password.clone().or(source_id.and_then(|id| crate::secrets::load(id).ok().flatten()));
        let dav = dav(None, &NetworkConfig { password, ..config.clone() })?;
        let mut names: Vec<String> =
            dav.list(dav.base())?.into_iter().filter(|e| e.dir).map(|e| e.name).collect();
        names.sort_by_key(|s| crate::catalog::search_key(s));
        return Ok(names);
    }
    let config = clean_smb(config)?;
    connect(source_id, &config)?;
    list_dirs(&smb_scan_root(&config))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg(host: &str, share: &str, folder: &str) -> NetworkConfig {
        NetworkConfig {
            protocol: "smb".into(),
            host: host.into(),
            share: share.into(),
            folder: folder.into(),
            ..Default::default()
        }
    }

    #[test]
    fn cleans_pasted_addresses() {
        let c = clean_smb(&cfg(r"\\Synology\", "/music/", r"\Albumy\Polskie ąę/")).unwrap();
        assert_eq!(c.host, "Synology");
        assert_eq!(c.share, "music");
        assert_eq!(c.folder, "Albumy/Polskie ąę");
        assert_eq!(c.name, "Polskie ąę");
        assert_eq!(smb_address(&c), r"\\Synology\music\Albumy\Polskie ąę");
        assert_eq!(clean_smb(&cfg("smb://nas.local", "m", "")).unwrap().host, "nas.local");
    }

    #[test]
    fn rejects_escapes_and_bad_names() {
        assert!(clean_smb(&cfg("nas", "music", "../etc")).is_err());
        assert!(clean_smb(&cfg("nas", "mu:sic", "")).is_err());
        assert!(clean_smb(&cfg("nas/x", "music", "")).is_err());
        assert!(clean_smb(&cfg("", "music", "")).is_err());
        assert!(clean_smb(&cfg("nas", "", "")).is_err());
    }

    #[test]
    fn password_is_never_serialized() {
        let mut c = cfg("nas", "music", "");
        c.password = Some("tajne".into());
        let text = serde_json::to_string(&c).unwrap();
        assert!(!text.contains("tajne"));
        assert!(!text.contains("password"));
    }

    #[test]
    fn domain_login() {
        let mut c = cfg("nas", "music", "");
        c.user = "mat".into();
        assert_eq!(login_name(&c), "mat");
        c.domain = "DOM".into();
        assert_eq!(login_name(&c), r"DOM\mat");
    }
}


/// Experimental user-token connection. The account ID is public metadata;
/// the token uses the same system credential store as other sources.
pub fn clean_jellyfin(config:&NetworkConfig)->Result<NetworkConfig>{
    let url=crate::jellyfin::clean_address(&config.url)?;
    let user=config.user.trim().to_owned();
    anyhow::ensure!(crate::jellyfin::id_ok(&user),"Invalid Jellyfin user ID");
    if let Some(token)=&config.password{
        anyhow::ensure!(crate::jellyfin::id_ok(token),"Invalid Jellyfin user token");
    }
    Ok(NetworkConfig{protocol:"jellyfin".into(),url:url.to_string(),user,
        name:if config.name.trim().is_empty(){"Jellyfin".into()}else{config.name.trim().chars().take(80).collect()},
        domain:if crate::jellyfin::id_ok(&config.domain){config.domain.clone()}else{String::new()},
        password:config.password.clone(),..Default::default()})
}
pub fn jellyfin(id:Option<&str>,config:&NetworkConfig)->Result<std::sync::Arc<crate::jellyfin::Jellyfin>>{
    let config=clean_jellyfin(config)?;
    let token=match (config.password,id){
        (Some(t),_)=>t,
        (None,Some(id))=>crate::secrets::load(id)?.ok_or_else(||anyhow::anyhow!("Missing Jellyfin token"))?,
        _=>bail!("Missing Jellyfin token"),
    };
    // A stable source-scoped identifier, not the credential.
    use sha2::{Digest,Sha256};
    let device=if config.domain.is_empty(){crate::catalog::hex(Sha256::digest(format!("mytify-jellyfin\0{}",id.unwrap_or(&config.user)).as_bytes()))}else{config.domain.clone()};
    Ok(std::sync::Arc::new(crate::jellyfin::Jellyfin::new(&config.url,&token,&config.user,&device)?))
}


/// Convert interactive password credentials into an ordinary user-token config.
/// The existing domain field is reserved for the non-secret Jellyfin device ID.
/// Never persist or serialize the raw account password.
pub fn jellyfin_login_config(catalog:&crate::catalog::Catalog,id:Option<&str>,input:&NetworkConfig)->Result<(NetworkConfig,bool)>{
    let url=crate::jellyfin::clean_address(&input.url)?.to_string();
    let old=match id{
        Some(id)=>{
            let v=catalog.network_settings(id)?.ok_or_else(||anyhow::anyhow!("Missing Jellyfin settings"))?;
            anyhow::ensure!(v.protocol=="jellyfin"&&v.url==url,"Add a new Jellyfin source for a different server");
            Some(v)
        }
        None=>None,
    };
    if input.user.trim().is_empty()&&input.password.is_none(){
        let mut saved=old.ok_or_else(||anyhow::anyhow!("Enter Jellyfin username and password"))?;
        saved.name=input.name.clone();
        return Ok((clean_jellyfin(&saved)?,false));
    }
    let device=crate::catalog::hex(crate::catalog::getrandom_bytes()?);
    let pw=input.password.as_deref().ok_or_else(||anyhow::anyhow!("Enter Jellyfin password"))?;
    let (mut user,token)=crate::jellyfin::Jellyfin::authenticate(&url,input.user.trim(),pw,&device)?;
    if let Some(old)=old{
        if !old.user.replace("-","").eq_ignore_ascii_case(&user.replace("-","")){
            if let Ok(c)=crate::jellyfin::Jellyfin::new(&url,&token,&user,&device){let _=c.logout();}
            bail!("Add a new Jellyfin source for a different account");
        }
        user=old.user;
    }
    let config=clean_jellyfin(&NetworkConfig{protocol:"jellyfin".into(),url,user,
        name:input.name.clone(),domain:device,password:Some(token),..Default::default()})?;
    Ok((config,true))
}

pub fn clean_plex(config:&NetworkConfig)->Result<NetworkConfig>{
    let url=url::Url::parse(config.url.trim()).map_err(|_|anyhow::anyhow!("Invalid Plex server address"))?;
    anyhow::ensure!(url.scheme()=="https"&&url.host_str().is_some()&&url.username().is_empty()&&url.password().is_none()&&url.query().is_none()&&url.fragment().is_none()&&url.path()=="/","Plex requires an HTTPS server origin");
    Ok(NetworkConfig{protocol:"plex".into(),url:url.to_string(),name:if config.name.trim().is_empty(){"Plex".into()}else{config.name.trim().chars().take(80).collect()},
        domain:config.domain.clone(),password:config.password.clone(),..Default::default()})
}
pub fn plex(id:Option<&str>,config:&NetworkConfig)->Result<std::sync::Arc<crate::plex::Plex>>{
    let config=clean_plex(config)?;
    let token=match (config.password,id){
        (Some(t),_)=>t,
        (None,Some(id))=>crate::secrets::load(id)?.ok_or_else(||anyhow::anyhow!("Missing Plex token"))?,
        _=>bail!("Missing Plex token"),
    };
    use sha2::{Digest,Sha256};
    let device=crate::catalog::hex(Sha256::digest(format!("mytify-plex\0{}",config.url).as_bytes()));
    let client=crate::plex::Plex::new(&config.url,&token,&device)?;
    if !config.domain.is_empty(){anyhow::ensure!(client.identity()?==config.domain,"Plex server identity changed");}
    Ok(std::sync::Arc::new(client))
}
