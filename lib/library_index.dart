import 'model.dart';
import 'playlists.dart';
import 'l10n.dart';

/// One album as the user sees it. Grouping matches Track.albumKey and Android Auto.
class AlbumGroup {
  final String key, title, artist;
  final List<Track> tracks;
  AlbumGroup(this.key, this.title, this.artist, this.tracks);
  late final Track art = tracks.where((t) => t.cover != null).firstOrNull ?? tracks.first;
  late final int addedAt = tracks.fold(0, (m, t) => t.addedAt > m ? t.addedAt : m);
  late final int durationMs = tracks.fold(0, (m, t) => m + t.durationMs);
  late final bool available = tracks.any((t) => t.available);
  late final bool playableSoon = tracks.any((t) => t.playableSoon);
  late final bool singleArtist =
      tracks.map((t) => albumGroupingPart(t.artist)).toSet().length <= 1;
  List<Track> get playable => tracks.where((t) => t.available).toList();
  late final String artistKey = LibraryIndex.artistKeyOf(artist);
  String? get quality => qualityLabel(tracks);
}

class ArtistGroup {
  final String key, name;
  final List<AlbumGroup> albums = [];
  final List<Track> tracks = [];
  ArtistGroup(this.key, this.name);
  late final Track? art =
      albums.map((a) => a.art).where((t) => t.cover != null).firstOrNull ??
      tracks.where((t) => t.cover != null).firstOrNull;
}

/// Honest quality badge: only when every file is lossless and the tags say so.
String? qualityLabel(List<Track> tracks) {
  if (tracks.isEmpty) return null;
  if (!tracks.every((t) => lossless(t.format))) return null;
  final depth = tracks.map((t) => t.bitDepth).reduce((a, b) => a < b ? a : b);
  final rate = tracks.map((t) => t.sampleRate).reduce((a, b) => a < b ? a : b);
  if (depth >= 24 && rate > 48000) return 'Hi-Res';
  if (depth >= 16 && rate >= 44100) return tr('Lossless');
  return null;
}

bool lossless(String format) => const {
  'flac',
  'wav',
  'aif',
  'aiff',
  'ape',
  'wv',
  'alac',
}.contains(format.toLowerCase());

String artistName(Track t) =>
    t.albumArtist.trim().isNotEmpty ? t.albumArtist : t.displayArtist;

class LibraryIndex {
  final List<Track> tracks;
  final Map<String, Track> byId;
  final List<AlbumGroup> albums;
  final Map<String, AlbumGroup> albumByKey;
  final List<ArtistGroup> artists;
  final Map<String, ArtistGroup> artistByKey;
  LibraryIndex._(
    this.tracks,
    this.byId,
    this.albums,
    this.albumByKey,
    this.artists,
    this.artistByKey,
  );
  static String artistKeyOf(String name) => albumGroupingPart(name);

