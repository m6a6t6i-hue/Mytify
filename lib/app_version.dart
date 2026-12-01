import 'package:flutter/services.dart';

/// The bundled pubspec is the same version source that Flutter uses to build
/// the APK and that CI uses to name the Windows and Android releases.
abstract final class AppVersion {
  static final Future<String> current =
      rootBundle.loadString('pubspec.yaml').then(parse);

  static String parse(String manifest) {
    final match = RegExp(r'^version:\s*([0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?)(?:\+[0-9A-Za-z.-]+)?[ \t]*$', multiLine: true)
        .firstMatch(manifest);
    if (match == null) throw const FormatException('Missing application version');
    return match.group(1)!;
  }
}
