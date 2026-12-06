
import 'library_index.dart';
import 'model.dart';

String statsDay(DateTime d)=>d.year.toString().padLeft(4,'0')+'-'+d.month.toString().padLeft(2,'0')+'-'+d.day.toString().padLeft(2,'0');

/// Only count elapsed time actually observed with advancing playback position.
/// A seek, pause, stalled buffer, track change or suspended UI is not listening.
class ListeningClock {
  String? _id;
  int? _tick;
  int _position=0;
  bool _playing=false;
  int observe(String? id,int position,bool playing,int tick){
    final previous=_tick;
    final elapsed=previous==null?0:tick-previous;
    final progress=position-_position;
    final valid=id!=null&&id==_id&&playing&&_playing&&elapsed>0&&elapsed<=5000&&
        progress>0&&progress<=elapsed*2+250&&progress>=elapsed*.25;
    _id=id;_tick=tick;_position=position;_playing=playing;
    if(!valid)return 0;
    return progress<elapsed?progress:elapsed;
  }
}

class ListeningDay {
  final Map<String,int> ms,plays;
  ListeningDay({Map<String,int>? ms,Map<String,int>? plays}):ms=ms??{},plays=plays??{};
  factory ListeningDay.fromJson(Map j){
    Map<String,int> read(Object? raw){
      final result=<String,int>{};
      if(raw is Map){
        for(final e in raw.entries){
          if(e.key is String&&e.value is int&&(e.value as int)>0){
            result[e.key as String]=e.value as int;
          }
        }
      }
      return result;
    }
    return ListeningDay(ms:read(j['ms']),plays:read(j['plays']));
  }
  Map<String,dynamic> toJson()=>{'ms':ms,'plays':plays};
}

class ListeningStats {
  static const retentionDays=365;
  final Map<String,ListeningDay> _days;
  int revision=0;
  ListeningStats():_days={};
  ListeningStats._(this._days);
  factory ListeningStats.fromJson(Map<String,dynamic> j,{DateTime? now}){
    final days=<String,ListeningDay>{};
    final raw=j['days'];
    if(raw is Map){
      for(final e in raw.entries){
        if(e.key is String&&e.value is Map)days[e.key as String]=ListeningDay.fromJson(e.value as Map);
      }
    }
    return ListeningStats._(days)..prune(now??DateTime.now());
  }
  Map<String,dynamic> toJson()=>{'version':1,'days':_days.map((k,v)=>MapEntry(k,v.toJson()))};
  void prune(DateTime now){
    final first=statsDay(DateTime(now.year,now.month,now.day-retentionDays+1));
    final last=statsDay(now);
    _days.removeWhere((k,v)=>k.compareTo(first)<0||k.compareTo(last)>0);
  }
  ListeningDay _day(DateTime now)=>_days.putIfAbsent(statsDay(now),(){
    prune(now);return ListeningDay();
  });
  void record(String id,int elapsedMs,DateTime end){
    if(id.isEmpty||elapsedMs<=0||elapsedMs>5000)return;
    final start=end.subtract(Duration(milliseconds:elapsedMs));
    final midnight=DateTime(end.year,end.month,end.day);
    void add(DateTime date,int ms){
      if(ms<=0)return;
      final d=_day(date);d.ms[id]=(d.ms[id]??0)+ms;
    }
    if(start.isBefore(midnight)){
      final previous=midnight.difference(start).inMilliseconds;
      add(start,previous);add(end,elapsedMs-previous);
    }else{add(end,elapsedMs);}
    revision++;
  }
  void counted(String id,DateTime now){
    if(id.isEmpty)return;
    final d=_day(now);d.plays[id]=(d.plays[id]??0)+1;revision++;
  }
  ListeningReport report(LibraryIndex index,int period,DateTime now){
    final n=period.clamp(1,retentionDays).toInt();
    final tracks=<String,int>{},plays=<String,int>{};
    final daily=<({String day,int ms})>[];
    for(var i=n-1;i>=0;i--){
      final day=statsDay(DateTime(now.year,now.month,now.day-i));
      final d=_days[day];
      var total=0;
      if(d!=null){
        for(final e in d.ms.entries){tracks[e.key]=(tracks[e.key]??0)+e.value;total+=e.value;}
        for(final e in d.plays.entries){plays[e.key]=(plays[e.key]??0)+e.value;}
      }
      daily.add((day:day,ms:total));
    }
    final artists=<String,ListeningRank>{},albums=<String,ListeningRank>{};
    final ranked=<ListeningRank>[];
    var unknown=0;
    void add(Map<String,ListeningRank> map,String key,String title,String? cover,int ms,int count){
      final old=map[key];
      map[key]=ListeningRank(key,title,cover??old?.cover,(old?.ms??0)+ms,(old?.plays??0)+count);
    }
    for(final e in tracks.entries){
      final t=index.byId[e.key];
      if(t==null){unknown+=e.value;continue;}
      final count=plays[e.key]??0;
      ranked.add(ListeningRank(t.id,t.title,t.cover,e.value,count));
      final artist=LibraryIndex.artistKeyOf(artistName(t));
      add(artists,artist,artistName(t),t.cover,e.value,count);
      final a=index.albumByKey[t.albumKey];
      add(albums,t.albumKey,a?.title??t.album,a?.art.cover??t.cover,e.value,count);
    }
    List<ListeningRank> order(Iterable<ListeningRank> values)=>values.toList()..sort((a,b){
      final cmp=b.ms.compareTo(a.ms);return cmp!=0?cmp:a.key.compareTo(b.key);
    });
    return ListeningReport(tracks.values.fold<int>(0,(a,b)=>a+b),plays.values.fold<int>(0,(a,b)=>a+b),
      tracks.length,artists.length,albums.length,unknown,daily,order(ranked),order(artists.values),order(albums.values));
  }
}
class ListeningRank {
  final String key,title;
  final String? cover;
  final int ms,plays;
  const ListeningRank(this.key,this.title,this.cover,this.ms,this.plays);
}
class ListeningReport {
  final int ms,plays,tracks,artists,albums,unknownMs;
  final List<({String day,int ms})> daily;
  final List<ListeningRank> topTracks,topArtists,topAlbums;
  const ListeningReport(this.ms,this.plays,this.tracks,this.artists,this.albums,this.unknownMs,
    this.daily,this.topTracks,this.topArtists,this.topAlbums);
}
