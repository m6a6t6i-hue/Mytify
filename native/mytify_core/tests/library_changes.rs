//! What happens to the library when files or servers change behind Mytify's back.
use lofty::{config::WriteOptions, prelude::*, probe::Probe, tag::ItemKey};
use mytify_core::{
    audio::{Action, Player},
    catalog::{Catalog, ScanRequest},
    sources::NetworkConfig,
    transfer::Transfer,
};
use serde_json::json;
use std::{
    fs,
    path::{Path, PathBuf},
    sync::{atomic::AtomicBool, Arc},
    time::{Duration, Instant},
};

fn fixture(name: &str) -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR")).join("../../test/fixtures").join(name)
}
fn retag(path: &Path, title: &str, date: Option<&str>) {
    let mut file = Probe::open(path).unwrap().read().unwrap();
    let tag = file.primary_tag_mut().unwrap();
    tag.set_title(title.into());
    if let Some(d) = date {
        tag.insert_text(ItemKey::RecordingDate, d.into());
    }
    tag.save_to_path(path, WriteOptions::default()).unwrap();
}
fn scan(catalog: &Catalog, dir: &Path) {
    let request = ScanRequest { paths: vec![dir.to_string_lossy().into()], folder: true, ..Default::default() };
    catalog.scan(request, &AtomicBool::new(false), |_| {}).unwrap();
}
fn rescan(catalog: &Catalog) {
    let request = ScanRequest { source_id: Some("all".into()), ..Default::default() };
    catalog.scan(request, &AtomicBool::new(false), |_| {}).unwrap();
}
fn only_id(catalog: &Catalog) -> String {
    let tracks = catalog.tracks().unwrap();
    assert_eq!(tracks.len(), 1);
    tracks[0].id.clone()
}

#[test]
fn tags_edited_elsewhere_keep_playlists_heart_and_date() {
    let (data, music) = (tempfile::tempdir().unwrap(), tempfile::tempdir().unwrap());
    let file = music.path().join("a.flac");
    fs::copy(fixture("sample.flac"), &file).unwrap();
    let original = fs::read(&file).unwrap();
    let catalog = Arc::new(Catalog::open(data.path()).unwrap());
    scan(&catalog, music.path());
    let transfer = Transfer::new(catalog.clone()).unwrap();
    let first = only_id(&catalog);
    let added = catalog.tracks().unwrap()[0].added_at;
    catalog.like(&first, true).unwrap();
    transfer.command(json!({"action":"playlistSave","name":"P","ids":[first]})).unwrap();
    // Twice before the playlists are read again, then once more after.
    for title in ["Nowy", "Nowszy wariant", "Trzeci"] {
        std::thread::sleep(Duration::from_millis(20));
        retag(&file, title, None);
        rescan(&catalog);
        if title == "Nowy" {
            continue;
        }
        let now = only_id(&catalog);
        assert_ne!(now, first);
        let track = &catalog.tracks().unwrap()[0];
        assert!(track.liked);
        assert_eq!(track.added_at, added);
        assert_eq!(transfer.playlist_entries()[0].2, vec![now]);
    }
    // Back to the first content: no loop, the playlist still has the song.
    std::thread::sleep(Duration::from_millis(20));
    fs::write(&file, original).unwrap();
    rescan(&catalog);
    assert_eq!(only_id(&catalog), first);
    assert_eq!(Transfer::new(catalog).unwrap().playlist_entries()[0].2, vec![first]);
}

#[test]
fn another_copy_keeps_the_playlist_entry() {
    let (data, music) = (tempfile::tempdir().unwrap(), tempfile::tempdir().unwrap());
    for name in ["a.flac", "b.flac"] {
        fs::copy(fixture("sample.flac"), music.path().join(name)).unwrap();
    }
    let catalog = Arc::new(Catalog::open(data.path()).unwrap());
    scan(&catalog, music.path());
    let transfer = Transfer::new(catalog.clone()).unwrap();
    let id = only_id(&catalog);
    transfer.command(json!({"action":"playlistSave","name":"P","ids":[id]})).unwrap();
    std::thread::sleep(Duration::from_millis(20));
    retag(&music.path().join("a.flac"), "Inny", None);
    rescan(&catalog);
    assert_eq!(catalog.tracks().unwrap().len(), 2);
    assert_eq!(transfer.playlist_entries()[0].2, vec![id]);
}

