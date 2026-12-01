import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/model.dart';

Map<String, dynamic> row(String id, int date, {bool liked = false}) =>
    {'id': id, 'addedAt': date, 'liked': liked, 'title': id};
Map<String, dynamic> delta(String rev, bool full, List<Map<String, dynamic>> rows, [List<String> removed = const []]) =>
    {'revision': rev, 'full': full, 'tracks': rows, 'removed': removed};

void main() {
  test('incremental snapshots retain rows, apply changes/removals and preserve order', () async {
    final cache = LibraryDeltaCache();
    final responses = [
      delta('a:1', true, [row('b', 2), row('a', 1)]),
      delta('a:1', false, []),
      delta('a:2', false, [row('c', 3), row('a', 1, liked: true)], ['b']),
      delta('a:3', true, [row('x', 4)]),
    ];
    Future<List<Track>> fallback() async => throw StateError('unexpected fallback');
    final first = await cache.load((_) async => responses.removeAt(0), fallback);
    final same = await cache.load((token) async { expect(token, 'a:1'); return responses.removeAt(0); }, fallback);
    expect(identical(first, same), isTrue);
    final changed = await cache.load((_) async => responses.removeAt(0), fallback);
    expect(changed.map((t) => t.id), ['c', 'a']);
    expect(changed.last.liked, isTrue);
    expect(first.last.liked, isFalse);
    final reset = await cache.load((_) async => responses.removeAt(0), fallback);
    expect(reset.single.id, 'x');
  });

  test('invalid delta falls back and resets token', () async {
    final cache = LibraryDeltaCache();
    final result = await cache.load((_) async => null, () async => [Track.fromJson(row('fallback', 1))]);
    expect(result.single.id, 'fallback');
    await cache.load((token) async { expect(token, isNull); return delta('b:1', true, []); }, () async => []);
  });
}
