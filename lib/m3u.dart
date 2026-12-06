import 'dart:convert';
import 'model.dart';

/// Playlist text is data, never a request to open a file, URL, or share.
class M3uDocument {
  static const maxBytes=524288, maxEntries=10000;
  final List<String> paths;
  final int skipped;
  const M3uDocument(this.paths,this.skipped);
  factory M3uDocument.parse(String source){
    if(utf8.encode(source).length>maxBytes)throw const FormatException('Playlist too large');
    final paths=<String>[];
    var skipped=0;
    for(final raw in source.replaceFirst('\ufeff','').split(RegExp(r'\r\n?|\n'))){
      final line=raw.trim();
      if(line.isEmpty)continue;
      if(line.toUpperCase().startsWith('#EXT-X-'))throw const FormatException('HLS is not a local playlist');
      if(line.startsWith('#'))continue;
      if(line.length>4096||line.contains('\u0000')||normalizeM3uPath(line)==null){skipped++;}
      else{paths.add(line);}
      if(paths.length+skipped>maxEntries)throw const FormatException('Too many entries');
    }
    return M3uDocument(List.unmodifiable(paths),skipped);
  }
}

/// Lexical normalization only. Never resolves a real path or performs I/O.
String? normalizeM3uPath(String value,{String base=''}) {
  var s=value.trim();
  if(s.startsWith('"')&&s.endsWith('"')&&s.length>=2)s=s.substring(1,s.length-1);
  if(s.toLowerCase().startsWith('file:')){
    try{
      final uri=Uri.parse(s);
      if(uri.hasQuery||uri.hasFragment||uri.userInfo.isNotEmpty)return null;
      s=uri.toFilePath(windows:uri.host.isNotEmpty||RegExp(r'^/[a-zA-Z]:/').hasMatch(uri.path));
    }catch(_){return null;}
  }else if(RegExp(r'^[a-zA-Z][a-zA-Z0-9+.-]*:').hasMatch(s)&&!RegExp(r'^[a-zA-Z]:[\\/]').hasMatch(s)){
    return null;
  }
  s=s.replaceAll('\\','/');
  if(s.startsWith('//?/UNC/')){s='//${s.substring(8)}';}
  else if(s.startsWith('//?/')){s=s.substring(4);}
  if(s.startsWith('//./')||s.contains('\u0000')||s.isEmpty)return null;
  bool absolute(String p)=>p.startsWith('/')||RegExp(r'^[a-zA-Z]:/').hasMatch(p);
  if(!absolute(s)&&base.isNotEmpty){
    final root=normalizeM3uPath(base);
    if(root!=null)s='$root/$s';
  }
  final prefix=s.startsWith('//')?'//':s.startsWith('/')?'/':'';
  final parts=<String>[];
  final floor=prefix=='//'?2:RegExp(r'^[a-zA-Z]:/').hasMatch(s)?1:0;
  for(final p in s.split('/')){
    if(p.isEmpty||p=='.')continue;
    if(p=='..'){
      if(parts.length>floor&&parts.last!='..'){parts.removeLast();}
      else if(absolute(s)){return null;}
      else{parts.add(p);}
    }else{parts.add(p);}
  }
  return parts.isEmpty?null:prefix+parts.join('/');
}
bool _windows(String s)=>s.startsWith('//')||RegExp(r'^[a-zA-Z]:/').hasMatch(s);
String _exactKey(String s)=>_windows(s)?s.toLowerCase():s;