#[test]
fn libraries_from_before_the_year_get_it() {
    let (data, music) = (tempfile::tempdir().unwrap(), tempfile::tempdir().unwrap());
    let file = music.path().join("a.flac");
    fs::copy(fixture("sample.flac"), &file).unwrap();
    retag(&file, "X", Some("1995-04-01"));
    let catalog = Catalog::open(data.path()).unwrap();
    scan(&catalog, music.path());
    assert_eq!(catalog.tracks().unwrap()[0].year, 1995);
    drop(catalog);
    let old = |sql: &str| rusqlite::Connection::open(data.path().join("catalog.sqlite3")).unwrap().execute_batch(sql).unwrap();
    // Before 0.30.22, and as 0.30.22-24 left it: a year column that nothing filled.
    for sql in [
        "ALTER TABLE tracks DROP COLUMN year_read; ALTER TABLE tracks DROP COLUMN year;",
        "ALTER TABLE tracks DROP COLUMN year_read; UPDATE tracks SET year=0;",
    ] {
        old(sql);
        let catalog = Catalog::open(data.path()).unwrap();
        assert_eq!(catalog.tracks().unwrap()[0].year, 0);
        rescan(&catalog);
        assert_eq!(catalog.tracks().unwrap()[0].year, 1995);
        assert_eq!(catalog.fill_missing_years(None, &AtomicBool::new(false), &mut |_| {}).unwrap(), 0);
    }
}

/// A library with one local file and [count] songs that live only on the server at [url].
fn with_server(data: &Path, music: &Path, url: &str, count: usize) -> (Arc<Catalog>, Vec<String>) {
    fs::copy(fixture("sample.flac"), music.join("a.flac")).unwrap();
    let catalog = Arc::new(Catalog::open(data).unwrap());
    scan(&catalog, music);
    let mut ids = vec![only_id(&catalog)];
    let config = NetworkConfig { protocol: "subsonic".into(), url: url.into(), user: "u".into(), password: Some("p".into()), ..Default::default() };
    let source = catalog.save_network_source(None, &config).unwrap();
    let db = rusqlite::Connection::open(data.join("catalog.sqlite3")).unwrap();
    for i in 0..count {
        let id = format!("{:064x}", i + 1);
        db.execute("INSERT INTO tracks(id,title,artist,album,album_artist,file_name,format,size,duration_ms,track_number,disc_number,sample_rate,bit_depth,added_at) VALUES(?1,'r','a','b','c','r.flac','FLAC',1000000,200000,1,1,44100,16,1)", [&id]).unwrap();
        db.execute("INSERT INTO locations(source_id,path_key,path,track_id,size,modified,seen,available,display_name) VALUES(?1,?2,?2,?3,1000000,'','',1,'r.flac')", rusqlite::params![source, format!("s{i}"), id]).unwrap();
        ids.push(id);
    }
    db.execute("UPDATE sources SET state='online'", []).unwrap();
    (catalog, ids)
}

#[test]
fn the_phone_is_offered_only_songs_with_a_file() {
    let (data, music) = (tempfile::tempdir().unwrap(), tempfile::tempdir().unwrap());
    let (catalog, ids) = with_server(data.path(), music.path(), "http://127.0.0.1:9", 1);
    assert_eq!(catalog.tracks().unwrap().len(), 2);
    assert_eq!(catalog.file_backed().unwrap().into_iter().collect::<Vec<_>>(), vec![ids[0].clone()]);
}

/// A server that takes the connection and never answers must not freeze the player.
#[test]
#[cfg(debug_assertions)]
fn a_silent_server_leaves_the_controls_alive() {
    let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let port = listener.local_addr().unwrap().port();
    std::thread::spawn(move || {
        let mut open = Vec::new();
        for socket in listener.incoming() {
            open.push(socket);
        }
    });
    let (data, music) = (tempfile::tempdir().unwrap(), tempfile::tempdir().unwrap());
    let (catalog, ids) = with_server(data.path(), music.path(), &format!("http://127.0.0.1:{port}"), 5);
    let player = Player::new(catalog, true, None);
    let quick = |action: Action| {
        let started = Instant::now();
        player.command(action).unwrap();
        assert!(started.elapsed() < Duration::from_secs(1), "{:?}", started.elapsed());
    };
    quick(Action::Load { ids: ids.clone(), index: 0 });
    // The local song plays out while the reader is stuck on the next one.
    std::thread::sleep(Duration::from_millis(2500));
    quick(Action::Pause);
    quick(Action::Play);
    quick(Action::Volume { value: 30.0 });
    quick(Action::Next);
    quick(Action::Stop);
    // Straight to another queue: the abandoned reader must not touch it.
    quick(Action::Load { ids: vec![ids[0].clone()], index: 0 });
    let deadline = Instant::now() + Duration::from_secs(5);
    while player.state().rendered_frames == 0 || player.state().buffering {
        assert!(Instant::now() < deadline);
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(player.state().error.is_none());
}
