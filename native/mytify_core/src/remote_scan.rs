//! Catalog side of HTTP sources (WebDAV): scanning by listing, tags through ranged
//! reads, and opening tracks for playback. Remote tracks get a stable id from their
//! source and server path, because hashing every file over the internet is too costly.

use crate::{
    catalog::{hex, now_ms, riff_text, search_key, Catalog, Progress, Report, AUDIO_EXTENSIONS},
    webdav::{Dav, Entry, RemoteReader},
};
use anyhow::{anyhow, bail, Context, Result};
use lofty::{
    file::{AudioFile, FileType, TaggedFileExt},
    prelude::Accessor,
    probe::Probe,
    tag::ItemKey,
};
use rusqlite::{params, OptionalExtension};
use sha2::{Digest, Sha256};
use std::{
    fs,
    io::BufReader,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
};

/// Stable id of a track that only exists on a remote server.
pub fn remote_id(source: &str, href: &str) -> String {
    hex(Sha256::digest(format!("mytify-remote-v1\0{source}\0{href}").as_bytes()))
}

/// Something the player or a streaming endpoint can read from, local or remote.
pub struct AudioInput {
    pub reader: Box<dyn symphonia::core::io::MediaSource>,
    pub len: u64,
    /// File name, for the format hint and the MIME type.
    pub name: String,
}

fn audio_name(name: &str) -> bool {
    Path::new(name)
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| AUDIO_EXTENSIONS.contains(&e.to_lowercase().as_str()))
}

fn skipped_folder(name: &str) -> bool {
    name.starts_with('.') || name.starts_with('#') || name == "@eaDir"
}

impl Catalog {
    fn stream_cache(&self) -> PathBuf {
        self.root.join("stream-cache").join(format!(
            "{}.bin",
            hex(crate::catalog::getrandom_bytes().unwrap_or_default())
        ))
    }

    pub(crate) fn scan_webdav(
        &self,
        source: &crate::catalog::Source,
        generation: &str,
        force: bool,
        cancel: &AtomicBool,
        progress: &mut dyn FnMut(Progress),
        report: &mut Report,
    ) -> Result<()> {
        let config = self
            .network_settings(&source.id)?
            .ok_or_else(|| anyhow!("Brak ustawień źródła."))?;
        progress(Progress {
            done: 0,
            total: 0,
            name: format!("Łączenie z {}…", source.name),
        });
        let offline = |catalog: &Catalog, report: &mut Report, e: anyhow::Error| -> Result<()> {
            // Unreachable server: keep the collection, only the state changes.
            catalog
                .db()?
                .execute("UPDATE sources SET state='offline' WHERE id=?", [&source.id])?;
            report.offline_sources += 1;
            report.error(format!("{}: {e}", source.name));
            Ok(())
        };
        let dav = match crate::sources::dav(Some(&source.id), &config) {
            Ok(d) => d,
            Err(e) => return offline(self, report, e),
        };
        let mut files: Vec<Entry> = Vec::new();
        let mut todo = vec![dav.base().clone()];
        let mut complete = true;
        let mut folders = 0usize;
        while let Some(folder) = todo.pop() {
            if cancel.load(Ordering::Relaxed) {
                report.cancelled = true;
                complete = false;
                break;
            }
            folders += 1;
            if folders + files.len() > 200_000 {
                bail!("Wybierz mniejszy folder.");
            }
            match dav.list(&folder) {
                Ok(entries) => {
                    for e in entries {
                        if e.dir {
                            if !skipped_folder(&e.name) {
                                let href = if e.href.ends_with('/') { e.href.clone() } else { format!("{}/", e.href) };
                                todo.push(dav.url(&href)?);
                            }
                        } else if audio_name(&e.name) {
                            files.push(e);
                        } else {
                            report.ignored += 1;
                        }
                    }
                }
                Err(e) if folder == *dav.base() => return offline(self, report, e),
                Err(e) => {
                    complete = false;
                    report.error(format!("{}: {e}", crate::webdav::decoded_name(folder.path())));
                }
            }
            progress(Progress {
                done: 0,
                total: 0,
                name: format!("Przeglądam {}… ({} plików)", source.name, files.len()),
            });
        }
        files.sort_by(|a, b| a.href.cmp(&b.href));
        self.db()?
            .execute("UPDATE sources SET state='scanning' WHERE id=?", [&source.id])?;
        for (i, e) in files.iter().enumerate() {
            if cancel.load(Ordering::Relaxed) {
                complete = false;
                report.cancelled = true;
                break;
            }
            progress(Progress {
                done: i,
                total: files.len(),
                name: e.name.clone(),
            });
            if let Err(error) = self.ingest_remote(&source.id, &dav, e, generation, force, report) {
                complete = false;
                report.error(format!("{}: {error}", e.name));
            }
        }
        if complete && !report.cancelled {
            report.missing += self.db()?.execute(
                "UPDATE locations SET available=0 WHERE source_id=?1 AND seen<>?2 AND available=1",
                params![source.id, generation],
            )? as u32;
        }
        self.db()?.execute(
            "UPDATE sources SET state=?1,last_scan=?2 WHERE id=?3",
            params![if complete && !report.cancelled { "online" } else { "partial" }, now_ms(), source.id],
        )?;
        progress(Progress {
            done: files.len(),
            total: files.len(),
            name: source.name.clone(),
        });
        Ok(())
    }

