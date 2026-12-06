
import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/model.dart';
import 'package:mytify/library_index.dart';
import 'package:mytify/library_rules.dart';
Track track(String id,int year,int depth,{String format='FLAC',bool liked=false})=>Track(
 id:id,title:id,artist:'Artist',album:'Album',albumArtist:'Artist',fileName:id+'.flac',
 format:format,size:1,year:year,bitDepth:depth,sampleRate:96000,liked:liked);
void main(){
 test('hi-res, liked and year filters compose',(){
   final rule=LibraryRules(quality:'hires',liked:'yes',year:'1999');
   expect(rule.matches(track('a',1999,24,liked:true)),true);
   expect(rule.matches(track('b',1999,16,liked:true)),false);
   expect(rule.matches(track('c',1999,24,format:'M4A',liked:true)),false);
   expect(rule.matches(track('d',0,24,liked:true)),false);
 });
 test('multi-level sort with unknown years last',(){
   final list=[track('a',0,24),track('b',2001,16),track('c',1999,24),track('d',2001,24)];
   final index=LibraryIndex.build(list);
   list.sort((a,b)=>compareByRules(a,b,[const SortRule('year',descending:true),const SortRule('depth',descending:true)],index,PlayHistory()));
   expect(list.map((t)=>t.id),['d','b','c','a']);
 });
}
