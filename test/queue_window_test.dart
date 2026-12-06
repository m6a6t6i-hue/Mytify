import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/l10n.dart';
import 'package:mytify/player_ui.dart';
import 'package:mytify/queue.dart';

void main() {
  tearDown(() => lang = 'pl');

  test('a queue longer than the engines take keeps the chosen track and what follows', () {
    final ids = [for (var i = 0; i < 25000; i++) '$i'];
    expect(queueWindow(ids.sublist(0, 100), '5').length, 100);
    for (final start in [0, 500, 12345, 24999]) {
      final part = queueWindow(ids, '$start');
      expect(part.length, maxQueue);
      expect(part, contains('$start'));
    }
    final part = queueWindow(ids, '12345');
    expect(part.indexOf('12345'), 1000);
    expect(part.last, '21344');
  });

  test('technical engine messages become plain Polish', () {
    const cases = {
      'Jellyfin login failed (HTTP 401)': 'Nieprawidłowy login lub hasło Jellyfin.',
      'Źródło niedostępne. Jellyfin connection failed': 'Źródło niedostępne. Brak połączenia z Jellyfin.',
      'Dom: Plex HTTP 502': 'Dom: Brak połączenia z Plex.',
      'Missing Plex totalSize': 'Plex: operacja się nie powiodła.',
      'Disconnect the current network receiver before selecting another': 'Najpierw rozłącz obecny odbiornik.',
      'Cast connection lost: timeout': 'Utracono połączenie z Chromecastem.',
      'USB DAC disconnected. Playback paused.': 'Odłączono DAC USB.',
      'Invalid album': 'Operacja się nie powiodła.',
    };
    cases.forEach((from, to) => expect(trMessage(from), to));
    // Titles and Polish texts are left alone.
    for (final text in ['Połączono z Jellyfin.', 'Jellyfin poza siecią domową wymaga adresu https://.', 'Plex', 'Pominięto utwór: Cast Away', 'No Surprises.mp3: błąd', 'Invalid Love.flac: błąd odczytu']) {
      expect(trMessage(text), text);
    }
    lang = 'en';
    expect(trMessage('Jellyfin connection failed'), 'Jellyfin connection failed');
    expect(trMessage('Pominięto utwór: x'), 'Skipped a track: x');
  });

  test('the large home player is used only where its buttons fit', () {
    expect(homePlayerFits(const Size(683, 384)), false);
    expect(homePlayerFits(const Size(390, 844)), true);
    expect(homeArtSize(const Size(390, 844)), closeTo(303.8, .1));
    expect(homeArtSize(const Size(683, 520)), 140);
  });
}