    fn ingest_remote(
        &self,
        source: &str,
        dav: &Arc<Dav>,
        e: &Entry,
        generation: &str,
        force: bool,
        report: &mut Report,
    ) -> Result<()> {
        let key = e.href.clone();
        let id = remote_id(source, &e.href);
        let prior: Option<(String, i64, String, bool)> = self
            .db()?
            .query_row(
                "SELECT l.track_id,l.size,l.modified,t.year_read FROM locations l JOIN tracks t ON t.id=l.track_id WHERE l.source_id=?1 AND l.path_key=?2",
                params![source, key],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?;
        if !force {
            if let Some((_, size, version, year_read)) = &prior {
                // Same size and ETag (or date): the file is not read again (once more for the year).
                if *year_read && *size == e.size as i64 && *version == e.version && !version.is_empty() {
                    self.db()?.execute(
                        "UPDATE locations SET available=1,seen=?1 WHERE source_id=?2 AND path_key=?3",
                        params![generation, source, key],
                    )?;
                    report.unchanged += 1;
                    return Ok(());
                }
            }
        }
        let ignored: Option<String> = self
            .db()?
            .query_row("SELECT hash FROM ignored_paths WHERE path_key=?", [&key], |r| r.get(0))
            .optional()?;
        if ignored.as_deref() == Some(id.as_str()) {
            report.ignored += 1;
            return Ok(());
        }
        let url = dav.url(&e.href)?;
        let reader = RemoteReader::new(dav.clone(), url, e.size, e.version.clone(), self.stream_cache());
        let file = Probe::new(BufReader::with_capacity(64 * 1024, reader))
            .guess_file_type()?
            .read()
            .context("Nie można odczytać danych audio")?;
        let properties = file.properties();
        let tag = file.primary_tag().or_else(|| file.first_tag());
        let wav = file.file_type() == FileType::Wav;
        let text = |v: Option<String>| riff_text(v.unwrap_or_default(), wav);
        let mut title = text(tag.and_then(|t| t.title()).map(|t| t.into_owned()));
        if title.is_empty() {
            title = Path::new(&e.name)
                .file_stem()
                .unwrap_or_default()
                .to_string_lossy()
                .into_owned();
        }
        let artist = text(tag.and_then(|t| t.artist()).map(|t| t.into_owned()));
        let album = text(tag.and_then(|t| t.album()).map(|t| t.into_owned()));
        let album_artist = text(tag.and_then(|t| t.get_string(ItemKey::AlbumArtist)).map(str::to_owned));
        let cover = match tag.and_then(|t| t.pictures().iter().find(|p| p.data().len() <= 4 * 1024 * 1024)) {
            Some(picture) => {
                let cover = hex(Sha256::digest(picture.data()));
                let target = self.root.join("artwork").join(&cover);
                if !target.exists() {
                    let temporary = target.with_extension("partial");
                    fs::write(&temporary, picture.data())?;
                    fs::rename(temporary, &target)?;
                }
                Some(cover)
            }
            None => None,
        };
        let format = match file.file_type() {
            FileType::Flac => "FLAC",
            FileType::Mpeg => "MP3",
            FileType::Mp4 => "M4A",
            FileType::Wav => "WAV",
            FileType::Aac => "AAC",
            FileType::Aiff => "AIFF",
            FileType::Opus => "OPUS",
            FileType::Vorbis => "OGG",
            _ => "AUDIO",
        };
        let duration = properties.duration().as_millis() as i64;
        let track_no = tag.and_then(|t| t.track()).unwrap_or(0);
        let disc_no = tag.and_then(|t| t.disk()).unwrap_or(0);
        let rate = properties.sample_rate().unwrap_or(0);
        // Lossy formats have no PCM bit depth; lofty reports none for them.
        let depth = properties.bit_depth().unwrap_or(0);
        let mut db = self.db()?;
        let tx = db.transaction()?;
        let exists: bool = tx.query_row("SELECT EXISTS(SELECT 1 FROM tracks WHERE id=?)", [&id], |r| r.get(0))?;
        if exists {
            tx.execute("UPDATE tracks SET title=?2,artist=?3,album=?4,album_artist=?5,file_name=?6,format=?7,size=?8,duration_ms=?9,track_number=?10,disc_number=?11,sample_rate=?12,bit_depth=?13,cover=?14 WHERE id=?1",
                params![id,title,artist,album,album_artist,e.name,format,e.size as i64,duration,track_no,disc_no,rate,depth,cover])?;
            crate::metadata::reindex(&tx, &id)?;
        } else {
            tx.execute("INSERT INTO tracks(id,title,artist,album,album_artist,file_name,format,size,duration_ms,track_number,disc_number,sample_rate,bit_depth,added_at,cover,liked) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,0)",
                params![id,title,artist,album,album_artist,e.name,format,e.size as i64,duration,track_no,disc_no,rate,depth,now_ms(),cover])?;
            tx.execute(
                "INSERT INTO tracks_search(track_id,text) VALUES(?1,?2)",
                params![id, search_key(&format!("{title} {artist} {album} {album_artist} {}", e.name))],
            )?;
        }
        let year=crate::catalog::tag_year(tag);
        tx.execute("UPDATE tracks SET year=?2,year_read=1 WHERE id=?1 AND (year<>?2 OR year_read=0)",params![id,year])?;
        tx.execute("INSERT INTO locations(source_id,path_key,path,track_id,size,modified,seen,available,display_name) VALUES(?1,?2,?3,?4,?5,?6,?7,1,?8) ON CONFLICT(source_id,path_key) DO UPDATE SET path=excluded.path,track_id=excluded.track_id,size=excluded.size,modified=excluded.modified,seen=excluded.seen,available=1,display_name=excluded.display_name",
            params![source,key,e.href,id,e.size as i64,e.version,generation,e.name])?;
        tx.commit()?;
        if prior.is_some() {
            report.updated += 1;
        } else {
            report.added += 1;
        }
        Ok(())
    }

    /// Opens a track for reading: a local or SMB file first, a WebDAV copy otherwise.
    pub fn open_audio(&self, id: &str) -> Result<AudioInput> {
        let local = self.audio_path(id);
        if let Ok(path) = &local {
            let file = fs::File::open(path).context("Nie można otworzyć pliku audio")?;
            let len = file.metadata()?.len();
            return Ok(AudioInput {
                reader: Box::new(file),
                len,
                name: path.file_name().unwrap_or_default().to_string_lossy().into_owned(),
            });
        }
        let remote: Vec<(String, String, i64, String, String)> = {
            let db = self.db()?;
            let mut stmt = db.prepare("SELECT l.source_id,l.path,l.size,l.modified,l.display_name FROM locations l JOIN sources s ON s.id=l.source_id WHERE l.track_id=?1 AND s.kind='webdav' ORDER BY l.available DESC")?;
            let rows = stmt
                .query_map([id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)))?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            rows
        };
        let mut last = None;
        match self.plex_input(id){
            Ok(Some(input))=>return Ok(input),Ok(None)=>{},Err(e)=>last=Some(e),
        }
        match self.jellyfin_input(id){
            Ok(Some(input))=>return Ok(input),
            Ok(None)=>{},
            Err(e)=>last=Some(e),
        }
        match self.subsonic_input(id) {
            Ok(Some(input)) => return Ok(input),
            Ok(None) => {}
            Err(e) => last = Some(e),
        }
        for (source, href, size, version, name) in remote {
            let attempt = (|| -> Result<AudioInput> {
                let config = self
                    .network_settings(&source)?
                    .ok_or_else(|| anyhow!("Brak ustawień źródła."))?;
                let dav = crate::sources::dav(Some(&source), &config)?;
                let url = dav.url(&href)?;
                Ok(AudioInput {
                    reader: Box::new(RemoteReader::new(dav, url, size as u64, version, self.stream_cache())),
                    len: size as u64,
                    name,
                })
            })();
            match attempt {
                Ok(input) => return Ok(input),
                Err(e) => last = Some(e),
            }
        }
        match (last, local) {
            (Some(e), _) => bail!("Źródło niedostępne. {e}"),
            (None, Err(e)) => Err(e),
            (None, Ok(_)) => unreachable!(),
        }
    }