  /// New snapshots reuse unchanged tracks and groups. Never mutate old lists:
  /// existing UI routes, playback queues and cached sort results may hold them.
  factory LibraryIndex.build(List<Track> incoming, {LibraryIndex? previous}) {
    final tracks = <Track>[
      for (final t in incoming)
        if (previous?.byId[t.id] case final old? when old.sameCatalogFields(t))
          old
        else
          t,
    ];
    if (previous != null && _sameObjects(tracks, previous.tracks)) return previous;
    final byId = {for (final t in tracks) t.id: t};
    final albumMap = <String, AlbumGroup>{};
    for (final t in tracks) {
      albumMap
          .putIfAbsent(
            t.albumKey,
            () => AlbumGroup(
              t.albumKey,
              t.album.trim().isEmpty ? t.title : t.album,
              artistName(t),
              [],
            ),
          )
          .tracks
          .add(t);
    }
    for (final key in albumMap.keys.toList()) {
      final a = albumMap[key]!;
      final old = previous?.albumByKey[key];
      // The title and artist spelling come from the first incoming track;
      // retain the old group only if its visible identity matches too.
      a.tracks.sort(albumOrder);
      if (old != null && old.title == a.title && old.artist == a.artist &&
          _sameObjects(old.tracks, a.tracks)) {
        albumMap[key] = old;
      }
    }
    final albums = albumMap.values.toList()
      ..sort((a, b) => b.addedAt.compareTo(a.addedAt));
    final artistMap = <String, ArtistGroup>{};
    ArtistGroup artist(String name) {
      final key = artistKeyOf(name);
      return artistMap.putIfAbsent(key, () => ArtistGroup(key, name));
    }

    for (final a in albums) {
      artist(a.artist).albums.add(a);
    }
    for (final t in tracks) {
      artist(t.displayArtist).tracks.add(t);
    }
    for (final key in artistMap.keys.toList()) {
      final a = artistMap[key]!;
      final old = previous?.artistByKey[key];
      if (old != null && old.name == a.name &&
          _sameObjects(old.albums, a.albums) && _sameObjects(old.tracks, a.tracks)) {
        artistMap[key] = old;
      }
    }
    final artists = artistMap.values.toList()
      ..sort((a, b) => searchKey(a.name).compareTo(searchKey(b.name)));
    return LibraryIndex._(tracks, byId, albums, albumMap, artists, artistMap);
  }

  static bool _sameObjects<T>(List<T> a, List<T> b) {
    if (a.length != b.length) return false;
    for (var i = 0; i < a.length; i++) {
      if (!identical(a[i], b[i])) return false;
    }
    return true;
  }

  /// A like changes only the track and its owning album/artist groups.
  LibraryIndex withLiked(String id, bool value) {
    final t = byId[id];
    if (t == null || t.liked == value) return this;
    final replacement = t.withLiked(value);
    final album = albumByKey[t.albumKey];
    if (album == null) return this;
    final changedAlbum = AlbumGroup(album.key, album.title, album.artist, [
      for (final item in album.tracks) item.id == id ? replacement : item,
    ]);
    final artistKeys = {artistKeyOf(t.displayArtist), album.artistKey};
    final changedArtists = <String, ArtistGroup>{};
    for (final key in artistKeys) {
      final a = artistByKey[key];
      if (a == null) continue;
      changedArtists[key] = ArtistGroup(a.key, a.name)
        ..albums.addAll(a.albums.map((item) => item.key == album.key ? changedAlbum : item))
        ..tracks.addAll(a.tracks.map((item) => item.id == id ? replacement : item));
    }
    return LibraryIndex._(
      [for (final item in tracks) item.id == id ? replacement : item],
      {...byId, id: replacement},
      [for (final item in albums) item.key == album.key ? changedAlbum : item],
      {...albumByKey, album.key: changedAlbum},
      [for (final item in artists) changedArtists[item.key] ?? item],
      {...artistByKey, ...changedArtists},
    );
  }

  static final empty = LibraryIndex.build(const []);

  late final Map<String, String> _keys = {
    for (final t in tracks)
      t.id: searchKey(
        '${t.title} ${t.artist} ${t.album} ${t.albumArtist} ${t.fileName}',
      ),
  };

  // Normalised sort keys, computed once per library version.
  late final Map<String, String> titleKey = {for (final t in tracks) t.id: searchKey(t.title)};
  late final Map<String, String> artistAlbumKey = {for (final t in tracks) t.id: searchKey('${t.artist} ${t.album}')};
  late final Map<String, String> albumNameKey = {for (final t in tracks) t.id: searchKey(t.album)};
  late final Map<String, String> albumTitleKey = {for (final a in albums) a.key: searchKey(a.title)};
  late final Map<String, String> albumArtistKey = {for (final a in albums) a.key: searchKey('${a.artist} ${a.title}')};
  late final Map<String, String> artistNameKey = {for (final a in artists) a.key: searchKey(a.name)};
  late final List<Track> _liked = tracks.where((t) => t.liked).toList()
    ..sort((a, b) => titleKey[a.id]!.compareTo(titleKey[b.id]!));

