
import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/model.dart';
import 'package:mytify/library_index.dart';
import 'package:mytify/library_rules.dart';
import 'package:mytify/smart_playlists.dart';
Track song(String id,int year,{bool liked=true})=>Track(id:id,title:id,artist:'Artist',album:'Album',albumArtist:'Artist',fileName:id+'.flac',format:'FLAC',size:1,year:year,liked:liked,sampleRate:96000,bitDepth:24);
void main(){
 test('dynamic rule round trip and updated library',(){
   final p=SmartPlaylist.fromJson(const SmartPlaylist(id:'x',name:'90s',fromYear:1990,toYear:1999,
     filters:LibraryRules(quality:'hires',liked:'yes'),sorts:[SortRule('year')]).toJson());
   final now=DateTime(2026,12,6);
   final history=PlayHistory();
   final index=LibraryIndex.build([song('a',1995),song('b',2001),song('c',0),song('d',1994,liked:false)]);
   expect(p.evaluate(index,history,now).map((t)=>t.id),['a']);
   expect(p.evaluate(index.withLiked('d',true),history,now).map((t)=>t.id),['d','a']);
 });
 test('history modes use local date boundaries, play counts and limit',(){
   final now=DateTime(2026,12,6,12);
   final h=PlayHistory(plays:{'a':6,'b':5},lastPlayed:{'a':DateTime(2026,12,5).millisecondsSinceEpoch,'b':DateTime(2026,11,1).millisecondsSinceEpoch});
   final index=LibraryIndex.build([song('a',1991),song('b',1992),song('c',1993)]);
   expect(const SmartPlaylist(id:'1',name:'recent',historyMode:'recent',days:2).evaluate(index,h,now).map((t)=>t.id),['a']);
   expect(const SmartPlaylist(id:'2',name:'never',historyMode:'never').evaluate(index,h,now).map((t)=>t.id),['c']);
   expect(const SmartPlaylist(id:'3',name:'frequent',historyMode:'frequent',limit:1,sorts:[SortRule('plays',descending:true)]).evaluate(index,h,now).map((t)=>t.id),['a']);
 });
}
