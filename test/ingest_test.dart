import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:mytify/ingest.dart';
import 'package:mytify/main.dart';
import 'package:mytify/model.dart';
import 'package:mytify/progress.dart';

class IngestFake implements LibraryRepository, IngestRepository {
  final calls = <Map<String, dynamic>>[];
  List<dynamic> drives = [
    {'id': 'D:', 'name': 'ASUS SDRW-08U9M-U'},
  ];
  List<dynamic> inputs = [];
  Object? tocError;
  List<dynamic> discReleases = [];
  Map<String, dynamic>? cdText;
  List<dynamic> sessions = [];
  bool media = false;
  ReleaseInfo? details;
  Map<String, dynamic> state = {'running': false, 'stage': '', 'files': <String>[]};
  List<Map<String, dynamic>>? spotifyTracks;
  List<dynamic> appList = [{'id': 'spotify', 'name': 'Spotify', 'playing': true}];
  Map<String, dynamic> music = {'path': null, 'available': false, 'inLibrary': false, 'stored': 2};

  @override
  Future<dynamic> ingest(Map<String, dynamic> request) async {
    calls.add(request);
    switch (request['action']) {
      case 'importFolder':
        return music;
      case 'pickFolder':
        return {'paths': [r'\\NAS\muzyka']};
      case 'setImportFolder':
        music = {...music, 'path': request['path'], 'available': request['path'] != null};
        return music;
      case 'externalAlbum':
        final d = details!;
        return {
          'release': releaseJson(d.release.id, d.release.title),
          'tracks': [
            for (final s in d.tracks)
              {'title': s.title, 'artist': s.artist, 'discNumber': s.discNumber, 'trackNumber': s.trackNumber, 'durationMs': s.durationMs},
          ],
        };
      case 'spotifyAlbum':
        if (spotifyTracks != null) return {'title': 'Album', 'artist': 'Zespół', 'date': '2001', 'trackCount': spotifyTracks!.length, 'tracks': spotifyTracks};
        return {
          'title': 'Album',
          'artist': 'Zespół',
          'date': '2001-02-03',
          'trackCount': 2,
          'tracks': [
            {'title': 'Pierwszy', 'artist': 'Zespół', 'durationMs': 60000},
            {'title': 'Drugi', 'artist': 'Zespół', 'durationMs': 90000},
          ],
        };
      case 'apps':
        return appList;
      case 'record':
        state = {'running': true, 'stage': 'recording', 'frames': 0, 'rate': 44100, 'files': <String>[], 'peaks': [0.3, 0.3]};
        return state;
      case 'relocate':
        state = {'running': true, 'stage': 'moving', 'total': 2, 'done': 1, 'step': 'Amorphis / Queen of Time', 'files': <String>[]};
        return state;
      case 'drives':
        return drives;
      case 'inputs':
        return inputs;
      case 'sessions':
        return sessions;
      case 'deleteRecording':
        sessions = sessions.where((s) => (s as Map)['id'] != request['id']).toList();
        return {'ok': true, 'bytes': 1024};
      case 'disc':
        return discReleases;
      case 'media':
        return [
          for (final d in drives) {'id': (d as Map)['id'], 'media': media},
        ];
      case 'waveform':
        return {'rate': 1000, 'frames': 180000, 'perPoint': 60, 'peaks': [for (var i = 0; i < 6000; i++) i.isEven ? -.4 : .4]};
      case 'align':
        return [61000];
      case 'analyze':
        return [59000, 121000];
      case 'export':
        state = {'running': true, 'stage': 'exporting', 'total': 2, 'done': 0, 'files': <String>[]};
        return state;
      case 'folders':
        return {'recordings': r'C:\dane\recordings', 'cd': r'C:\dane\cd-imports'};
      case 'state':
        return state;
      case 'toc':
        if (tocError != null) throw tocError!;
        return {
          'discId': 'known-disc',
          'tracks': [
            {'number': 1, 'start': 0, 'end': 75 * 200},
            {'number': 2, 'start': 75 * 200, 'end': 75 * 400},
          ],
          'cdText': ?cdText,
        };
      case 'rip':
      case 'monitor':
        state = {
          'running': true,
          'stage': request['action'] == 'rip' ? 'ripping' : 'monitor',
          'total': 150,
          'done': 0,
          'files': <String>[],
          'channels': 1,
          'peaks': [0.5],
          'clips': 3,
        };
        return state;
      case 'stop':
        state = {'running': false, 'stage': 'cancelled', 'files': <String>[]};
        return state;
    }
    return {};
  }

