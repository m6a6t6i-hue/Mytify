/// Offline lyric parser. No guessed timestamps.
class LyricWord {
  final int ms;
  final String text;
  const LyricWord(this.ms, this.text);
}
class LyricLine {
  final int? ms;
  final String text;
  final List<LyricWord> words;
  const LyricLine(this.ms, this.text, [this.words = const []]);
}
class LyricsDocument {
  static const maxLength = 256 * 1024;
  static const maxLines = 2000;
  final List<LyricLine> lines;
  final bool synchronized;
  const LyricsDocument(this.lines, this.synchronized);

  static final _stamp = RegExp(r'\[(\d{1,4}):([0-5]\d)(?:[.:](\d{1,3}))?\]');
  static final _word = RegExp(r'<(\d{1,4}):([0-5]\d)(?:[.:](\d{1,3}))?>');
  static final _offset = RegExp(r'^\s*\[offset:\s*([+-]?\d+)\s*\]\s*$', caseSensitive: false);
  static final _meta = RegExp(r'^\s*\[(?:ar|al|ti|au|by|re|ve|length|id|offset):.*\]\s*$', caseSensitive: false);
  static int _time(Match m) =>
      int.parse(m[1]!) * 60000 + int.parse(m[2]!) * 1000 +
      int.parse((m[3] ?? '0').padRight(3, '0'));
  static int _shift(int value, int offset) => (value + offset).clamp(0, 24 * 3600000).toInt();

  factory LyricsDocument.parse(String source) {
    if (source.length > maxLength) throw const FormatException('Lyrics too large');
    final rows = source.replaceFirst('\ufeff', '').split(RegExp(r'\r\n?|\n'));
    if (rows.length > maxLines) throw const FormatException('Too many lyric lines');
    var offset = 0;
    for (final row in rows) {
      final match = _offset.firstMatch(row);
      if (match != null) {
        offset = (int.tryParse(match[1]!) ?? 0).clamp(-3600000, 3600000).toInt();
      }
    }
    final timed = <LyricLine>[];
    final plain = <LyricLine>[];
    for (final row in rows) {
      if (_meta.hasMatch(row)) continue;
      final marks = <int>[];
      var at = 0;
      while (at < row.length) {
        final m = _stamp.matchAsPrefix(row, at);
        if (m == null) break;
        marks.add(_time(m)); at = m.end;
      }
      if (marks.isEmpty) {
        plain.add(LyricLine(null, row.trim()));
        continue;
      }
      final body = row.substring(at);
      final tags = _word.allMatches(body).toList();
      final text = body.replaceAll(_word, '').trim();
      for (final stamp in marks) {
        final delta = offset + stamp - marks.first;
        final words = <LyricWord>[];
        if (tags.isNotEmpty && body.substring(0, tags.first.start).trim().isEmpty) {
          var last = -1;
          for (var i = 0; i < tags.length; i++) {
            final tag = tags[i];
            final word = body.substring(tag.end, i + 1 < tags.length ? tags[i + 1].start : body.length);
            final time = _shift(_time(tag), delta);
            if (time < last) { words.clear(); break; }
            last = time;
            if (word.isNotEmpty) words.add(LyricWord(time, word));
          }
        }
        timed.add(LyricLine(_shift(stamp, offset), text, List.unmodifiable(words)));
        if (timed.length > maxLines) throw const FormatException('Too many timed lines');
      }
    }
    if (timed.isNotEmpty) {
      final indexed = timed.indexed.toList()
        ..sort((a,b) {
          final cmp = a.$2.ms!.compareTo(b.$2.ms!);
          return cmp != 0 ? cmp : a.$1.compareTo(b.$1);
        });
      return LyricsDocument(List.unmodifiable(indexed.map((e) => e.$2)), true);
    }
    while (plain.isNotEmpty && plain.first.text.isEmpty) { plain.removeAt(0); }
    while (plain.isNotEmpty && plain.last.text.isEmpty) { plain.removeLast(); }
    return LyricsDocument(List.unmodifiable(plain), false);
  }
  int activeIndex(int ms) {
    if (!synchronized) return -1;
    var low = 0, high = lines.length;
    while (low < high) {
      final mid = (low + high) ~/ 2;
      if (lines[mid].ms! <= ms) { low = mid + 1; } else { high = mid; }
    }
    return low - 1;
  }
}