class M3uLocation {
  final String id,relative,physical;
  final bool available;
  const M3uLocation(this.id,this.relative,this.physical,this.available);
}
class M3uMatch {
  final List<String> ids;
  final int missing,ambiguous,duplicates,skipped;
  const M3uMatch(this.ids,this.missing,this.ambiguous,this.duplicates,this.skipped);
}
class M3uIndex {
  final _exact=<String,Set<String>>{};
  final _names=<String,List<M3uLocation>>{};
  final _byId=<String,List<M3uLocation>>{};
  M3uIndex(Iterable<M3uLocation> locations){
    for(final loc in locations){
      final p=normalizeM3uPath(loc.physical);
      final r=normalizeM3uPath(loc.relative);
      if(p!=null)_exact.putIfAbsent(_exactKey(p),()=>{}).add(loc.id);
      if(r!=null)_exact.putIfAbsent(_exactKey(r),()=>{}).add(loc.id);
      final name=(p??r)?.split('/').last.toLowerCase();
      if(name!=null)_names.putIfAbsent(name,()=>[]).add(loc);
      _byId.putIfAbsent(loc.id,()=>[]).add(loc);
    }
  }
  M3uMatch resolve(M3uDocument doc,{String base=''}){
    final ids=<String>[],seen=<String>{};
    var missing=0,ambiguous=0,duplicates=0;
    for(final entry in doc.paths){
      final resolved=normalizeM3uPath(entry,base:base);
      final raw=normalizeM3uPath(entry);
      if(raw==null){missing++;continue;}
      Set<String>? found=resolved==null?null:_exact[_exactKey(resolved)];
      final rawAbsolute=raw.startsWith('/')||_windows(raw);
      if((found==null||found.isEmpty)&&!rawAbsolute&&!raw.startsWith('..')){
        found=_exact[_exactKey(raw)];
      }
      if(found==null||found.isEmpty){
        final parts=raw.split('/').where((s)=>s.isNotEmpty).toList();
        if(parts.length>=2&&!parts.contains('..')){
          final candidates=_names[parts.last.toLowerCase()]??[];
          final hits=<String>{};
          for(final loc in candidates){
            for(final candidate in [loc.physical,loc.relative]){
              final p=normalizeM3uPath(candidate);
              if(p==null)continue;
              final x=p.split('/').where((s)=>s.isNotEmpty).toList();
              final n=x.length<parts.length?x.length:parts.length;
              var same=0;
              while(same<n&&x[x.length-1-same].toLowerCase()==parts[parts.length-1-same].toLowerCase()){same++;}
              if(same>=2&&(same==x.length||same==parts.length||same>=3))hits.add(loc.id);
            }
          }
          found=hits;
        }
      }
      if(found==null||found.isEmpty){missing++;continue;}
      if(found.length!=1){ambiguous++;continue;}
      final id=found.single;
      if(!seen.add(id)){duplicates++;continue;}
      ids.add(id);
    }
    return M3uMatch(List.unmodifiable(ids),missing,ambiguous,duplicates,doc.skipped);
  }
  ({String text,int omitted,int relative}) export(List<Track> tracks){
    final out=StringBuffer('#EXTM3U\n');
    var omitted=0,relative=0;
    String clean(String s)=>s.replaceAll(RegExp(r'[\r\n\u0000]'),' ').trim();
    for(final t in tracks){
      final choices=List<M3uLocation>.of(_byId[t.id]??[]);
      choices.sort((a,b){
        final av=(a.available?2:0)+(a.physical.isNotEmpty?1:0);
        final bv=(b.available?2:0)+(b.physical.isNotEmpty?1:0);
        final cmp=bv.compareTo(av);
        return cmp!=0?cmp:a.physical.compareTo(b.physical);
      });
      String? path;
      for(final loc in choices){
        final physical=normalizeM3uPath(loc.physical);
        if(physical!=null && (physical.startsWith('/')||_windows(physical)) &&
            !RegExp(r'[\r\n]').hasMatch(physical)){path=physical;break;}
        final rel=normalizeM3uPath(loc.relative);
        if(rel!=null&&rel.contains('/')&&!rel.startsWith('..')&&!RegExp(r'[\r\n]').hasMatch(rel)&&
            _exact[_exactKey(rel)]?.length==1){path='./$rel';relative++;break;}
      }
      if(path==null){omitted++;continue;}
      final seconds=t.durationMs>0?t.durationMs~/1000:-1;
      out.writeln('#EXTINF:$seconds,${clean(t.displayArtist)} - ${clean(t.title)}');
      out.writeln(path);
    }
    final text=out.toString();
    if(utf8.encode(text).length>M3uDocument.maxBytes||tracks.length>M3uDocument.maxEntries)throw const FormatException('Playlist too large');
    return (text:text,omitted:omitted,relative:relative);
  }
}
