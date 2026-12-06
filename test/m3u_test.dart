import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/m3u.dart';
import 'package:mytify/model.dart';
void main(){
 test('BOM, EXTINF, relative paths, duplicate entries and external URL rejection',(){
   final doc=M3uDocument.parse('\ufeff#EXTM3U\r\n#EXTINF:90,Artist - Song\r\n../Music/A/Song.flac\r\n../Music/A/Song.flac\r\nhttps://example.invalid/song.mp3');
   final index=M3uIndex([const M3uLocation('a','A/Song.flac','C:/Music/A/Song.flac',true)]);
   final m=index.resolve(doc,base:'C:/Playlists');
   expect(m.ids,['a']);expect(m.duplicates,1);expect(m.skipped,1);
 });
 test('ambiguous portable paths do not silently select wrong song',(){
   final index=M3uIndex([
     const M3uLocation('a','Artist/Song.flac','D:/Music/Artist/Song.flac',true),
     const M3uLocation('b','Artist/Song.flac','E:/Music/Artist/Song.flac',true),
   ]);
   expect(index.resolve(M3uDocument.parse('Artist/Song.flac')).ambiguous,1);
   expect(index.resolve(M3uDocument.parse(r'E:\Music\Artist\Song.flac')).ids,['b']);
 });
 test('reject HLS and do not match by basename alone',(){
   expect(()=>M3uDocument.parse('#EXTM3U\n#EXT-X-VERSION:3\nx.ts'),throwsFormatException);
   final index=M3uIndex([const M3uLocation('a','Artist/Song.flac','D:/Music/Artist/Song.flac',true)]);
   expect(index.resolve(M3uDocument.parse('Song.flac')).missing,1);
 });
 test('export keeps order, Unicode and no arbitrary remote URL',(){
   Track t(String id)=>Track(id:id,title:'Żółć',artist:'Artist',album:'A',albumArtist:'Artist',fileName:'$id.flac',format:'FLAC',size:1);
   final index=M3uIndex([const M3uLocation('a','A/a.flac','D:/Music/A/a.flac',true)]);
   final result=index.export([t('a'),t('b')]);
   expect(result.text,contains('Żółć'));
   expect(result.text,contains('D:/Music/A/a.flac'));
   expect(result.omitted,1);
 });
}
