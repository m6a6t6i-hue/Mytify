import 'package:xml/xml.dart';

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
    if (source.replaceFirst('\ufeff', '').trimLeft().startsWith('<')) {
      return _parseTtml(source);
    }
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
  // Common TTML clock and offset expressions. Frame/tick and sequential
  // containers need a full timebase evaluator and are intentionally rejected.
  static int _ttTime(String raw) {
    final s=raw.trim();
    final clock=RegExp(r'^(\d{1,4}):([0-5]\d):([0-5]\d(?:\.\d+)?)$').firstMatch(s);
    if(clock!=null){
      return (int.parse(clock[1]!)*3600000+int.parse(clock[2]!)*60000+
          double.parse(clock[3]!)*1000).round();
    }
    final offset=RegExp(r'^(\d+(?:\.\d+)?)(ms|s|m|h)$').firstMatch(s);
    if(offset!=null){
      final factor=switch(offset[2]){'ms'=>1,'s'=>1000,'m'=>60000,_=>3600000};
      final ms=double.parse(offset[1]!)*factor;
      if(ms.isFinite && ms<=86400000)return ms.round();
    }
    throw const FormatException('Unsupported TTML time');
  }
  static String? _attr(XmlElement e,String name){
    for(final a in e.attributes){
      if(a.name.local==name)return a.value;
    }
    return null;
  }
  static int _begin(XmlElement e){
    var value=0;
    XmlNode? current=e;
    var depth=0;
    while(current is XmlElement){
      if(++depth>64)throw const FormatException('TTML too deeply nested');
      final container=_attr(current,'timeContainer');
      if(container!=null && container!='par')throw const FormatException('Unsupported TTML container');
      final begin=_attr(current,'begin');
      if(begin!=null)value+=_ttTime(begin);
      if(value>86400000)throw const FormatException('TTML time out of range');
      current=current.parent;
    }
    return value;
  }
  static bool _hasBegin(XmlElement e){
    XmlNode? n=e;
    while(n is XmlElement){
      if(_attr(n,'begin')!=null)return true;
      n=n.parent;
    }
    return false;
  }
  static String _paragraphText(XmlElement e){
    final b=StringBuffer();
    void visit(XmlNode n,int depth){
      if(depth>64)throw const FormatException('TTML too deeply nested');
      if(n is XmlText || n is XmlCDATA){b.write(n.value??'');return;}
      if(n is XmlElement && n.name.local=='br'){b.write('\n');return;}
      for(final child in n.children){visit(child,depth+1);}
    }
    visit(e,0);
    return b.toString().replaceAll(RegExp(r'[ \t\r]+'),' ').trim();
  }
  static LyricsDocument _parseTtml(String source){
    // No document type or entity declarations; no external resource resolution.
    if(RegExp(r'<!\s*(DOCTYPE|ENTITY)',caseSensitive:false).hasMatch(source)){
      throw const FormatException('Unsupported XML declaration');
    }
    final doc=XmlDocument.parse(source.replaceFirst('\ufeff',''));
    final root=doc.rootElement;
    if(root.name.local!='tt')throw const FormatException('Not TTML');
    final timebase=_attr(root,'timeBase');
    if(timebase!=null && timebase!='media')throw const FormatException('Unsupported TTML timebase');
    final lines=<LyricLine>[];
    for(final e in root.descendants.whereType<XmlElement>()){
      if(e.name.local!='p')continue;
      if(!e.ancestors.whereType<XmlElement>().any((n)=>n.name.local=='body'))continue;
      if(lines.length>=maxLines)throw const FormatException('Too many TTML lines');
      final text=_paragraphText(e);
      if(text.isEmpty)continue;
      final start=_hasBegin(e)?_begin(e):null;
      final words=<LyricWord>[];
      // Only highlight spans when the timed spans cover the entire paragraph.
      // Untimed fragments must not disappear during karaoke.
      if(start!=null){
        for(final child in e.children.whereType<XmlElement>()){
          if(child.name.local=='span' && _attr(child,'begin')!=null){
            words.add(LyricWord(_begin(child),child.innerText));
          }
        }
        String normalized(String s)=>s.replaceAll(RegExp(r'\s+'),' ').trim();
        if(normalized(words.map((w)=>w.text).join())!=normalized(text) ||
            words.indexed.any((w)=>w.$2.ms<start || (w.$1>0 && w.$2.ms<words[w.$1-1].ms))){
          words.clear();
        }
      }
      lines.add(LyricLine(start,text,List.unmodifiable(words)));
    }
    if(lines.isEmpty)return const LyricsDocument([],false);
    // Mixed timed/untimed paragraphs: preserve all text without inventing timestamps.
    if(lines.any((l)=>l.ms==null)){
      return LyricsDocument(List.unmodifiable(lines.map((l)=>LyricLine(null,l.text))),false);
    }
    final ordered=lines.indexed.toList()..sort((a,b){
      final cmp=a.$2.ms!.compareTo(b.$2.ms!);
      return cmp==0?a.$1.compareTo(b.$1):cmp;
    });
    return LyricsDocument(List.unmodifiable(ordered.map((e)=>e.$2)),true);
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


/// A supplied translation/transliteration is a separate document. Never
/// translate or invent word timings. Ambiguous timestamp matches stay blank.
Map<int,String> alignLyricLayer(LyricsDocument original,LyricsDocument layer){
  final result=<int,String>{};
  if(original.synchronized && layer.synchronized){
    final byTime=<int,List<String>>{};
    final originalCount=<int,int>{};
    for(final l in original.lines){
      final ms=l.ms!;
      originalCount[ms]=(originalCount[ms]??0)+1;
    }
    for(final l in layer.lines){
      if(l.text.isNotEmpty)byTime.putIfAbsent(l.ms!,()=>[]).add(l.text);
    }
    for(final (i,l) in original.lines.indexed){
      final matches=byTime[l.ms];
      if(matches?.length==1 && originalCount[l.ms]==1 && l.text.isNotEmpty){
        result[i]=matches!.single;
      }
    }
  }else if(!layer.synchronized){
    // User supplies a line-for-line text. Do not silently align unequal stanzas.
    final src=original.lines.indexed.where((v)=>v.$2.text.isNotEmpty).toList();
    final dst=layer.lines.where((v)=>v.text.isNotEmpty).toList();
    if(src.length==dst.length){
      for(var i=0;i<src.length;i++){result[src[i].$1]=dst[i].text;}
    }
  }
  return Map.unmodifiable(result);
}

String lyricExtension(String raw,LyricsDocument doc){
  if(raw.replaceFirst('\ufeff','').trimLeft().startsWith('<'))return 'ttml';
  return doc.synchronized?'lrc':'txt';
}
