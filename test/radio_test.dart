import 'dart:async';
import 'dart:convert';
import 'dart:ui' as ui;

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:mytify/capture_stage.dart';
import 'package:mytify/downloads_ui.dart';
import 'package:mytify/logo_art.dart';
import 'package:mytify/main.dart';
import 'package:mytify/model.dart';
import 'package:mytify/shell_desktop.dart';
import 'package:mytify/player_ui.dart';
import 'package:mytify/radio.dart';
import 'package:mytify/radio_filters.dart';
import 'package:mytify/shop.dart';
import 'package:mytify/l10n.dart';
import 'package:mytify/repository_android.dart';
import 'package:mytify/widgets.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  test('shop storefront and prices follow UI language without currency conversion', () {
    final previous = lang;
    addTearDown(() => lang = previous);
    const plOffer = Offer(store: 'iTunes Store', kind: 'song', title: 'Track', artist: 'Artist', url: 'https://music.apple.com/pl/album/1', price: 4.99, currency: 'PLN');
    const usOffer = Offer(store: 'iTunes Store', kind: 'song', title: 'Track', artist: 'Artist', url: 'https://music.apple.com/us/album/1', price: 1.29, currency: 'USD');
    lang = 'pl';
    expect(shopCountry(lang), 'PL');
    expect(plOffer.priceText, '4,99 zł');
    expect(storeLinks('song').last.$3, contains('/pl/search'));
    lang = 'en';
    expect(shopCountry(lang), 'US');
    expect(usOffer.priceText, '\$1.29');
    expect(plOffer.priceText, '4.99 zł');
    expect(storeLinks('song').last.$3, contains('/us/search'));
    expect(storeLinks('song')[1].$3, contains('/us-en/search'));
  });
  test('radio filters are independent and combine on server',(){
    expect(radioDirectoryQuery(),{'limit':'30'});
    expect(radioDirectoryQuery(country:'GB',language:'polish',quality:'320',tag:'jazz',name:'FM'),{
      'country':'GB','language':'polish','bitrateMin':'320','tag':'jazz','name':'FM','limit':'30',
    });
    expect(radioDirectoryQuery(quality:'FLAC'),{'codec':'FLAC','limit':'30'});
    expect(radioDirectoryQuery(country:'invalid',language:'invalid',quality:'invalid'),{'limit':'30'});
  });
  testWidgets('level meters light up at once and fall back to rest', (tester) async {
    Widget meters(List<double> p) => MaterialApp(home: Scaffold(body: SizedBox(width: 480, child: LevelMeters(peaks: p))));
    double lit() => ((tester.widget<CustomPaint>(find.descendant(of: find.byType(LevelMeters), matching: find.byType(CustomPaint))).painter as dynamic).levels as List<double>).first;
    await tester.pumpWidget(meters(const [0, 0]));
    expect(lit(), 0);
    await tester.pumpWidget(meters(const [0.5, 0.4]));
    expect(lit(), closeTo(meterPosition(0.5), 1e-9));
    // A reading stays until the next one; a lower one makes the bar fall smoothly.
    await tester.pumpAndSettle();
    expect(lit(), closeTo(meterPosition(0.5), 1e-9));
    await tester.pumpWidget(meters(const [0.1, 0.1]));
    await tester.pump(const Duration(milliseconds: 50));
    expect(lit(), allOf(greaterThan(meterPosition(0.1)), lessThan(meterPosition(0.5))));
    await tester.pumpWidget(meters(const [0, 0]));
    await tester.pumpAndSettle();
    expect(lit(), 0);
  });

  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('pl.mytify/library');
  const events = MethodChannel('pl.mytify/import');
  late Map<String, dynamic> audio;
  late List<Map<String, dynamic>> commands, radioCalls, shopCalls;
  var nasUp = true;
  var probes = 0;

  test('stations from the directory, typed addresses and what is on air', () {
    expect(Station.fromJson({'id': 'x', 'url': 'http://a'}), isNull);
    expect(Station.fromJson({'id': 'radio:a', 'url': 'ftp://a'}), isNull);
    final s = Station.fromJson({'id': 'radio:a', 'url': 'https://a/live', 'logo': 'javascript:x', 'tags': ['rock', 'pop', 'indie'], 'codec': 'AAC', 'bitrate': 64})!;
    expect(s.logo, '');
    expect(s.details, 'rock, pop · AAC 64 kbps');
    expect(Station.customId('http://x/a'), Station.customId('http://x/a'));
    expect(Station.customId('http://x/a'), isNot(Station.customId('http://x/b')));
    expect(splitOnAir('Artysta - Tytuł - Live'), ('Artysta', 'Tytuł - Live'));
    expect(splitOnAir('Wiadomości'), (null, 'Wiadomości'));
    expect(splitOnAir('  '), isNull);
    final quiet = radioTrack({'id': 'radio:a', 'name': 'Jazz FM', 'title': null, 'logo': ''}, (l) => l);
    expect((quiet.title, quiet.artist, quiet.album, quiet.cover), ('Jazz FM', 'Radio', 'Jazz FM', null));
    final song = radioTrack({'id': 'radio:a', 'name': 'Jazz FM', 'title': 'Miles Davis - So What', 'logo': 'https://l/x.png'}, (l) => 'base?u=$l');
    expect((song.title, song.artist, song.cover), ('So What', 'Miles Davis', 'base?u=https://l/x.png#station-logo'));
  });

  test('logo background comes from its edges', () async {
    Future<ui.Image> image(int Function(int x, int y) rgba) {
      final px = Uint8List(16 * 16 * 4);
      for (var y = 0; y < 16; y++) {
        for (var x = 0; x < 16; x++) {
          final c = rgba(x, y), i = (y * 16 + x) * 4;
          px[i] = c >> 24 & 255;
          px[i + 1] = c >> 16 & 255;
          px[i + 2] = c >> 8 & 255;
          px[i + 3] = c & 255;
        }
      }
      final done = Completer<ui.Image>();
      ui.decodeImageFromPixels(px, 16, 16, ui.PixelFormat.rgba8888, done.complete);
      return done.future;
    }

    bool inner(int x, int y) => x > 3 && x < 12 && y > 3 && y < 12;
    // Orange field with a blue mark: the field colour.
    expect(await edgeColor(await image((x, y) => inner(x, y) ? 0x2040a0ff : 0xf07820ff)), const Color(0xfff07820));
    // Dark mark on transparency: a light field; light mark: a dark field.
    expect(await edgeColor(await image((x, y) => inner(x, y) ? 0x101010ff : 0)), const Color(0xfff2f2f2));
    expect(await edgeColor(await image((x, y) => inner(x, y) ? 0xf0f0f0ff : 0)), const Color(0xff1b1d20));
    expect(isLogo(asLogo('https://x/a.png')), isTrue);
  });

  setUp(() {
    SharedPreferences.setMockInitialValues({});
    commands = [];
    radioCalls = [];
    shopCalls = [];
    nasUp = true;
    probes = -100;
    audio = {
      'available': true,
      'playing': false,
      'completed': false,
      'buffering': false,
      'repeat': false,
      'shuffled': false,
      'queueIds': <String>[],
      'currentId': null,
      'index': 0,
      'errorSerial': 0,
      'revision': 1,
      'underrunFrames': 0,
      'renderedFrames': 0,
      'volume': 80,
      'positionMs': 0,
      'durationMs': 0,
      'selectedDevice': 'auto',
    };
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'audioCommand') {
        final c = Map<String, dynamic>.from(call.arguments as Map);
        commands.add(c);
        if (c['action'] == 'radio') {
          audio = {
            ...audio,
            'playing': true,
            'queueIds': [c['id']],
            'currentId': c['id'],
            'radio': {'id': c['id'], 'name': c['name'], 'url': c['url'], 'logo': '', 'title': null, 'codec': 'MP3', 'bitrate': 128},
          };
        }
      }
      if (call.method == 'shop') {
        shopCalls.add(Map<String, dynamic>.from(call.arguments as Map));
        return jsonEncode([
          {'store': 'iTunes Store', 'kind': 'album', 'title': 'Zimowa ballada', 'artist': 'Kwartet', 'price': 39.99, 'currency': 'PLN', 'tracks': 9, 'year': '2019', 'url': 'https://music.apple.com/pl/album/1'},
          {'store': 'iTunes Store', 'kind': 'song', 'title': 'Noc', 'artist': 'Kwartet', 'price': null, 'currency': 'PLN', 'url': 'https://music.apple.com/pl/album/1?i=2'},
          {'store': 'x', 'kind': 'album', 'title': 'Zły adres', 'url': 'javascript:1'},
        ]);
      }
      if (call.method == 'radio') {
        final args = Map<String, dynamic>.from(jsonDecode(call.arguments as String) as Map);
        radioCalls.add(args);
        return jsonEncode(switch (args['action']) {
          'search' => [
            {'id': 'radio:jazz', 'name': 'Jazz Radio', 'url': 'https://jazz.example/live', 'tags': ['jazz'], 'codec': 'MP3', 'bitrate': 128, 'country': 'PL'},
            {'id': 'radio:hls', 'name': 'Nowa Fala', 'url': 'https://hls.example/a.m3u8', 'hls': true},
          ],
          'click' => {'url': 'https://jazz.example/live?fresh'},
          _ => {'ok': true},
        });
      }
      return jsonEncode(switch (call.method) {
        'load' => [
          {'id': 'hash', 'title': 'So What', 'artist': 'Miles Davis', 'album': 'Kind of Blue', 'fileName': 'a.flac', 'format': 'FLAC', 'durationMs': 60000},
          {'id': 'nas1', 'title': 'Z serwera', 'artist': 'Kwartet', 'album': 'Na NAS', 'fileName': 'n.flac', 'format': 'FLAC', 'durationMs': 60000, 'remote': true, 'available': nasUp},
        ],
        'probeSources' => () {
          // Only the NAS test counts attempts: the first fails, the next one finds the NAS.
          if (probes >= 0) {
            probes++;
            nasUp = probes >= 2;
          }
          return {'ok': true};
        }(),
        'sources' => [
          {'id': 's1', 'name': 'NAS', 'path': '', 'kind': 'smb', 'protocol': 'smb', 'state': nasUp ? 'online' : 'offline', 'files': 1, 'availableFiles': nasUp ? 1 : 0, 'lastScan': 1},
        ],
        'audioDevices' => [
          {'id': 'auto', 'name': 'Ten telefon'},
        ],
        'audioState' || 'audioCommand' => audio,
        _ => null,
      });
    });
  });

  Future<void> settle(WidgetTester tester) async {
    for (var i = 0; i < 8; i++) {
      await tester.pump(const Duration(milliseconds: 100));
    }
  }

  testWidgets('radio tab: popular stations, playing one, live bar, heart looks in the library, favourites reach the phone', (tester) async {
    tester.view.physicalSize = const Size(420, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(MytifyApp(repository: AndroidLibraryRepository()));
    await settle(tester);
    final app = tester.state<LibraryScreenState>(find.byType(LibraryScreen));
    await tester.tap(find.text('Radio').last);
    await settle(tester);
    expect(app.route, const Nav('radio'));
    expect(radioCalls.first['action'], 'search');
    expect(radioCalls.first.containsKey('country'), isFalse);
    expect(find.text('Świat'), findsOneWidget);
    await tester.tap(find.text('Świat'));
    await settle(tester);
    await tester.tap(find.text('Polska').last);
    await settle(tester);
    expect(radioCalls.last['country'], 'PL');
    expect(app.prefs.get<String>('radio.country',''), 'PL');
    expect(find.text('Jazz Radio'), findsOneWidget);

    await tester.tap(find.text('Jazz Radio'));
    await settle(tester);
    final play = commands.lastWhere((c) => c['action'] == 'radio');
    expect(play['id'], 'radio:jazz');
    // Sound starts from the known address; the directory click runs alongside.
    expect(play['url'], 'https://jazz.example/live');
    expect(radioCalls.any((c) => c['action'] == 'click' && c['id'] == 'radio:jazz'), isTrue);
    expect(app.recentStations.first.id, 'radio:jazz');
    expect(app.current?.id, 'radio:jazz');
    expect(app.current?.title, 'Jazz Radio');

    // Waiting for the station: the play button spins until sound comes, then is a button again.
    final mini0 = find.byType(MiniPlayer);
    audio = {...audio, 'playing': false, 'buffering': true};
    await settle(tester);
    expect(app.connecting, isTrue);
    expect(find.descendant(of: mini0, matching: find.byType(CircularProgressIndicator)), findsOneWidget);
    audio = {...audio, 'playing': true, 'buffering': false};
    await settle(tester);
    expect(app.connecting, isFalse);
    expect(find.descendant(of: mini0, matching: find.byType(CircularProgressIndicator)), findsNothing);

    // The station names the song: the player shows it and remembers it as heard.
    audio = {
      ...audio,
      'radio': {...audio['radio'] as Map, 'title': 'Miles Davis - So What'},
    };
    await settle(tester);
    expect(app.current?.title, 'So What');
    expect(app.heardOnRadio.first['title'], 'Miles Davis - So What');
    final mini = find.byType(MiniPlayer);
    expect(find.descendant(of: mini, matching: find.text('So What')), findsOneWidget);
    expect(tester.widget<SeekBar>(find.descendant(of: mini, matching: find.byType(SeekBar))).live, isTrue);

    // The heart makes the station a favourite.
    app.openNowPlaying();
    await settle(tester);
    final screen = find.byType(NowPlayingScreen);
    expect(find.descendant(of: screen, matching: find.text('NA ŻYWO')), findsOneWidget);
    // Next changes the station: the list sent along starts with favourites, then the list it came from.
    final skip = tester.widget<IconAction>(find.descendant(of: screen, matching: find.widgetWithIcon(IconAction, Icons.skip_next_rounded)));
    expect(skip.onPressed, isNotNull);
    expect([for (final x in play['stations'] as List) (x as Map)['id']], ['radio:jazz', 'radio:hls']);
    await tester.tap(find.descendant(of: screen, matching: find.byType(LikeButton)));
    await settle(tester);
    expect(app.isFavoriteStation('radio:jazz'), isTrue);
    expect(app.current?.liked, isTrue);
    // What the station announced can be looked up in the library.
    app.findInLibrary(app.onAirText()!);
    await settle(tester);
    expect(app.route, Nav.search);
    expect(app.searchText.text, 'Miles Davis So What');

    // Favourites are kept and handed to Android Auto.
    final fav = radioCalls.lastWhere((c) => c['action'] == 'favorites');
    expect((fav['stations'] as List).single['id'], 'radio:jazz');
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
    await tester.pump(const Duration(seconds: 3));
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('search without results offers music to buy, with iTunes prices and store links', (tester) async {
    tester.view.physicalSize = const Size(420, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(MytifyApp(repository: AndroidLibraryRepository()));
    await settle(tester);
    final app = tester.state<LibraryScreenState>(find.byType(LibraryScreen));
    app.go(Nav.search);
    await settle(tester);
    app.searchText.text = 'Kwartet Zimowa';
    await settle(tester);
    await settle(tester);
    expect(find.text('Nie masz tego w bibliotece. Kup muzykę'), findsOneWidget);
    expect(shopCalls.single['query'], 'kwartet zimowa');
    expect(shopCalls.single['country'], 'PL');
    expect(find.text('39,99 zł'), findsOneWidget);
    expect(find.text('cena w sklepie'), findsOneWidget);
    expect(find.text('Zły adres'), findsNothing);
    expect(find.text('Szukaj w: Bandcamp'), findsOneWidget);
    // Something in the library: only the store links, nothing is sent anywhere.
    app.searchText.text = 'So What';
    await settle(tester);
    expect(find.text('Nie ma tego, czego szukasz? Kup muzykę'), findsOneWidget);
    expect(shopCalls, hasLength(1));
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
    await tester.pump(const Duration(seconds: 3));
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('typing in phone search keeps the field focused as results appear and go', (tester) async {
    tester.view.physicalSize = const Size(420, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(MytifyApp(repository: AndroidLibraryRepository()));
    await settle(tester);
    final app = tester.state<LibraryScreenState>(find.byType(LibraryScreen));
    await tester.tap(find.text('Szukaj').last);
    await settle(tester);
    final field = find.byType(TextField).first;
    await tester.tap(field);
    await tester.pump();
    final editable = tester.state(find.byType(EditableText).first);
    // Empty -> results -> no match -> results again: the same field, still focused.
    for (final text in ['S', 'So', 'Soq', 'So']) {
      await tester.enterText(field, text);
      await settle(tester);
      expect(app.searchFocus.hasFocus, isTrue, reason: text);
      expect(tester.state(find.byType(EditableText).first), same(editable), reason: text);
      expect(tester.testTextInput.isVisible, isTrue, reason: text);
    }
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
    await tester.pump(const Duration(seconds: 3));
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('a running scan is visible on the phone and explains the greyed-out add menu', (tester) async {
    tester.view.physicalSize = const Size(420, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(MytifyApp(repository: AndroidLibraryRepository()));
    await settle(tester);
    final app = tester.state<LibraryScreenState>(find.byType(LibraryScreen));
    final done = Completer<ImportReport>();
    late void Function(ImportProgress) report;
    unawaited(app.runOperation((update) {
      report = update;
      return done.future;
    }));
    await settle(tester);
    expect(find.byType(ScanBanner), findsOneWidget);
    expect(find.text('Skanowanie biblioteki…'), findsOneWidget);
    report(const ImportProgress(120, 840, 'Jazz/Album/01.flac'));
    await settle(tester);
    expect(find.text('Skanowanie biblioteki: 120 z 840'), findsOneWidget);
    expect(app.addMusicEntries().first.label, 'Trwa skanowanie. Nowe źródło dodasz po jego zakończeniu.');
    done.complete(ImportReport.fromJson({'added': 0, 'updated': 0, 'unchanged': 0, 'missing': 0, 'cancelled': true}));
    await settle(tester);
    expect(find.byType(ScanBanner), findsNothing);
    await tester.pumpWidget(const SizedBox());
    await tester.pump(const Duration(seconds: 3));
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('a cloud track right after start waits for its NAS, then plays', (tester) async {
    nasUp = false;
    probes = 0;
    tester.view.physicalSize = const Size(420, 900);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(MytifyApp(repository: AndroidLibraryRepository()));
    await settle(tester);
    final app = tester.state<LibraryScreenState>(find.byType(LibraryScreen));
    // The start-up attempt failed (NAS still waking up): one short note, nothing plays.
    expect(probes, 1);
    expect(find.text('Brak połączenia z: NAS'), findsOneWidget);
    final nas = app.index.byId['nas1']!;
    expect(nas.available, isFalse);
    expect(nas.waitsForSource, isTrue);
    // The album is not greyed out: a muted play button that still works, a red cloud on the track.
    final album = app.index.albums.firstWhere((a) => a.title == 'Na NAS');
    expect(album.playableSoon, isTrue);
    final badge = storageBadge(app, nas)! as Tooltip;
    expect((badge.child! as Icon).icon, Icons.cloud_off_outlined);
    // Play: connect again (spinner), then the fresh, available track is played.
    await app.playTracks([app.index.byId['nas1']!]);
    await settle(tester);
    expect(probes, 2);
    final load = commands.lastWhere((c) => c['action'] == 'load');
    expect(load['ids'], ['nas1']);
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
    await tester.pump(const Duration(seconds: 3));
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));
}
