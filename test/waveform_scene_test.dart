
import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/waveform_scene.dart';
void main(){
 test('parse real extrema and reject invalid frames',(){
   final raw={'sampleRate':48000,'frames':2048,'points':List.generate(128,(_)=>[-.3,.7])};
   final frame=WaveformFrame.parse(raw)!;
   expect(frame.points.first,(-.3,.7));
   expect(frame.sampleRate,48000);
   expect(WaveformFrame.parse({...raw,'sampleRate':0}),isNull);
   expect(WaveformFrame.parse({...raw,'points':[[0,1]]}),isNull);
   expect(WaveformFrame.parse({...raw,'points':List.generate(128,(_)=>[.7,-.3])}),isNull);
 });
}
