import 'dart:io';
import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/app_version.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('About uses the same version as the build manifest', () async {
    final manifest = File('pubspec.yaml').readAsStringSync();
    final expected = RegExp(r'^version:\s*([^+\s]+)', multiLine: true)
        .firstMatch(manifest)!.group(1);
    expect(await AppVersion.current, expected);
  });

  test('version parser ignores build number and supports prereleases', () {
    expect(AppVersion.parse('name: mytify\nversion: 1.2.3+456\n'), '1.2.3');
    expect(AppVersion.parse('version: 1.2.3-rc.2+456'), '1.2.3-rc.2');
    expect(() => AppVersion.parse('name: mytify'), throwsFormatException);
  });
}