    /// Cheap check used when a queue is handed to another device.
    pub fn check_playable(&self, id: &str) -> Result<()> {
        if self.audio_path(id).is_ok() {
            return Ok(());
        }
        let remote: bool = self.db()?.query_row(
            "SELECT EXISTS(SELECT 1 FROM locations l JOIN sources s ON s.id=l.source_id WHERE l.track_id=?1 AND s.kind IN ('webdav','subsonic','jellyfin','plex'))",
            [id],
            |r| r.get(0),
        )?;
        if remote {
            Ok(())
        } else {
            bail!("Plik jest niedostępny. Podłącz źródło i wykonaj ponowny skan.")
        }
    }
}

/// Songs per search3 page.
const PAGE: usize = 500;

impl Catalog {
    pub(crate) fn subsonic_client(&self, source: &str) -> Result<Arc<crate::subsonic::Subsonic>> {
        let config = self
            .network_settings(source)?
            .ok_or_else(|| anyhow!("Brak ustawień źródła."))?;
        crate::sources::subsonic(Some(source), &config)
    }

    /// Imports the server's library through its API (no folder rescans), then sends
    /// waiting favourites and applies the server's ones where nothing local is waiting.
    pub(crate) fn scan_subsonic(
        &self,
        source: &crate::catalog::Source,
        generation: &str,
        cancel: &AtomicBool,
        progress: &mut dyn FnMut(Progress),
        report: &mut Report,
    ) -> Result<()> {
        progress(Progress { done: 0, total: 0, name: format!("Łączenie z {}…", source.name) });
        let client = match self.subsonic_client(&source.id).and_then(|c| c.ping().map(|_| c)) {
            Ok(c) => c,
            Err(e) => {
                // Unreachable server: keep the collection, only the state changes.
                self.db()?.execute("UPDATE sources SET state='offline' WHERE id=?", [&source.id])?;
                report.offline_sources += 1;
                report.error(format!("{}: {e}", source.name));
                return Ok(());
            }
        };
        self.db()?.execute("UPDATE sources SET state='scanning' WHERE id=?", [&source.id])?;
        // Local changes first, so the server state read below already contains them.
        if let Err(e) = self.flush_pending(&source.id) {
            report.error(format!("{}: {e}", source.name));
        }
        let mut complete = true;
        let mut count = 0usize;
        let mut covers = std::collections::HashMap::<String, Option<String>>::new();
        let mut handle = |catalog: &Catalog, songs: Vec<crate::subsonic::Song>, report: &mut Report| -> Result<()> {
            for song in songs {
                if cancel.load(Ordering::Relaxed) {
                    report.cancelled = true;
                    return Ok(());
                }
                count += 1;
                progress(Progress { done: count, total: 0, name: song.title.clone() });
                let cover = match &song.cover {
                    Some(art) => match covers.get(art) {
                        Some(c) => c.clone(),
                        None => {
                            let c = catalog.remote_cover(&source.id, &client, art);
                            covers.insert(art.clone(), c.clone());
                            c
                        }
                    },
                    None => None,
                };
                if let Err(e) = catalog.upsert_song(&source.id, &song, cover, generation, report) {
                    report.error(format!("{}: {e}", song.title));
                }
            }
            Ok(())
        };
        let mut offset = 0;
        loop {
            if report.cancelled {
                break;
            }
            match client.songs(offset, PAGE) {
                Ok(page) if page.is_empty() => break,
                Ok(page) => {
                    offset += page.len();
                    handle(self, page, report)?;
                }
                Err(e) => {
                    complete = false;
                    report.error(format!("{}: {e}", source.name));
                    break;
                }
            }
        }
        if offset == 0 && complete && !report.cancelled {
            // Servers whose search3 does not list everything: walk the albums instead.
            if let Err(e) = client.songs_by_albums(|songs| handle(self, songs, report)) {
                complete = false;
                report.error(format!("{}: {e}", source.name));
            }
        }
        if complete && !report.cancelled {
            report.missing += self.db()?.execute(
                "UPDATE locations SET available=0 WHERE source_id=?1 AND seen<>?2 AND available=1",
                params![source.id, generation],
            )? as u32;
        }
        self.db()?.execute(
            "UPDATE sources SET state=?1,last_scan=?2 WHERE id=?3",
            params![if complete && !report.cancelled { "online" } else { "partial" }, now_ms(), source.id],
        )?;
        progress(Progress { done: count, total: count, name: source.name.clone() });
        Ok(())
    }

