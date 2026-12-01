import 'dart:convert';
import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/update_check.dart';

Map<String, dynamic> release(String platform, String version, {bool draft = false, bool uploaded = true}) {
  final tag = 'build-$platform-$version-abcdef123456';
  final file = platform == 'android' ? 'Mytify-$version-arm64.apk' : 'Mytify-$version-Setup.exe';
  return {
    'tag_name': tag, 'draft': draft, 'prerelease': false,
    'assets': [{
      'name': file, 'state': uploaded ? 'uploaded' : 'new', 'size': 100,
      'browser_download_url': 'https://github.com/m6a6t6i-hue/Mytify/releases/download/$tag/$file',
    }],
  };
}

void main() {
  test('numeric version order and platform filtering', () {
    final releases = [
      release('android', '0.30.9'),
      release('windows', '0.31.0'),
      release('android', '0.30.10'),
      release('android', '0.40.0', draft: true),
      release('android', '0.50.0', uploaded: false),
    ];
    expect(UpdateChecker.newest(releases, android: true)?.version, '0.30.10');
    expect(UpdateChecker.newest(releases, android: false)?.version, '0.31.0');
  });
  test('no update for equal or older versions; errors are not up-to-date', () async {
    Future<String> fetch(int page) async => jsonEncode([release('android', '0.30.9')]);
    expect(await UpdateChecker.check(android: true, installed: '0.30.9', fetch: fetch), isNull);
    expect(await UpdateChecker.check(android: true, installed: '0.30.10', fetch: fetch), isNull);
    expect((await UpdateChecker.check(android: true, installed: '0.30.8', fetch: fetch))?.version, '0.30.9');
    await expectLater(UpdateChecker.check(android: false, installed: '0.30.9', fetch: fetch), throwsStateError);
  });
}
