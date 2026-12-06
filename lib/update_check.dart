import 'dart:convert';

import 'package:material_ui/material_ui.dart';

import 'app_version.dart';
import 'design.dart';
import 'l10n.dart';
import 'links.dart';
import 'update_fetch_io.dart' if (dart.library.js_interop) 'update_fetch_web.dart';

const myappzDownloads = 'https://myappz.kanik.dev/#pobierz';

class PublishedUpdate {
  final String version;
  final String downloadUrl;
  const PublishedUpdate(this.version, this.downloadUrl);
}

class UpdateChecker {
  static int compare(String a, String b) {
    final x = a.split('.').map(int.parse).toList();
    final y = b.split('.').map(int.parse).toList();
    for (var i = 0; i < 3; i++) {
      final result = x[i].compareTo(y[i]);
      if (result != 0) return result;
    }
    return 0;
  }

  /// Only completed, published stable releases for this platform with a real
  /// uploaded asset. Never use GitHub's shared "latest" tag across platforms.
  static PublishedUpdate? newest(List<dynamic> releases, {required bool android}) {
    final platform = android ? 'android' : 'windows';
    final tagPattern = RegExp('^build-$platform-([0-9]+\\.[0-9]+\\.[0-9]+)-[0-9a-f]{7,40}\$');
    PublishedUpdate? best;
    for (final item in releases) {
      if (item is! Map || item['draft'] != false || item['prerelease'] != false) continue;
      final tag = item['tag_name'];
      if (tag is! String) continue;
      final version = tagPattern.firstMatch(tag)?.group(1);
      if (version == null) continue;
      final file = android ? 'Mytify-$version-arm64.apk' : 'Mytify-$version-Setup.exe';
      final url = 'https://github.com/m6a6t6i-hue/Mytify/releases/download/$tag/$file';
      final assets = item['assets'];
      if (assets is! List || !assets.any((a) =>
          a is Map && a['name'] == file && a['state'] == 'uploaded' &&
          (a['size'] as num? ?? 0) > 0 && a['browser_download_url'] == url)) {
        continue;
      }
      if (best == null || compare(version, best.version) > 0) {
        best = PublishedUpdate(version, url);
      }
    }
    return best;
  }

  static Future<PublishedUpdate?> check({
    required bool android,
    required String installed,
    Future<String> Function(int) fetch = fetchReleasePage,
  }) async {
    PublishedUpdate? best;
    for (var page = 1; page <= 10; page++) {
      final response = jsonDecode(await fetch(page));
      if (response is! List) throw const FormatException('Invalid releases');
      final next = newest(response, android: android);
      if (next != null && (best == null || compare(next.version, best.version) > 0)) best = next;
      if (response.length < 100) {
        if (best == null) throw StateError('No published release for platform');
        return compare(best.version, installed) > 0 ? best : null;
      }
    }
    throw StateError('Release list incomplete');
  }
}

class UpdateCheckRow extends StatefulWidget {
  final bool android;
  const UpdateCheckRow({super.key, required this.android});

  @override
  State<UpdateCheckRow> createState() => _UpdateCheckRowState();
}

class _UpdateCheckRowState extends State<UpdateCheckRow> {
  bool _checking = false;
  bool _checked = false;
  bool _failed = false;
  PublishedUpdate? _update;

  Future<void> _check() async {
    if (_checking) return;
    setState(() {
      _checking = true;
      _checked = false;
      _failed = false;
      _update = null;
    });
    try {
      final installed = await AppVersion.current;
      final result = await UpdateChecker.check(android: widget.android, installed: installed)
          .timeout(const Duration(seconds: 20));
      if (!mounted) return;
      setState(() { _update = result; _checked = true; });
    } catch (_) {
      if (mounted) setState(() => _failed = true);
    } finally {
      if (mounted) setState(() => _checking = false);
    }
  }

  Future<void> _download() async {
    try {
      // The exact published file is available even if MyAppz has not refreshed.
      await openLink(_update!.downloadUrl, browser: true);
    } catch (_) {
      try {
        await openLink(myappzDownloads, browser: true);
      } catch (_) {
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(content: Text(tr('Nie można otworzyć strony.'))),
          );
        }
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    if (const bool.fromEnvironment('MYTIFY_TEST_BUILD')) {
      return const SizedBox.shrink();
    }
    final status = _checking ? tr('Sprawdzanie aktualizacji…')
        : _failed ? tr('Nie udało się sprawdzić aktualizacji. Spróbuj ponownie.')
        : _update != null ? tr('Dostępna wersja {0}', [_update!.version])
        : _checked ? tr('Masz najnowszą wersję.') : null;
    return ListTile(
      contentPadding: EdgeInsets.zero,
      minTileHeight: 52,
      leading: const Icon(Icons.system_update_alt_rounded),
      title: Text(tr('Sprawdź aktualizacje'), style: const TextStyle(fontSize: 14.5)),
      subtitle: status == null ? null : Text(status, style: Txt.meta),
      onTap: _checking ? null : _check,
      trailing: _checking
          ? const SizedBox(width: 20, height: 20, child: CircularProgressIndicator(strokeWidth: 2))
          : _update != null
              ? TextButton(onPressed: _download, child: Text(tr('Pobierz')))
              : Icon(Icons.chevron_right_rounded, color: secondaryText),
    );
  }
}
