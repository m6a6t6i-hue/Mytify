
import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/listening_stats.dart';
import 'package:mytify/library_index.dart';
import 'package:mytify/model.dart';
void main(){
 test('clock excludes pause, seek, track change and suspended intervals',(){
   final c=ListeningClock();
   expect(c.observe('a',0,true,0),0);
   expect(c.observe('a',1000,true,1000),1000);
   expect(c.observe('a',1000,false,2000),0);
   expect(c.observe('a',1000,true,3000),0);
   expect(c.observe('a',2000,true,4000),1000);
   expect(c.observe('a',60000,true,5000),0);
   expect(c.observe('a',70000,true,15000),0);
   expect(c.observe('b',0,true,16000),0);
   expect(c.observe('b',0,true,17000),0);
 });
 test('daily periods, midnight, retention and persistence',(){
   final s=ListeningStats();
   final now=DateTime(2026,12,6,0,0,1);
   s.record('a',2000,now);
   s.counted('a',now);
   final t=Track(id:'a',title:'Track',artist:'Artist',album:'Album',albumArtist:'Artist',fileName:'a.flac',format:'FLAC',size:1);
   final index=LibraryIndex.build([t]);
   final restored=ListeningStats.fromJson(s.toJson(),now:now);
   expect(restored.report(index,1,now).ms,1000);
   final report=restored.report(index,7,now);
   expect(report.ms,2000);expect(report.plays,1);
   expect(report.topArtists.single.ms,2000);
   expect(report.topAlbums.single.ms,2000);
   expect(restored.report(LibraryIndex.build([]),7,now).unknownMs,2000);
   expect(restored.report(index,365,DateTime(2028,1,1)).ms,0);
 });
}