    /// Cover of an album/song, downloaded once per server art id.
    fn remote_cover(&self, source: &str, client: &crate::subsonic::Subsonic, art: &str) -> Option<String> {
        let known: Option<Option<String>> = self
            .db()
            .ok()?
            .query_row("SELECT cover FROM remote_art WHERE source_id=?1 AND art_id=?2", params![source, art], |r| r.get(0))
            .optional()
            .ok()?;
        if let Some(c) = known {
            return c;
        }
        let cover = client.cover(art, 600).ok().and_then(|bytes| {
            let cover = hex(Sha256::digest(&bytes));
            let target = self.root.join("artwork").join(&cover);
            if !target.exists() {
                let temporary = target.with_extension("partial");
                fs::write(&temporary, &bytes).ok()?;
                fs::rename(temporary, &target).ok()?;
            }
            Some(cover)
        });
        let _ = self.db().map(|db| {
            db.execute(
                "INSERT OR REPLACE INTO remote_art(source_id,art_id,cover) VALUES(?1,?2,?3)",
                params![source, art, cover],
            )
        });
        cover
    }

    fn upsert_song(
        &self,
        source: &str,
        song: &crate::subsonic::Song,
        cover: Option<String>,
        generation: &str,
        report: &mut Report,
    ) -> Result<()> {
        let id = remote_id(source, &song.id);
        let name = song.file_name();
        let mut db = self.db()?;
        let tx = db.transaction()?;
        let prior: Option<String> = tx
            .query_row("SELECT modified FROM locations WHERE source_id=?1 AND path_key=?2", params![source, song.id], |r| r.get(0))
            .optional()?;
        let exists: bool = tx.query_row("SELECT EXISTS(SELECT 1 FROM tracks WHERE id=?)", [&id], |r| r.get(0))?;
        let args = params![
            id, song.title, song.artist, song.album, song.album_artist, name, song.format(), song.size,
            song.duration_ms, song.track, song.disc, song.sample_rate, song.bit_depth(), cover
        ];
        if exists {
            tx.execute("UPDATE tracks SET title=?2,artist=?3,album=?4,album_artist=?5,file_name=?6,format=?7,size=?8,duration_ms=?9,track_number=?10,disc_number=?11,sample_rate=?12,bit_depth=?13,cover=COALESCE(?14,cover) WHERE id=?1", args)?;
            crate::metadata::reindex(&tx, &id)?;
        } else {
            tx.execute("INSERT INTO tracks(id,title,artist,album,album_artist,file_name,format,size,duration_ms,track_number,disc_number,sample_rate,bit_depth,cover,added_at,liked) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,0)",
                params![id, song.title, song.artist, song.album, song.album_artist, name, song.format(), song.size, song.duration_ms, song.track, song.disc, song.sample_rate, song.bit_depth(), cover, now_ms()])?;
            tx.execute(
                "INSERT INTO tracks_search(track_id,text) VALUES(?1,?2)",
                params![id, search_key(&format!("{} {} {} {} {name}", song.title, song.artist, song.album, song.album_artist))],
            )?;
        }
        // The server's favourite wins unless a local change is still waiting to be sent.
        let waiting: bool = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM pending_sync WHERE source_id=?1 AND kind='star' AND item=?2)",
            params![source, song.id],
            |r| r.get(0),
        )?;
        if !waiting {
            tx.execute("UPDATE tracks SET liked=?1 WHERE id=?2", params![song.starred, id])?;
        }
        tx.execute("INSERT INTO locations(source_id,path_key,path,track_id,size,modified,seen,available,display_name) VALUES(?1,?2,?2,?3,?4,?5,?6,1,?7) ON CONFLICT(source_id,path_key) DO UPDATE SET track_id=excluded.track_id,size=excluded.size,modified=excluded.modified,seen=excluded.seen,available=1,display_name=excluded.display_name",
            params![source, song.id, id, song.size, song.version(), generation, name])?;
        tx.commit()?;
        match prior {
            None => report.added += 1,
            Some(v) if v == song.version() => report.unchanged += 1,
            Some(_) => report.updated += 1,
        }
        Ok(())
    }

    /// Sends waiting favourites and plays. Stops at the first network error and keeps the rest.
    pub fn flush_pending(&self, source: &str) -> Result<usize> {
        if self.network_settings(source)?.is_some_and(|c|c.protocol=="plex"){
            let _guard=PLEX_SYNC.lock().unwrap_or_else(|e|e.into_inner());
            return self.flush_plex_locked(source);
        }
        if self.network_settings(source)?.is_some_and(|c|c.protocol=="jellyfin"){
            let _guard=JELLYFIN_SYNC.lock().unwrap_or_else(|e|e.into_inner());
            return self.flush_jellyfin_locked(source);
        }
        let rows: Vec<(i64, String, String, String, i64)> = {
            let db = self.db()?;
            let mut stmt = db.prepare("SELECT id,kind,item,value,created FROM pending_sync WHERE source_id=?1 ORDER BY id")?;
            let rows = stmt
                .query_map([source], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)))?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            rows
        };
        if rows.is_empty() {
            return Ok(0);
        }
        let client = self.subsonic_client(source)?;
        let mut sent = 0;
        for (row, kind, item, value, created) in rows {
            let result = match kind.as_str() {
                "star" => client.star(&item, value == "1"),
                "scrobble" => client.scrobble(&item, created),
                _ => Ok(()),
            };
            match result {
                Ok(()) => {
                    self.db()?.execute("DELETE FROM pending_sync WHERE id=?", [row])?;
                    sent += 1;
                }
                // The song is gone on the server: nothing to retry.
                Err(e) if e.to_string() == "Nie znaleziono na serwerze." => {
                    self.db()?.execute("DELETE FROM pending_sync WHERE id=?", [row])?;
                }
                Err(e) => return Err(e),
            }
        }
        Ok(sent)
    }

    /// A finished play. Music servers get a scrobble (now or when reachable again).
    pub fn played(&self, id: &str) -> Result<()> {
        let remote: Vec<(String, String)> = {
            let db = self.db()?;
            let mut stmt = db.prepare("SELECT l.source_id,l.path FROM locations l JOIN sources s ON s.id=l.source_id WHERE l.track_id=?1 AND s.kind IN ('subsonic','plex')")?;
            let rows = stmt.query_map([id], |r| Ok((r.get(0)?, r.get(1)?)))?.collect::<rusqlite::Result<Vec<_>>>()?;
            rows
        };
        for (source, song) in remote {
            self.db()?.execute(
                "INSERT INTO pending_sync(source_id,kind,item,value,created) VALUES(?1,'scrobble',?2,'',?3)",
                params![source, song, now_ms()],
            )?;
            let _ = self.flush_pending(&source);
        }
        Ok(())
    }

    pub(crate) fn subsonic_input(&self, id: &str) -> Result<Option<AudioInput>> {
        let row: Option<(String, String, i64, String)> = self
            .db()?
            .query_row("SELECT l.source_id,l.path,l.size,l.display_name FROM locations l JOIN sources s ON s.id=l.source_id WHERE l.track_id=?1 AND s.kind='subsonic' ORDER BY l.available DESC LIMIT 1", [id], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))
            .optional()?;
        let Some((source, song, size, name)) = row else { return Ok(None) };
        let client = self.subsonic_client(&source)?;
        // Original file, never re-encoded on the PC (wired or Wi-Fi network).
        let stream = crate::subsonic::SongStream { client, id: song, transcode: None };
        Ok(Some(AudioInput {
            reader: Box::new(RemoteReader::from_source(Arc::new(stream), size.max(0) as u64, self.stream_cache())),
            len: size.max(0) as u64,
            name,
        }))
    }
}


