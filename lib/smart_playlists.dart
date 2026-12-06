
import 'dart:convert';
import 'dart:math';
import 'library_index.dart';
import 'library_rules.dart';
import 'model.dart';
import 'ui_prefs.dart';

/// Local dynamic playlist definitions, never written into a static playlist or
/// a remote service. All rules are ANDed, and evaluated against current tags.
class SmartPlaylist {
  final String id,name,query,historyMode;
  final int fromYear,toYear,days,limit;
  final LibraryRules filters;
  final List<SortRule> sorts;
  const SmartPlaylist({required this.id,required this.name,this.query='',this.historyMode='',
    this.fromYear=0,this.toYear=0,this.days=30,this.limit=0,
    this.filters=const LibraryRules(),this.sorts=const []});
  factory SmartPlaylist.fromJson(Map<String,dynamic> j){
    final rules=<SortRule>[];
    for(final v in (j['sorts'] as List? ?? [])){
      final r=SortRule.fromJson(Map<String,dynamic>.from(v as Map));
      if(SortRule.fields.contains(r.field)&&!rules.any((s)=>s.field==r.field)&&rules.length<3){rules.add(r);}
    }
    final id=j['id'] as String;
    final name=(j['name'] as String).trim();
    if(id.isEmpty||name.isEmpty||name.length>100)throw const FormatException('Invalid smart playlist');
    return SmartPlaylist(id:id,name:name,query:j['query'] as String? ?? '',
      historyMode:j['historyMode'] as String? ?? '',
      fromYear:(j['fromYear'] as int? ?? 0).clamp(0,9999).toInt(),
      toYear:(j['toYear'] as int? ?? 0).clamp(0,9999).toInt(),
      days:(j['days'] as int? ?? 30).clamp(1,3650).toInt(),
      limit:(j['limit'] as int? ?? 0).clamp(0,100000).toInt(),
      filters:LibraryRules.fromJson(Map<String,dynamic>.from(j['filters'] as Map? ?? {})),
      sorts:List.unmodifiable(rules));
  }
  Map<String,dynamic> toJson()=>{'id':id,'name':name,'query':query,'historyMode':historyMode,
    'fromYear':fromYear,'toYear':toYear,'days':days,'limit':limit,'filters':filters.toJson(),
    'sorts':sorts.map((s)=>s.toJson()).toList()};
  bool get historyDependent=>historyMode.isNotEmpty||sorts.any((r)=>r.field=='played'||r.field=='plays');
  List<Track> evaluate(LibraryIndex index,PlayHistory history,DateTime now){
    final cutoff=DateTime(now.year,now.month,now.day).subtract(Duration(days:days-1)).millisecondsSinceEpoch;
    final candidate=query.trim().isEmpty?index.tracks:index.searchTracks(query);
    final list=candidate.where((t){
      if(!filters.matches(t))return false;
      if(fromYear>0 && t.year<fromYear || toYear>0 && (t.year==0||t.year>toYear))return false;
      final played=history.lastPlayed[t.id]??0;
      final count=history.count(t.id);
      if(historyMode=='never'&&(played>0||count>0))return false;
      if(historyMode=='recent'&&played<cutoff)return false;
      if(historyMode=='notRecent'&&played>=cutoff)return false;
      if(historyMode=='frequent'&&count<5)return false;
      return true;
    }).toList();
    final order=sorts.isEmpty?[const SortRule('added',descending:true)]:sorts;
    list.sort((a,b)=>compareByRules(a,b,order,index,history));
    return List.unmodifiable(limit>0?list.take(limit):list);
  }
  static String newId(){
    final random=Random.secure();
    return List.generate(16,(_)=>random.nextInt(256).toRadixString(16).padLeft(2,'0')).join();
  }
}

class SmartPlaylistStore {
  final UiPrefs prefs;
  SmartPlaylistStore(this.prefs);
  String? _raw;
  List<SmartPlaylist> _items=const [];
  final _cache=<String,({Object key,List<Track> tracks})>{};
  static const _key='library.smartPlaylists.v1';
  List<SmartPlaylist> get items{
    final raw=prefs.get<String>(_key,'[]');
    if(raw==_raw)return _items;
    _raw=raw;_cache.clear();
    try{
      final seen=<String>{};
      final list=<SmartPlaylist>[];
      for(final v in (jsonDecode(raw) as List).take(100)){
        try{
          final p=SmartPlaylist.fromJson(Map<String,dynamic>.from(v as Map));
          if(seen.add(p.id)){list.add(p);}
        }catch(_){/* skip invalid local rule */}
      }
      _items=List.unmodifiable(list);
    }catch(_){_items=const [];}
    return _items;
  }
  SmartPlaylist? byId(String? id)=>items.where((p)=>p.id==id).firstOrNull;
  void save(SmartPlaylist p){
    final next=List<SmartPlaylist>.of(items);
    final i=next.indexWhere((v)=>v.id==p.id);
    if(i<0){if(next.length>=100)throw StateError('Smart playlist limit');next.add(p);}
    else{next[i]=p;}
    prefs.set(_key,jsonEncode(next.map((v)=>v.toJson()).toList()));
  }
  void remove(String id)=>prefs.set(_key,jsonEncode(items.where((p)=>p.id!=id).map((p)=>p.toJson()).toList()));
  List<Track> tracks(SmartPlaylist p,LibraryIndex index,PlayHistory history,{DateTime? now}){
    final time=now??DateTime.now();
    final key=(p,index,p.historyDependent?history:null,p.historyDependent?history.revision:0,
      p.historyDependent?DateTime(time.year,time.month,time.day):null);
    final hit=_cache[p.id];
    if(hit?.key==key)return hit!.tracks;
    final list=p.evaluate(index,history,time);
    _cache[p.id]=(key:key,tracks:list);
    return list;
  }
}