  @override
  Future<ReleaseInfo> releaseDetails(String id) async => details!;
  @override
  Future<ReleaseInfo> discogsRelease(String id) async => details!;
  @override
  Future<CoverChoice?> downloadCover(String id) async => null;

  @override
  dynamic noSuchMethod(Invocation i) => super.noSuchMethod(i);
}

ReleaseCandidate release(String id, String title, {String artist = 'Różni wykonawcy'}) => ReleaseCandidate(
  id: id,
  title: title,
  artist: artist,
  date: '1999',
  country: 'PL',
  format: 'CD',
  label: 'Pomaton',
  barcode: '',
  disambiguation: '',
  trackCount: 2,
  score: 100,
);

Map<String, dynamic> releaseJson(String id, String title) => {
  'id': id,
  'title': title,
  'artist': 'Różni wykonawcy',
  'date': '1999',
  'country': 'PL',
  'format': 'CD',
  'label': 'Pomaton',
  'barcode': '',
  'disambiguation': '',
  'trackCount': 2,
  'score': 100,
};

void main() {
  late IngestFake repo;
  late IngestState state;

  Future<void> open(WidgetTester t, {double width = 1300, double height = 1600, int tab = 0}) async {
    t.view.physicalSize = Size(width, height);
    t.view.devicePixelRatio = 1;
    addTearDown(t.view.resetPhysicalSize);
    addTearDown(t.view.resetDevicePixelRatio);
    state = IngestState(
      repository: repo,
      library: repo,
      beforeCapture: () async {},
      onLibraryChanged: () async {},
    )..tab = tab;
    await t.pumpWidget(MaterialApp(theme: mytifyTheme(), home: Scaffold(body: IngestView(state: state))));
    await t.pumpAndSettle();
  }

  Future<void> close(WidgetTester t) async {
    expect(t.takeException(), isNull);
    await t.pumpWidget(const SizedBox());
    state.dispose();
  }

  setUp(() => repo = IngestFake());

  testWidgets('opening import only lists hardware, it starts nothing', (t) async {
    await open(t);
    final actions = repo.calls.map((c) => c['action']).toSet();
    expect(actions.difference({'drives', 'inputs', 'apps', 'sessions', 'state', 'folders', 'importFolder'}), isEmpty);
    expect(find.text('Gotowe'), findsNothing);
    await close(t);
  });

  testWidgets('no drive: one message and one refresh, nothing disabled on show', (t) async {
    repo.drives = [];
    await open(t);
    expect(find.text('Nie wykryto napędu'), findsOneWidget);
    expect(find.text('Podłącz napęd USB i odśwież listę.'), findsOneWidget);
    expect(find.widgetWithText(FilledButton, 'Odśwież'), findsOneWidget);
    expect(find.text('Odczytaj'), findsNothing);
    expect(find.text('Odczytaj płytę'), findsNothing);
    final before = repo.calls.where((c) => c['action'] == 'drives').length;
    await t.tap(find.widgetWithText(FilledButton, 'Odśwież'));
    await t.pumpAndSettle();
    expect(repo.calls.where((c) => c['action'] == 'drives').length, before + 1);
    await close(t);
  });

  testWidgets('empty tray and data discs are told apart', (t) async {
    repo.tocError = Exception('Brak płyty w napędzie.');
    await open(t);
    expect(find.text('ASUS SDRW-08U9M-U (D:)'), findsOneWidget);
    await t.tap(find.text('Odczytaj'));
    await t.pumpAndSettle();
    expect(state.cd, CdState.noDisc);
    expect(find.textContaining('Włóż płytę Audio CD'), findsOneWidget);
    repo.tocError = Exception('Płyta zawiera ścieżki z danymi (CD-Extra, CD-ROM lub DVD).');
    await t.tap(find.text('Odczytaj'));
    await t.pumpAndSettle();
    expect(state.cd, CdState.unsupported);
    await close(t);
  });

  testWidgets('CD: real tracks, selection, titles and stop keep their meaning', (t) async {
    await open(t);
    await t.tap(find.text('Odczytaj'));
    await t.pumpAndSettle();
    expect(state.cd, CdState.ready);
    expect(find.text('3:20'), findsNWidgets(2));
    // The first field is the Spotify link.
    await t.enterText(find.byType(TextField).at(1), 'Mój album');
    await t.enterText(find.byType(TextField).at(2), 'Wykonawca');
    await t.enterText(find.byType(TextField).at(3), 'Pierwszy');
    // Select by track identity: additional import options must not shift this test.
    await t.tap(find.byKey(const ValueKey('cd-track-pick-1')));
    await t.pumpAndSettle();
    // Switching tabs keeps the read disc and the form.
    await t.tap(find.text('Winyl / kaseta'));
    await t.pumpAndSettle();
    await t.tap(find.text('Audio CD'));
    await t.pumpAndSettle();
    expect(find.text('Mój album'), findsOneWidget);
    await t.tap(find.text('Importuj zaznaczone (1)'));
    await t.pump();
    await t.pump();
    final rip = repo.calls.firstWhere((c) => c['action'] == 'rip');
    expect(rip['discId'], 'known-disc');
    expect(rip['album'], 'Mój album');
    expect(rip['titles'], ['Pierwszy', 'Utwór 2']);
    expect(rip['tracks'], [1]);
    expect(rip['eject'], isFalse);
    expect(rip['format'], 'flac');
    expect(rip['offset'], isNull);
    expect(state.cd, CdState.importing);
    await t.tap(find.text('Zatrzymaj i zachowaj gotowe pliki'));
    await t.pumpAndSettle();
    expect(repo.calls.any((c) => c['action'] == 'stop'), isTrue);
    expect(state.cd, CdState.done);
    expect(find.text('Import zatrzymany, nic nie zapisano'), findsOneWidget);
    await close(t);
  });

  testWidgets('vinyl without input offers no recording and shows the meter off', (t) async {
    await open(t, tab: 1);
    expect(find.textContaining('Nie wykryto wejścia audio'), findsOneWidget);
    final record = t.widget<ButtonStyleButton>(find.ancestor(of: find.text('Nagraj'), matching: find.byWidgetPredicate((w) => w is ButtonStyleButton)));
    expect(record.onPressed, isNull);
    expect(find.text('Podgląd wyłączony'), findsOneWidget);
    expect(find.text('Dostępne po nagraniu'), findsOneWidget);
    expect(repo.calls.any((c) => c['action'] == 'record' || c['action'] == 'monitor'), isFalse);
    await close(t);
  });

  testWidgets('CD: one MusicBrainz release fills the form, compilation artists go per track', (t) async {
    repo.discReleases = [releaseJson('mb-1', 'Składanka')];
    repo.details = ReleaseInfo(release('mb-1', 'Składanka'), const [
      ReleaseSong(title: 'Pierwszy', artist: 'Anna', discNumber: 1, trackNumber: 1, durationMs: 200000),
      ReleaseSong(title: 'Drugi', artist: 'Bartek', discNumber: 1, trackNumber: 2, durationMs: 200500),
    ]);
    await open(t);
    await t.tap(find.text('Odczytaj'));
    await t.pumpAndSettle();
    expect(find.text('Składanka'), findsOneWidget);
    expect(find.textContaining('Opis z MusicBrainz'), findsOneWidget);
    expect(state.cdForm.various, isTrue);
    expect(find.text('Anna'), findsOneWidget);
    await t.tap(find.byKey(const ValueKey('track-format:flac:4')));
    await t.pumpAndSettle();
    await t.tap(find.text('FLAC + MP3').last);
    await t.pump();
    await t.tap(find.text('Importuj'));
    await t.pump();
    await t.pump();
    final rip = repo.calls.firstWhere((c) => c['action'] == 'rip');
    expect(rip['releaseId'], 'mb-1');
    expect(rip['artists'], ['Anna', 'Bartek']);
    expect(rip['format'], 'flac+mp3');
    // Finished import with verification per track.
    repo.state = {
      'running': false,
      'stage': 'finished',
      'files': ['a.flac', 'b.flac'],
      'offset': 6,
      'offsetSource': 'zapamiętane dla napędu',
      'discCheck': {'accuraterip': 2, 'ctdb': 1},
      'verdicts': [
        {'track': 1, 'accuraterip': 12, 'accurateripBest': 12, 'ctdb': 4, 'crc': 'abcd', 'v1': '1', 'v2': '2', 'retriedSectors': 0},
        {'track': 2, 'accuraterip': 0, 'accurateripBest': 9, 'ctdb': 0, 'crc': 'ef01', 'v1': '3', 'v2': '4', 'retriedSectors': 2},
      ],
      'folder': r'C:\dane\cd-imports\Składanka',
    };
    await state.poll();
    await t.pumpAndSettle();
    expect(state.cd, CdState.done);
    expect(find.textContaining('Niezgodne z bazą: 1'), findsOneWidget);
    expect(find.textContaining('+6 próbek'), findsOneWidget);
    expect(find.text('Otwórz folder z raportem'), findsOneWidget);
    await close(t);
  });

  testWidgets('CD: several releases are offered, none falls back to CD-Text', (t) async {
    repo.discReleases = [releaseJson('a', 'Wydanie A'), releaseJson('b', 'Wydanie B')];
    await open(t);
    await t.tap(find.text('Odczytaj'));
    await t.pumpAndSettle();
    expect(find.textContaining('kilka wydań'), findsOneWidget);
    expect(find.text('Wybierz'), findsNWidgets(2));
    repo.discReleases = [];
    repo.cdText = {'album': 'Z płyty', 'artist': 'Zespół', 'titles': ['Raz', 'Dwa'], 'artists': ['', '']};
    await t.tap(find.text('Odczytaj ponownie'));
    await t.pumpAndSettle();
    expect(find.textContaining('CD-Text'), findsOneWidget);
    expect(find.text('Z płyty'), findsOneWidget);
    expect(find.text('Dwa'), findsOneWidget);
    await close(t);
  });

  testWidgets('serial mode: an inserted disc with one release imports by itself', (t) async {
    repo.discReleases = [releaseJson('mb-1', 'Album')];
    repo.details = ReleaseInfo(release('mb-1', 'Album', artist: 'Zespół'), const [
      ReleaseSong(title: 'Raz', artist: 'Zespół', discNumber: 1, trackNumber: 1, durationMs: 200000),
      ReleaseSong(title: 'Dwa', artist: 'Zespół', discNumber: 1, trackNumber: 2, durationMs: 200000),
    ]);
    await open(t);
    state.serial = true;
    state.watchDiscs();
    await t.pump(const Duration(seconds: 3));
    await t.pump();
    expect(repo.calls.any((c) => c['action'] == 'toc'), isFalse);
    repo.media = true;
    await t.pump(const Duration(seconds: 3));
    await t.pumpAndSettle();
    final rip = repo.calls.firstWhere((c) => c['action'] == 'rip');
    expect(rip['eject'], isTrue);
    expect(rip['titles'], ['Raz', 'Dwa']);
    await t.tap(find.text('Zatrzymaj i zachowaj gotowe pliki'));
    await t.pumpAndSettle();
    await close(t);
  });

  testWidgets('vinyl: waveform markers, Discogs side A, restoration only on export', (t) async {
    repo.inputs = [
      {'id': 'in', 'name': 'USB Audio CODEC', 'rates': [48000], 'channels': 2},
    ];
    repo.sessions = [
      {'id': 's1', 'label': 'Winyl, strona A', 'durationMs': 180000, 'markers': <int>[]},
    ];
    repo.details = ReleaseInfo(release('discogs:1', 'Płyta', artist: 'Zespół'), const [
      ReleaseSong(title: 'A jeden', artist: 'Zespół', discNumber: 1, trackNumber: 1, durationMs: 60000, number: 'A1'),
      ReleaseSong(title: 'A dwa', artist: 'Zespół', discNumber: 1, trackNumber: 2, durationMs: 120000, number: 'A2'),
      ReleaseSong(title: 'B jeden', artist: 'Zespół', discNumber: 1, trackNumber: 3, durationMs: 100000, number: 'B1'),
    ]);
    await open(t, tab: 1, height: 3200);
    await state.selectSession('s1');
    await t.pumpAndSettle();
    await t.tap(find.text('Podział i eksport'));
    await t.pumpAndSettle();
    expect(find.byType(WaveformEditor), findsOneWidget);
    // Cursor and preview listen to the real recording.
    state.setCursor(30000);
    await t.pump();
    await t.tap(find.text('Odsłuchaj'));
    await t.pump();
    expect(repo.calls.lastWhere((c) => c['action'] == 'preview')['positionMs'], 30000);
    await t.tap(find.text('Zaproponuj według ciszy'));
    await t.pumpAndSettle();
    expect(state.markers, [59000, 121000]);
    expect(state.vinylForm.tracks.length, 3);
    state.moveMarker(0, 200000);
    expect(state.markers.first, lessThan(121000));
    state.removeMarker(1);
    expect(state.markers.length, 1);
    // Tracklist from Discogs: only side A is picked, markers are aligned in the engine.
    await t.enterText(find.widgetWithText(TextField, 'albo adres wydania z Discogs'), 'https://www.discogs.com/release/1');
    await t.tap(find.text('Wczytaj z Discogs'));
    await t.pumpAndSettle();
    expect(state.tracklistPicked, [true, true, false]);
    await t.tap(find.text('Ustaw znaczniki i tytuły według listy'));
    await t.pumpAndSettle();
    expect(repo.calls.lastWhere((c) => c['action'] == 'align')['durations'], [60000, 120000]);
    expect(state.markers, [61000]);
    expect(find.text('A dwa'), findsOneWidget);
    state.declick = true;
    state.hum = true;
    state.speed = 1.5;
    state.changed();
    await t.pump();
    await t.tap(find.text('Dodaj do biblioteki'));
    await t.pump();
    await t.pump();
    final export = repo.calls.lastWhere((c) => c['action'] == 'export');
    expect(export['markers'], [61000]);
    expect(export['titles'], ['A jeden', 'A dwa']);
    expect(export['firstTrack'], 1);
    expect(export['totalTracks'], 3);
    expect(export['releaseId'], '');
    final restore = export['restore'] as Map;
    expect(restore['declick'], isTrue);
    expect(restore['hum'], 50);
    expect(restore['speed'] as double, closeTo(1.015, 1e-9));
    await t.tap(find.text('Zatrzymaj eksport'));
    await t.pumpAndSettle();
    await close(t);
  });

  for (final width in [1300.0, 700.0]) {
    testWidgets('level check shows only real channels and clipping, width $width', (t) async {
      repo.inputs = [
        {'id': 'in', 'name': 'USB Audio CODEC', 'rates': [44100, 48000], 'channels': 1},
      ];
      await open(t, width: width, tab: 1);
      await t.tap(find.text('Sprawdź poziom'));
      await t.pump();
      await t.pump();
      expect(repo.calls.firstWhere((c) => c['action'] == 'monitor')['rate'], 48000);
      expect(find.text('M'), findsOneWidget);
      expect(find.text('L'), findsNothing);
      expect(find.textContaining('Przesterowanie'), findsOneWidget);
      expect(find.text('Podgląd wyłączony'), findsNothing);
      await t.tap(find.text('Zakończ podgląd'));
      await t.pumpAndSettle();
      await close(t);
    });
  }

  testWidgets('music folder: chosen folder joins the library, earlier albums move into it', (t) async {
    final added = <String>[];
    var moved = 0;
    t.view.physicalSize = const Size(1300, 1600);
    t.view.devicePixelRatio = 1;
    addTearDown(t.view.resetPhysicalSize);
    addTearDown(t.view.resetDevicePixelRatio);
    state = IngestState(
      repository: repo,
      library: repo,
      beforeCapture: () async {},
      onLibraryChanged: () async {},
      addSource: (f) async => added.add(f),
      onMoved: () async => moved++,
    );
    await t.pumpWidget(MaterialApp(theme: mytifyTheme(), home: Scaffold(body: IngestView(state: state))));
    await t.pumpAndSettle();
    expect(find.text('Folder aplikacji (ukryty w AppData)'), findsOneWidget);
    // Nothing to move until a folder is chosen.
    expect(find.textContaining('Przenieś wcześniej zgrane'), findsNothing);
    await t.tap(find.text('Wybierz folder').first);
    await t.pumpAndSettle();
    expect(repo.calls.where((c) => c['action'] == 'setImportFolder').single['path'], r'\\NAS\muzyka');
    expect(added, [r'\\NAS\muzyka']);
    expect(find.text(r'\\NAS\muzyka'), findsWidgets);
    await t.tap(find.text('Przenieś wcześniej zgrane (2)'));
    await t.pump();
    expect(find.textContaining('Amorphis / Queen of Time · 1 / 2 · Minęło 0:00'), findsOneWidget);
    repo.state = {'running': false, 'stage': 'finished', 'total': 2, 'done': 2, 'files': <String>['a', 'b']};
    repo.music = {...repo.music, 'stored': 0, 'inLibrary': true};
    await t.pump(const Duration(seconds: 2));
    await t.pumpAndSettle();
    expect(moved, 1);
    expect(find.text('Przeniesiono albumy: 2.'), findsOneWidget);
    expect(find.textContaining('Przenieś wcześniej zgrane'), findsNothing);
    await close(t);
  });

  test('saving shows every step: live progress from the core, then tags and the library', () {
    final s = IngestState(repository: repo, library: repo, beforeCapture: () async {}, onLibraryChanged: () async {});
    s.vinylForm.setTracks(['Raz', 'Dwa']);
    s.status = {'running': true, 'stage': 'exporting', 'done': 1, 'total': 2, 'progress': .62, 'part': .4, 'step': 'Zapis utworów'};
    var info = s.exportStage();
    expect(info.title, 'Dwa');
    expect(info.time, '62%');
    expect(info.track, .4);
    expect(info.parts.length, 3, reason: 'two tracks and the saving stretch');
    s.status = {'running': true, 'stage': 'exporting', 'done': 2, 'total': 2, 'progress': .96, 'part': .5, 'step': 'Dodawanie do biblioteki'};
    info = s.exportStage();
    expect(info.title, 'Dodawanie do biblioteki');
    expect(info.time, '96%');
    expect(info.current, 2);
    // Older core without live progress: done of total.
    s.status = {'running': true, 'stage': 'exporting', 'done': 1, 'total': 4};
    expect(s.progress, .25);
    s.dispose();
  });

  test('saving shows time spent and about how much is left', () {
    final s = IngestState(repository: repo, library: repo, beforeCapture: () async {}, onLibraryChanged: () async {});
    s.status = {'running': true, 'stage': 'exporting', 'progress': .25};
    final start = DateTime.now();
    s.jobStart = start;
    expect(s.timing(.25, now: start.add(const Duration(seconds: 2)))?.left, isNull, reason: 'too early to tell');
    final t = s.timing(.25, now: start.add(const Duration(seconds: 60)))!;
    expect(t.elapsed.inSeconds, inInclusiveRange(59, 61));
    expect(t.left!.inSeconds, inInclusiveRange(175, 185), reason: 'a quarter in a minute: three minutes to go');
    s.dispose();
  });

  testWidgets('progress bars settle in tests and glide to new values', (t) async {
    Widget bar(double? v) => MaterialApp(theme: mytifyTheme(), home: Scaffold(body: Column(children: [LiveProgress(value: v), const LiveProgress()])));
    await t.pumpWidget(bar(.2));
    await t.pumpAndSettle();
    await t.pumpWidget(bar(.8));
    await t.pump(const Duration(milliseconds: 100));
    await t.pumpAndSettle();
    expect(t.takeException(), isNull);
  });

  testWidgets('neutral audio selection', (t) async {
    repo.appList = [
      {'id': 'spotify', 'name': 'Spotify', 'playing': false},
      {'id': 'vlc', 'name': 'VLC', 'playing': true},
    ];
    await open(t, tab: IngestState.tabApp);
    expect(state.app, 'vlc');
    state.selectApp('spotify');
    await state.refresh();
    await t.pumpAndSettle();
    expect(state.app, 'spotify');
    await close(t);
  });

  testWidgets('MusicBrainz and Discogs album links', (t) async {
    final songs = [
      const ReleaseSong(title: 'One', artist: 'Band', discNumber: 1, trackNumber: 1, durationMs: 60000),
      const ReleaseSong(title: 'Two', artist: 'Band', discNumber: 1, trackNumber: 2, durationMs: 90000),
    ];
    const id = '12345678-1234-1234-1234-123456789abc';
    repo.details = ReleaseInfo(release(id, 'Album', artist: 'Band'), songs);
    await open(t, tab: IngestState.tabApp, height: 3200);
    state.spotifyLink.text = 'https://musicbrainz.org/release/$id';
    await state.loadSpotify();
    await t.pumpAndSettle();
    expect(state.appTracks.map((x) => x.title.text), ['One', 'Two']);
    expect(state.albumMs, 150000);
    expect(state.appDescribed, contains('MusicBrainz'));
    repo.details = ReleaseInfo(release('discogs:1', 'Other album', artist: 'Band'), songs);
    state.spotifyLink.text = 'https://www.discogs.com/release/1';
    await state.loadSpotify();
    await t.pumpAndSettle();
    expect(state.vinylForm.album.text, 'Other album');
    expect(state.vinylForm.releaseId, isEmpty);
    expect(state.appDescribed, contains('Discogs'));
    repo.details = ReleaseInfo(release(id, 'Linked album', artist: 'Band'), songs);
    for (final link in [
      'https://music.apple.com/pl/album/example/123',
      'https://www.deezer.com/album/123',
      'https://tidal.com/browse/album/123',
      'https://example.bandcamp.com/album/example',
    ]) {
      state.spotifyLink.text = link;
      await state.loadSpotify();
      await t.pumpAndSettle();
      expect(state.vinylForm.album.text, 'Linked album');
      expect(state.albumMs, 150000);
      expect(repo.calls.lastWhere((c) => c['action'] == 'externalAlbum')['url'], link);
    }
    await close(t);
  });

  testWidgets('CD: a Spotify link fills names and titles, the disc stays the audio', (t) async {
    await open(t);
    await t.tap(find.text('Odczytaj'));
    await t.pumpAndSettle();
    expect(state.cd, CdState.ready);
    await t.enterText(find.widgetWithText(TextField, 'Link do wydania albumu'), 'https://open.spotify.com/album/x');
    await t.tap(find.text('Wczytaj'));
    await t.pumpAndSettle();
    expect(state.cdForm.album.text, 'Album');
    expect(state.cdForm.artist.text, 'Zespół');
    expect(state.cdForm.titles, ['Pierwszy', 'Drugi']);
    expect(state.cdForm.date, '2001-02-03');
    await close(t);
  });

  testWidgets('vinyl: album from Spotify before recording, ticked tracks are the side', (t) async {
    repo.inputs = [
      {'id': 'in', 'name': 'USB Audio CODEC', 'rates': [48000], 'channels': 2},
    ];
    await open(t, tab: IngestState.tabVinyl, height: 3200);
    expect(find.text('Album (link)'), findsOneWidget);
    await t.enterText(find.widgetWithText(TextField, 'https://…'), 'https://open.spotify.com/album/x');
    await t.tap(find.text('Wczytaj'));
    await t.pumpAndSettle();
    expect(state.appTracks.map((x) => x.title.text), ['Pierwszy', 'Drugi']);
    // The source-cleanup checkbox defaults to on, independently of track selection.
    expect(state.deleteSourceAfterExport, isTrue);
    await t.tap(find.text('Usuwaj nagranie źródłowe po udanym eksporcie'));
    await t.pumpAndSettle();
    expect(state.deleteSourceAfterExport, isFalse);
    await t.tap(find.text('Usuwaj nagranie źródłowe po udanym eksporcie'));
    await t.pumpAndSettle();
    expect(state.deleteSourceAfterExport, isTrue);
    // Side B holds only the second song, independent of the order of controls.
    await t.tap(find.byKey(const ValueKey('ingest-track-pick-0')));
    await t.pumpAndSettle();
    expect(state.expectedSongs.map((x) => x.title), ['Drugi']);
    await close(t);
  });

  testWidgets('a second album loaded while the first list is on screen does not break the view', (t) async {
    await open(t, tab: IngestState.tabVinyl, height: 3200);
    state.vinylForm.setTracks(['Raz', 'Dwa', 'Trzy']);
    state.changed();
    await t.pumpAndSettle();
    state.vinylForm.setTracks(['Jeden']);
    state.changed();
    await t.pumpAndSettle();
    expect(t.takeException(), isNull);
    await close(t);
  });

  testWidgets('app album: record, cut by the list and save, the view stays whole all the way', (t) async {
    repo.sessions = [
      {'id': 'rec1', 'label': 'Zespół · Album', 'durationMs': 152000, 'markers': <int>[], 'app': 'Spotify'},
    ];
    await open(t, tab: IngestState.tabApp, height: 3200);
    Future<void> step(String what) async {
      await t.pump(const Duration(seconds: 2));
      await t.pump(const Duration(milliseconds: 700));
      final e = t.takeException();
      expect(e, isNull, reason: '$what: $e');
    }

    await t.enterText(find.widgetWithText(TextField, 'https://…'), 'https://open.spotify.com/album/x');
    await t.tap(find.text('Wczytaj'));
    await t.pumpAndSettle();
    expect(state.appTracks.length, 2);
    await state.recordApp();
    await step('recording');
    repo.state = {'running': true, 'stage': 'recording', 'frames': 44100 * 70, 'rate': 44100, 'files': <String>[], 'peaks': [0.4, 0.4]};
    await step('recording, second song');
    // The app went quiet: the recording ends by itself, is cut and saved.
    repo.state = {'running': false, 'stage': 'finished', 'session': 'rec1', 'frames': 44100 * 152, 'rate': 44100, 'files': <String>[]};
    await step('recording finished');
    expect(repo.calls.where((c) => c['action'] == 'export'), isNotEmpty, reason: 'saved by itself');
    repo.state = {'running': true, 'stage': 'exporting', 'total': 2, 'done': 0, 'progress': .2, 'part': .4, 'step': 'Zapis utworów', 'files': <String>[]};
    await step('saving the first song');
    repo.state = {'running': true, 'stage': 'exporting', 'total': 2, 'done': 2, 'progress': .95, 'part': .5, 'step': 'Dodawanie do biblioteki', 'files': <String>[]};
    await step('adding to the library');
    repo.state = {'running': false, 'stage': 'finished', 'total': 2, 'done': 2, 'progress': 1.0, 'files': <String>['a.mp3', 'b.mp3']};
    await step('saved');
    await t.pumpAndSettle();
    expect(t.takeException(), isNull);
    await close(t);
  });

  testWidgets('app album that ended early: the recorded tracks are saved, the rest can be recorded next', (t) async {
    repo.spotifyTracks = [
      {'title': 'Raz', 'artist': 'Zespół', 'durationMs': 60000},
      {'title': 'Dwa', 'artist': 'Zespół', 'durationMs': 90000},
      {'title': 'Trzy', 'artist': 'Zespół', 'durationMs': 50000},
    ];
    repo.sessions = [
      {'id': 'rec1', 'label': 'Zespół · Album', 'durationMs': 180000, 'markers': <int>[], 'app': 'Spotify'},
    ];
    await open(t, tab: IngestState.tabApp, height: 3200);
    await t.enterText(find.widgetWithText(TextField, 'https://…'), 'https://open.spotify.com/album/x');
    await t.tap(find.text('Wczytaj'));
    await t.pumpAndSettle();
    await state.recordApp();
    await t.pump(const Duration(seconds: 2));
    // The cut list has one cut: the recording holds two of three tracks.
    repo.state = {'running': false, 'stage': 'finished', 'session': 'rec1', 'files': <String>[]};
    await t.pump(const Duration(seconds: 2));
    await t.pump(const Duration(milliseconds: 700));
    expect(t.takeException(), isNull);
    expect(state.vinylForm.titles, ['Raz', 'Dwa']);
    expect(state.partial?.kept, 2);
    expect(repo.calls.where((c) => c['action'] == 'export'), isNotEmpty, reason: 'the two full tracks are saved');
    repo.state = {'running': false, 'stage': 'finished', 'total': 2, 'done': 2, 'files': <String>['a.mp3', 'b.mp3']};
    await t.pump(const Duration(seconds: 2));
    await t.pumpAndSettle();
    expect(find.textContaining('Nagranie skończyło się na utworze 2 z 3'), findsOneWidget);
    await t.tap(find.text('Zaznacz resztę (3–3) do nagrania'));
    await t.pumpAndSettle();
    expect([for (final x in state.appTracks) x.picked], [false, false, true]);
    expect(state.expectedSongs.map((x) => x.title), ['Trzy']);
    expect(state.firstTrack, 3);
    await close(t);
  });
}
