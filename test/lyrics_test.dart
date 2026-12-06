import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/lyrics.dart';
void main(){
  test('plain text stays untimed and preserves stanzas',(){
    final d=LyricsDocument.parse('First\n\nSecond');
    expect(d.synchronized,false);
    expect(d.lines.map((l)=>l.text),['First','','Second']);
    expect(d.activeIndex(5000),-1);
  });
  test('LRC sorts timestamps, applies offset and repeated tags',(){
    final d=LyricsDocument.parse('[offset:-100]\n[00:03.5]Third\n[00:01.20][00:02.30]Repeat');
    expect(d.lines.map((l)=>l.ms),[1100,2200,3400]);
    expect(d.activeIndex(1099),-1);
    expect(d.activeIndex(2200),1);
    expect(d.activeIndex(9000),2);
  });
  test('enhanced LRC retains word timing and shifts repeats',(){
    final d=LyricsDocument.parse('[00:01.00][00:10.00]<00:01.00>Hello <00:01.50>world');
    expect(d.lines.first.text,'Hello world');
    expect(d.lines.first.words.map((w)=>w.ms),[1000,1500]);
    expect(d.lines.last.words.map((w)=>w.ms),[10000,10500]);
  });
  test('TTML relative line and word clock',(){
    final d=LyricsDocument.parse('<tt xmlns="http://www.w3.org/ns/ttml"><body begin="1s"><div><p begin="2s"><span begin="0ms">Hello </span><span begin="500ms">world</span></p><p begin="00:00:05.250">Next &amp; last</p></div></body></tt>');
    expect(d.lines.map((l)=>l.ms),[3000,6250]);
    expect(d.lines.first.words.map((w)=>w.ms),[3000,3500]);
    expect(d.lines.last.text,'Next & last');
  });
  test('TTML invalid or unsupported time bases are rejected',(){
    expect(()=>LyricsDocument.parse('<!DOCTYPE tt SYSTEM "https://example.invalid/x"><tt/>'),throwsFormatException);
    expect(()=>LyricsDocument.parse('<tt><body><p begin="30f">Hello</p></body></tt>'),throwsFormatException);
  });
  test('layer aligns exact unique timestamps only',(){
    final base=LyricsDocument.parse('[00:01.00]First\n[00:02.00]Second\n[00:02.00]Duplicate\n[00:03.00]Third');
    final layer=LyricsDocument.parse('[00:01.00]One\n[00:02.00]Ambiguous\n[00:03.10]Not exact');
    expect(alignLyricLayer(base,layer),{0:'One'});
  });
  test('untimed layer uses explicitly supplied matching line count',(){
    final base=LyricsDocument.parse('[00:01.00]First\n[00:02.00]Second');
    expect(alignLyricLayer(base,LyricsDocument.parse('One\nTwo')),{0:'One',1:'Two'});
    expect(alignLyricLayer(base,LyricsDocument.parse('One')),isEmpty);
    expect(lyricExtension('[00:01.00]First',base),'lrc');
  });
  test('oversized input rejected',(){
    expect(()=>LyricsDocument.parse(List.filled(LyricsDocument.maxLength+1,'a').join()),throwsFormatException);
  });
}
