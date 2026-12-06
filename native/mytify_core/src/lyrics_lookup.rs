// No automatic request. HTTPS fixed host, no redirects, bounded response.
pub(crate) fn lookup_lyrics(v:&serde_json::Value)->anyhow::Result<serde_json::Value>{
    let client=client(std::time::Duration::from_secs(12))?;
    lookup(&client,v)
}
pub(crate) fn lookup(client:&reqwest::blocking::Client,v:&serde_json::Value)->anyhow::Result<serde_json::Value>{
    use std::io::Read;
    let title=v["title"].as_str().unwrap_or("").trim();
    let artist=v["artist"].as_str().unwrap_or("").trim();
    let album=v["album"].as_str().unwrap_or("").trim();
    let ms=v["durationMs"].as_u64().unwrap_or(0);
    anyhow::ensure!(!title.is_empty() && !artist.is_empty() && [title,artist,album].iter().all(|s|s.len()<=1024) && (1000..=86400000).contains(&ms),"Incomplete track metadata");
    let duration=(ms as f64/1000.0).round().to_string();
    let response=client.get("https://lrclib.net/api/get")
        .query(&[("track_name",title),("artist_name",artist),("album_name",album),("duration",duration.as_str())]).send()?;
    if response.status()==reqwest::StatusCode::NOT_FOUND{return Ok(serde_json::Value::Null);}
    let response=response.error_for_status()?;
    let mut bytes=Vec::new();
    response.take(1048577).read_to_end(&mut bytes)?;
    anyhow::ensure!(bytes.len()<=1048576,"LRCLIB response too large");
    let result:serde_json::Value=serde_json::from_slice(&bytes)?;
    let matches=|key:&str,s:&str|result[key].as_str().is_some_and(|x|x.trim().to_lowercase()==s.to_lowercase());
    if !matches("trackName",title)||!matches("artistName",artist)||
        (!album.is_empty()&&!matches("albumName",album))||
        !result["duration"].as_f64().is_some_and(|d|(d-ms as f64/1000.0).abs()<=2.0){
        return Ok(serde_json::Value::Null);
    }
    for key in ["syncedLyrics","plainLyrics"]{
        if let Some(text)=result[key].as_str().filter(|x|!x.trim().is_empty()&&x.len()<=262144){
            return Ok(serde_json::json!({"text":text,"source":"lrclib","synchronized":key=="syncedLyrics"}));
        }
    }
    Ok(serde_json::Value::Null)
}

pub(crate) fn client(timeout:std::time::Duration)->anyhow::Result<reqwest::blocking::Client>{
    Ok(reqwest::blocking::Client::builder()
        .timeout(timeout)
        .connect_timeout(timeout.min(std::time::Duration::from_secs(4)))
        .redirect(reqwest::redirect::Policy::none())
        .user_agent("Mytify/0.30 (+https://github.com/m6a6t6i-hue/Mytify)")
        .build()?)
}