  static List<String> terms(String query) =>
      searchKey(query).split(RegExp(r'\s+')).where((s) => s.isNotEmpty).toList();

  List<Track> searchTracks(String query) {
    final words = terms(query);
    if (words.isEmpty) return const [];
    return tracks.where((t) => words.every(_keys[t.id]!.contains)).toList();
  }

  List<AlbumGroup> searchAlbums(String query) {
    final words = terms(query);
    if (words.isEmpty) return const [];
    return albums
        .where((a) => words.every(albumArtistKey[a.key]!.contains))
        .toList();
  }

  List<ArtistGroup> searchArtists(String query) {
    final words = terms(query);
    if (words.isEmpty) return const [];
    return artists.where((a) => words.every(artistNameKey[a.key]!.contains)).toList();
  }

  List<Track> liked() => List.of(_liked);

  List<Track> playlistTracks(MusicPlaylist p) =>
      p.ids.map((id) => byId[id]).whereType<Track>().toList();
}

/// Listening history recorded on this device from real playback.
class PlayHistory {
  final Map<String, int> plays;
  final Map<String, int> lastPlayed;
  final List<String> recent;
  PlayHistory({
    Map<String, int>? plays,
    Map<String, int>? lastPlayed,
    List<String>? recent,
  }) : plays = plays ?? {},
       lastPlayed = lastPlayed ?? {},
       recent = recent ?? [];

  factory PlayHistory.fromJson(Map<String, dynamic> j) => PlayHistory(
    plays: Map<String, int>.from(j['plays'] as Map? ?? {}),
    lastPlayed: Map<String, int>.from(j['last'] as Map? ?? {}),
    recent: (j['recent'] as List? ?? []).cast<String>(),
  );
  Map<String, dynamic> toJson() => {
    'plays': plays,
    'last': lastPlayed,
    'recent': recent,
  };

  /// Bumped on every change, so cached sorts by plays or recency refresh.
  int revision = 0;

  void started(String id) {
    revision++;
    recent.remove(id);
    recent.insert(0, id);
    if (recent.length > 300) recent.removeRange(300, recent.length);
    lastPlayed[id] = DateTime.now().millisecondsSinceEpoch;
  }

  void counted(String id) {
    revision++;
    plays[id] = (plays[id] ?? 0) + 1;
  }

  int count(String id) => plays[id] ?? 0;

  List<AlbumGroup> recentAlbums(LibraryIndex index, {int limit = 20}) {
    final seen = <String>{};
    final out = <AlbumGroup>[];
    for (final id in recent) {
      final t = index.byId[id];
      if (t == null || !seen.add(t.albumKey)) continue;
      final a = index.albumByKey[t.albumKey];
      if (a != null) out.add(a);
      if (out.length >= limit) break;
    }
    return out;
  }

  List<Track> topTracks(LibraryIndex index, {int limit = 20}) {
    final ids = plays.keys.where(index.byId.containsKey).toList()
      ..sort((a, b) => plays[b]!.compareTo(plays[a]!));
    return ids.take(limit).map((id) => index.byId[id]!).toList();
  }

  List<ArtistGroup> topArtists(LibraryIndex index, {int limit = 12}) {
    final score = <String, int>{};
    plays.forEach((id, n) {
      final t = index.byId[id];
      if (t != null) {
        final key = LibraryIndex.artistKeyOf(artistName(t));
        score[key] = (score[key] ?? 0) + n;
      }
    });
    final keys = score.keys.where(index.artistByKey.containsKey).toList()
      ..sort((a, b) => score[b]!.compareTo(score[a]!));
    return keys.take(limit).map((k) => index.artistByKey[k]!).toList();
  }
}