// Serialize Jellyfin scans and outgoing favorites so a stale catalog page
// cannot overwrite a local change whose pending row was just acknowledged.
static JELLYFIN_SYNC:std::sync::Mutex<()>=std::sync::Mutex::new(());
impl Catalog{
    fn flush_jellyfin_locked(&self,source:&str)->Result<usize>{
        let rows:Vec<(i64,String,String)>={
            let db=self.db()?;
            let mut stmt=db.prepare("SELECT id,item,value FROM pending_sync WHERE source_id=?1 AND kind='star' ORDER BY id LIMIT 200")?;
            let rows=stmt.query_map([source],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?)))?.collect::<rusqlite::Result<Vec<_>>>()?;
            rows
        };
        if rows.is_empty(){return Ok(0);}
        let client=self.jellyfin_client(source)?;
        let mut sent=0;
        for (row,item,value) in rows{
            // A rapid second click may already have replaced this row.
            if !self.db()?.query_row("SELECT EXISTS(SELECT 1 FROM pending_sync WHERE id=?)",[row],|r|r.get::<_,bool>(0))?{continue;}
            client.favorite(&item,value=="1")?;
            self.db()?.execute("DELETE FROM pending_sync WHERE id=?",[row])?;
            sent+=1;
        }
        Ok(sent)
    }
    pub(crate) fn jellyfin_client(&self,id:&str)->Result<Arc<crate::jellyfin::Jellyfin>>{
        let config=self.network_settings(id)?.ok_or_else(||anyhow!("Missing Jellyfin settings"))?;
        anyhow::ensure!(config.protocol=="jellyfin","Wrong source protocol");
        crate::sources::jellyfin(Some(id),&config)
    }
    fn jellyfin_input(&self,id:&str)->Result<Option<AudioInput>>{
        let row:Option<(String,String,i64,String)>=self.db()?.query_row(
            "SELECT l.source_id,l.path,l.size,l.display_name FROM locations l JOIN sources s ON s.id=l.source_id WHERE l.track_id=?1 AND s.kind='jellyfin' AND l.available=1 ORDER BY l.source_id LIMIT 1",
            [id],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?))).optional()?;
        let Some((source,item,size,name))=row else{return Ok(None);};
        let reader=self.jellyfin_client(&source)?.stream(&item,size.max(0) as u64)?;
        let len=reader.len();
        Ok(Some(AudioInput{reader:Box::new(reader),len,name}))
    }
    pub(crate) fn scan_jellyfin(&self,source:&crate::catalog::Source,generation:&str,cancel:&AtomicBool,
        progress:&mut dyn FnMut(Progress),report:&mut Report)->Result<()>{
        let _guard=JELLYFIN_SYNC.lock().unwrap_or_else(|e|e.into_inner());
        progress(Progress{done:0,total:0,name:source.name.clone()});
        let client=match self.jellyfin_client(&source.id).and_then(|c|c.ping().map(|_|c)){
            Ok(c)=>c,
            Err(e)=>{
                self.db()?.execute("UPDATE sources SET state='offline' WHERE id=?", [&source.id])?;
                report.offline_sources+=1;report.error(format!("{}: {e}",source.name));return Ok(());
            }
        };
        self.db()?.execute("UPDATE sources SET state='scanning' WHERE id=?", [&source.id])?;
        if let Err(e)=self.flush_jellyfin_locked(&source.id){report.error(format!("{}: {e}",source.name));}
        let mut seen=std::collections::HashSet::new();
        let mut covers=std::collections::HashMap::<String,Option<String>>::new();
        let mut offset=0usize;
        let mut expected_total=None;
        let result=(||->Result<()>{
            loop{
                if cancel.load(Ordering::Relaxed){report.cancelled=true;break;}
                let (tracks,raw,total)=client.page(offset)?;
                anyhow::ensure!(expected_total.is_none_or(|t|t==total),"Jellyfin catalog changed during scan");
                expected_total=Some(total);
                anyhow::ensure!(tracks.len()==raw&&offset+raw<=total,"Incomplete Jellyfin page");
                if raw==0{
                    anyhow::ensure!(offset==total,"Premature Jellyfin page end");break;
                }
                for song in tracks{
                    if cancel.load(Ordering::Relaxed){report.cancelled=true;break;}
                    anyhow::ensure!(seen.insert(song.id.clone()),"Repeated Jellyfin item");
                    let cover=song.artwork.as_ref().and_then(|art|{
                        if let Some(c)=covers.get(art){return c.clone();}
                        let c=self.jellyfin_cover(&source.id,&client,art);
                        covers.insert(art.clone(),c.clone());c
                    });
                    self.upsert_jellyfin(&source.id,&song,cover,generation,report)?;
                    progress(Progress{done:seen.len(),total,name:song.title.clone()});
                }
                if report.cancelled{break;}
                offset+=raw;
                if offset==total{break;}
            }
            if cancel.load(Ordering::Relaxed){report.cancelled=true;}
            if !report.cancelled{
                report.missing+=self.db()?.execute("UPDATE locations SET available=0 WHERE source_id=?1 AND seen<>?2 AND available=1",
                    params![source.id,generation])? as u32;
            }
            Ok(())
        })();
        let complete=result.is_ok()&&!report.cancelled;
        if let Err(e)=result{report.error(format!("{}: {e}",source.name));}
        self.db()?.execute("UPDATE sources SET state=?1,last_scan=?2 WHERE id=?3",
            params![if complete{"online"}else{"partial"},now_ms(),source.id])?;
        progress(Progress{done:seen.len(),total:expected_total.unwrap_or(seen.len()),name:source.name.clone()});
        Ok(())
    }
    fn jellyfin_cover(&self,source:&str,client:&crate::jellyfin::Jellyfin,art:&str)->Option<String>{
        let known:Option<String>=self.db().ok()?.query_row(
            "SELECT cover FROM remote_art WHERE source_id=?1 AND art_id=?2",params![source,art],|r|r.get(0)).optional().ok().flatten();
        if let Some(ref hash)=known{
            if !hash.is_empty()&&self.root.join("artwork").join(hash).is_file(){return known;}
        }
        let bytes=client.artwork(art).ok()?;
        let hash=hex(Sha256::digest(&bytes));
        let target=self.root.join("artwork").join(&hash);
        if !target.exists(){
            let tmp=target.with_extension("partial");
            fs::write(&tmp,&bytes).ok()?;fs::rename(tmp,&target).ok()?;
        }
        self.db().ok()?.execute("INSERT OR REPLACE INTO remote_art(source_id,art_id,cover) VALUES(?1,?2,?3)",params![source,art,hash]).ok()?;
        Some(hash)
    }
    fn upsert_jellyfin(&self,source:&str,song:&crate::jellyfin::Track,cover:Option<String>,generation:&str,report:&mut Report)->Result<()>{
        let id=remote_id(source,&song.id);
        let suffix=match song.format.as_str(){"FLAC"=>"flac","ALAC"=>"m4a","MP3"=>"mp3","AAC"=>"aac","OPUS"=>"opus","OGG"=>"ogg","WAV"=>"wav","AIFF"=>"aiff",_=>"audio"};
        let name=format!("{}.{}",if song.title.is_empty(){&song.id}else{&song.title},suffix);
        let size=i64::try_from(song.size)?;
        let duration=i64::try_from(song.duration_ms)?;
        let version=format!("{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}",size,duration,song.format,song.title,song.artist,song.album,song.album_artist,song.year,song.track,song.disc,song.favorite);
        let mut db=self.db()?;
        let tx=db.transaction()?;
        let prior:Option<String>=tx.query_row("SELECT modified FROM locations WHERE source_id=?1 AND path_key=?2",params![source,song.id],|r|r.get(0)).optional()?;
        // Preserve pending local changes; pull server favorites only when known.
        tx.execute("INSERT INTO tracks(id,title,artist,album,album_artist,file_name,format,size,duration_ms,track_number,disc_number,sample_rate,bit_depth,cover,added_at,liked,year) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17) ON CONFLICT(id) DO UPDATE SET title=excluded.title,artist=excluded.artist,album=excluded.album,album_artist=excluded.album_artist,file_name=excluded.file_name,format=excluded.format,size=excluded.size,duration_ms=excluded.duration_ms,track_number=excluded.track_number,disc_number=excluded.disc_number,sample_rate=excluded.sample_rate,bit_depth=excluded.bit_depth,cover=COALESCE(excluded.cover,tracks.cover),year=excluded.year",
            params![id,song.title,song.artist,song.album,song.album_artist,name,song.format,size,duration,song.track,song.disc,song.sample_rate,song.bit_depth,cover,now_ms(),song.favorite,song.year])?;
        crate::metadata::reindex(&tx,&id)?;
        if song.favorite_known{
            tx.execute("UPDATE tracks SET liked=?1 WHERE id=?2 AND NOT EXISTS(SELECT 1 FROM pending_sync WHERE source_id=?3 AND kind='star' AND item=?4)",
                params![song.favorite,id,source,song.id])?;
        }
        tx.execute("INSERT INTO locations(source_id,path_key,path,track_id,size,modified,seen,available,display_name) VALUES(?1,?2,?2,?3,?4,?5,?6,1,?7) ON CONFLICT(source_id,path_key) DO UPDATE SET track_id=excluded.track_id,size=excluded.size,modified=excluded.modified,seen=excluded.seen,available=1,display_name=excluded.display_name",
            params![source,song.id,id,size,version,generation,name])?;
        tx.commit()?;
        match prior{None=>report.added+=1,Some(v) if v==version=>report.unchanged+=1,Some(_)=>report.updated+=1}
        Ok(())
    }
}

