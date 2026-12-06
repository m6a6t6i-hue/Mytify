
import 'library_index.dart';
import 'folder_index.dart';
import 'model.dart';

class LibraryRules {
  final String format, quality, availability, liked, year;
  const LibraryRules({this.format='',this.quality='',this.availability='',this.liked='',this.year=''});
  factory LibraryRules.fromJson(Map<String,dynamic> j)=>LibraryRules(
    format:j['format'] as String? ?? '',quality:j['quality'] as String? ?? '',
    availability:j['availability'] as String? ?? '',liked:j['liked'] as String? ?? '',
    year:j['year'] as String? ?? '');
  Map<String,dynamic> toJson()=>{'format':format,'quality':quality,'availability':availability,'liked':liked,'year':year};
  bool get active=>[format,quality,availability,liked,year].any((s)=>s.isNotEmpty);
  bool matches(Track t){
    if(format.isNotEmpty && t.format.toLowerCase()!=format.toLowerCase())return false;
    final knownLossless=lossless(t.format);
    final knownLossy=const {'mp3','aac','opus','ogg','vorbis'}.contains(t.format.toLowerCase());
    final hires=knownLossless && t.bitDepth>=24 && t.sampleRate>48000;
    if(quality=='lossless'&&!knownLossless || quality=='hires'&&!hires ||
        quality=='lossy'&&!knownLossy || quality=='unknown'&&(knownLossless||knownLossy)) {
      return false;
    }
    if(availability=='available'&&!t.available || availability=='offline'&&!t.offline ||
        availability=='remote'&&!t.remote || availability=='missing'&&t.available) {
      return false;
    }
    if(liked=='yes'&&!t.liked || liked=='no'&&t.liked)return false;
    if(year=='unknown'&&t.year>0)return false;
    if(year.isNotEmpty&&year!='unknown'&&t.year!=int.tryParse(year))return false;
    return true;
  }
}
class SortRule {
  final String field;
  final bool descending;
  const SortRule(this.field,{this.descending=false});
  static const fields={'title','artist','album','year','track','filename','duration','format','rate','depth','size','added','played','plays'};
  factory SortRule.fromJson(Map<String,dynamic> j)=>SortRule(j['field'] as String? ?? 'title',descending:j['descending']==true);
  Map<String,dynamic> toJson()=>{'field':field,'descending':descending};
}
int compareByRules(Track a,Track b,List<SortRule> rules,LibraryIndex index,PlayHistory history){
  int known(int a,int b,bool descending){
    if(a<=0||b<=0)return a<=0?(b<=0?0:1):-1;
    return descending?b.compareTo(a):a.compareTo(b);
  }
  for(final r in rules){
    final c=switch(r.field){
      'year'=>known(a.year,b.year,r.descending),
      'rate'=>known(a.sampleRate,b.sampleRate,r.descending),
      'depth'=>known(a.bitDepth,b.bitDepth,r.descending),
      'track'=>known(a.discNumber>0?a.discNumber:1,b.discNumber>0?b.discNumber:1,r.descending)!=0
          ?known(a.discNumber>0?a.discNumber:1,b.discNumber>0?b.discNumber:1,r.descending):known(a.trackNumber,b.trackNumber,r.descending),
      _=>0,
    };
    if(c!=0)return c;
    if(const {'year','rate','depth','track'}.contains(r.field))continue;
    final plain=switch(r.field){
      'title'=>index.titleKey[a.id]!.compareTo(index.titleKey[b.id]!),
      'artist'=>searchKey(a.artist).compareTo(searchKey(b.artist)),
      'album'=>index.albumNameKey[a.id]!.compareTo(index.albumNameKey[b.id]!),
      'filename'=>naturalFileCompare(a.fileName,b.fileName),
      'duration'=>a.durationMs.compareTo(b.durationMs),
      'format'=>a.format.compareTo(b.format),
      'size'=>a.size.compareTo(b.size),
      'added'=>a.addedAt.compareTo(b.addedAt),
      'played'=>(history.lastPlayed[a.id]??0).compareTo(history.lastPlayed[b.id]??0),
      'plays'=>history.count(a.id).compareTo(history.count(b.id)),
      _=>0,
    };
    if(plain!=0)return r.descending?-plain:plain;
  }
  return a.id.compareTo(b.id);
}
