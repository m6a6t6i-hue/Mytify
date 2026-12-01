import 'dart:convert';
import 'dart:io';

Future<String> fetchReleasePage(int page) async {
  final client = HttpClient()..connectionTimeout = const Duration(seconds: 8);
  try {
    final request = await client.getUrl(Uri.https(
      'api.github.com', '/repos/m6a6t6i-hue/Mytify/releases',
      {'per_page': '100', 'page': '$page'},
    ));
    request.headers.set('User-Agent', 'Mytify-update-check');
    request.headers.set('Accept', 'application/vnd.github+json');
    final response = await request.close().timeout(const Duration(seconds: 8));
    if (response.statusCode != 200) {
      throw HttpException('Release check: ${response.statusCode}');
    }
    return await response.transform(utf8.decoder).join().timeout(const Duration(seconds: 8));
  } finally {
    client.close(force: true);
  }
}