static PLEX_SYNC:std::sync::Mutex<()>=std::sync::Mutex::new(());
impl Catalog{
    fn flush_plex_locked(&self,source:&str)->Result<usize>{
        let rows:Vec<(i64,String,String,String,i64)>={
            let db=self.db()?;let mut stmt=db.prepare("SELECT id,kind,item,value,created FROM pending_sync WHERE source_id=?1 ORDER BY id LIMIT 200")?;
            let rows=stmt.query_map([source],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?,r.get(4)?)))?.collect::<rusqlite::Result<_>>()?;rows
        };
        if rows.is_empty(){return Ok(0);}
        let client=self.plex_client(source)?;let mut sent=0;
        for(row,kind,item,value,created)in rows{
            if !self.db()?.query_row("SELECT EXISTS(SELECT 1 FROM pending_sync WHERE id=?)",[row],|r|r.get::<_,bool>(0))?{continue;}
            if kind=="star"{
                let rating=client.favorite(&item,value=="1")?;
                let mut db=self.db()?;let tx=db.transaction()?;
                if let Some(rating)=rating{
                    tx.execute("INSERT INTO plex_user_state(source_id,item,rating) VALUES(?1,?2,?3) ON CONFLICT(source_id,item) DO UPDATE SET rating=excluded.rating",params![source,item,rating])?;
                }
                tx.execute("DELETE FROM pending_sync WHERE id=?",[row])?;tx.commit()?;sent+=1;
            }else if kind=="scrobble"{
                // No idempotency key or historical timestamp in this endpoint.
                // Drop stale plays; never retry a dispatched, ambiguous write.
                self.db()?.execute("DELETE FROM pending_sync WHERE id=?",[row])?;
                if now_ms().saturating_sub(created)<=600_000{client.scrobble(&item)?;sent+=1;}
            }
        }
        Ok(sent)
    }
    pub(crate) fn plex_client(&self,id:&str)->Result<Arc<crate::plex::Plex>>{
        let config=self.network_settings(id)?.ok_or_else(||anyhow!("Missing Plex settings"))?;
        anyhow::ensure!(config.protocol=="plex","Wrong source protocol");
        crate::sources::plex(Some(id),&config)
    }
    fn plex_input(&self,id:&str)->Result<Option<AudioInput>>{
        let row:Option<(String,String,i64,String)>=self.db()?.query_row("SELECT l.source_id,l.path,l.size,l.display_name FROM locations l JOIN sources s ON s.id=l.source_id WHERE l.track_id=?1 AND s.kind='plex' AND l.available=1 ORDER BY l.source_id LIMIT 1",[id],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?))).optional()?;
        let Some((source,item,size,name))=row else{return Ok(None);};
        let client=self.plex_client(&source)?;
        let song=client.track(&item)?;
        let reader=client.stream(&song.part,size.max(0) as u64)?;
        let len=reader.len();Ok(Some(AudioInput{reader:Box::new(reader),len,name}))
    }
    pub(crate) fn scan_plex(&self,source:&crate::catalog::Source,generation:&str,cancel:&AtomicBool,
        progress:&mut dyn FnMut(Progress),report:&mut Report)->Result<()>{
        let _guard=PLEX_SYNC.lock().unwrap_or_else(|e|e.into_inner());
        progress(Progress{done:0,total:0,name:source.name.clone()});
        let (client,sections)=match self.plex_client(&source.id).and_then(|c|c.sections().map(|s|(c,s))){
            Ok(v)=>v,Err(e)=>{
                self.db()?.execute("UPDATE sources SET state='offline' WHERE id=?",[&source.id])?;
                report.offline_sources+=1;report.error(format!("{}: {e}",source.name));return Ok(());
            }
        };
        self.db()?.execute("UPDATE sources SET state='scanning' WHERE id=?",[&source.id])?;
        if let Err(e)=self.flush_plex_locked(&source.id){report.error(format!("{}: Plex sync: {e}",source.name));}
        let mut seen=std::collections::HashSet::new();
        let mut covers=std::collections::HashMap::<String,Option<String>>::new();
        let mut complete=true;
        let result=(||->Result<()>{
            for section in sections{
                let mut offset=0usize;let mut expected=None;
                loop{
                    if cancel.load(Ordering::Relaxed){report.cancelled=true;return Ok(());}
                    let (tracks,raw,total)=client.page(&section.id,offset)?;
                    anyhow::ensure!(expected.is_none_or(|n|n==total)&&offset+raw<=total,"Plex library changed during scan");
                    expected=Some(total);if raw!=tracks.len(){complete=false;}
                    for (i,song) in tracks.into_iter().enumerate(){
                        if cancel.load(Ordering::Relaxed){report.cancelled=true;return Ok(());}
                        anyhow::ensure!(seen.insert(song.id.clone()),"Duplicate Plex track");
                        let cover=song.artwork.as_ref().and_then(|art|{
                            if let Some(c)=covers.get(art){return c.clone();}
                            let c=self.plex_cover(&source.id,&client,art);covers.insert(art.clone(),c.clone());c
                        });
                        self.upsert_plex(&source.id,&song,cover,generation,report)?;
                        progress(Progress{done:offset+i+1,total,name:format!("{} · {}",section.name,song.title)});
                    }
                    offset+=raw;if offset==total{break;}
                    anyhow::ensure!(raw>0,"Premature Plex page end");
                }
            }
            if cancel.load(Ordering::Relaxed){report.cancelled=true;}
            if complete&&!report.cancelled{
                report.missing+=self.db()?.execute("UPDATE locations SET available=0 WHERE source_id=?1 AND seen<>?2 AND available=1",params![source.id,generation])? as u32;
            }
            Ok(())
        })();
        let online=complete&&result.is_ok()&&!report.cancelled;
        if let Err(e)=result{report.error(format!("{}: {e}",source.name));}
        if !complete{report.error(format!("{}: unsupported Plex versions; existing library preserved",source.name));}
        self.db()?.execute("UPDATE sources SET state=?1,last_scan=?2 WHERE id=?3",params![if online{"online"}else{"partial"},now_ms(),source.id])?;
        progress(Progress{done:seen.len(),total:seen.len(),name:source.name.clone()});Ok(())
    }
    fn plex_cover(&self,source:&str,client:&crate::plex::Plex,art:&str)->Option<String>{
        let known:Option<String>=self.db().ok()?.query_row(
            "SELECT cover FROM remote_art WHERE source_id=?1 AND art_id=?2",params![source,art],|r|r.get(0)).optional().ok().flatten();
        if let Some(ref hash)=known{
            if !hash.is_empty()&&self.root.join("artwork").join(hash).is_file(){return known;}
        }
        let bytes=client.artwork(art).ok()?;
        let hash=hex(Sha256::digest(&bytes));
        let target=self.root.join("artwork").join(&hash);
        if !target.exists(){
            let tmp=target.with_extension("partial");
            fs::write(&tmp,&bytes).ok()?;fs::rename(tmp,&target).ok()?;
        }
        self.db().ok()?.execute("INSERT OR REPLACE INTO remote_art(source_id,art_id,cover) VALUES(?1,?2,?3)",params![source,art,hash]).ok()?;
        Some(hash)
    }
    fn upsert_plex(&self,source:&str,song:&crate::plex::Track,cover:Option<String>,generation:&str,report:&mut Report)->Result<()>{
        let id=remote_id(source,&song.id);
        let suffix=match song.format.as_str(){"FLAC"=>"flac","ALAC"=>"m4a","MP3"=>"mp3","AAC"=>"aac","OPUS"=>"opus","OGG"=>"ogg","WAV"=>"wav","AIFF"=>"aiff",_=>"audio"};
        let name=format!("{}.{}",if song.title.is_empty(){&song.id}else{&song.title},suffix);
        let size=i64::try_from(song.size)?;
        let duration=i64::try_from(song.duration_ms)?;
        let mut media=song.clone();media.user_rating=None;media.view_count=None;media.last_viewed_at=None;
        let version=hex(Sha256::digest(format!("{:?}",media).as_bytes()));
        let mut db=self.db()?;
        let tx=db.transaction()?;
        let prior:Option<String>=tx.query_row("SELECT modified FROM locations WHERE source_id=?1 AND path_key=?2",params![source,song.id],|r|r.get(0)).optional()?;
        // Preserve pending local changes; pull server favorites only when known.
        tx.execute("INSERT INTO tracks(id,title,artist,album,album_artist,file_name,format,size,duration_ms,track_number,disc_number,sample_rate,bit_depth,cover,added_at,liked,year) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17) ON CONFLICT(id) DO UPDATE SET title=excluded.title,artist=excluded.artist,album=excluded.album,album_artist=excluded.album_artist,file_name=excluded.file_name,format=excluded.format,size=excluded.size,duration_ms=excluded.duration_ms,track_number=excluded.track_number,disc_number=excluded.disc_number,sample_rate=excluded.sample_rate,bit_depth=excluded.bit_depth,cover=COALESCE(excluded.cover,tracks.cover),year=excluded.year",
            params![id,song.title,song.artist,song.album,song.album_artist,name,song.format,size,duration,song.track,song.disc,song.sample_rate,song.bit_depth,cover,now_ms(),false,song.year])?;
        let old_rating:Option<f64>=tx.query_row("SELECT rating FROM plex_user_state WHERE source_id=?1 AND item=?2",params![source,song.id],|r|r.get::<_,Option<f64>>(0)).optional()?.flatten();
        if let Some(rating)=song.user_rating{
            if (rating==10.0&&old_rating!=Some(10.0))||(rating==0.0&&old_rating==Some(10.0)){
                tx.execute("UPDATE tracks SET liked=?1 WHERE id=?2 AND NOT EXISTS(SELECT 1 FROM pending_sync WHERE source_id=?3 AND kind='star' AND item=?4)",params![rating==10.0,id,source,song.id])?;
            }
        }
        tx.execute("INSERT INTO plex_user_state(source_id,item,rating,view_count,last_viewed_at) VALUES(?1,?2,?3,?4,?5) ON CONFLICT(source_id,item) DO UPDATE SET rating=COALESCE(excluded.rating,plex_user_state.rating),view_count=COALESCE(excluded.view_count,plex_user_state.view_count),last_viewed_at=COALESCE(excluded.last_viewed_at,plex_user_state.last_viewed_at)",
            params![source,song.id,song.user_rating,song.view_count.and_then(|v|i64::try_from(v).ok()),song.last_viewed_at.and_then(|v|i64::try_from(v).ok())])?;
        crate::metadata::reindex(&tx,&id)?;
        tx.execute("INSERT INTO locations(source_id,path_key,path,track_id,size,modified,seen,available,display_name) VALUES(?1,?2,?2,?3,?4,?5,?6,1,?7) ON CONFLICT(source_id,path_key) DO UPDATE SET track_id=excluded.track_id,size=excluded.size,modified=excluded.modified,seen=excluded.seen,available=1,display_name=excluded.display_name",
            params![source,song.id,id,size,version,generation,name])?;
        tx.commit()?;
        match prior{None=>report.added+=1,Some(v) if v==version=>report.unchanged+=1,Some(_)=>report.updated+=1}
        Ok(())
    }
}
