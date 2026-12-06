pub mod catalog;
pub mod secrets;
pub mod smb;
pub mod sources;
pub mod webdav;
pub mod remote_scan;
pub mod subsonic;
pub mod playlist_sync;
pub mod downloads;
pub mod server;
mod lyrics_lookup;

pub mod metadata;

pub mod audio;

pub mod airplay;
pub mod artist_photos;
pub mod settings;
pub mod network;
pub mod cast;
pub mod radio;
pub mod shop;
pub mod spotify;
pub mod store_art;

pub mod ingest;

pub mod transfer;

// Experimental connector, not advertised as a source until playback is wired.
#[allow(dead_code)]
mod jellyfin;

#[allow(dead_code)]
mod plex;
