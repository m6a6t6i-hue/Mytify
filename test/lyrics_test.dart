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
  test('oversized input rejected',(){
    expect(()=>LyricsDocument.parse(List.filled(LyricsDocument.maxLength+1,'a').join()),throwsFormatException);
  });
}
