import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/audio_models.dart';
import 'package:mytify/signal_path.dart';
void main(){
  test('receiver ignores local processing and unknown DAC format',(){
    final p=SignalPath.from(const AudioSnapshot(selectedDevice:'cast:abc',equalizer:{'enabled':true},source:{'sampleRate':96000},output:{'name':'Living room','sampleRate':44100}),android:false);
    expect(p.route,SignalRoute.receiver);
    expect(p.source.detail,contains('96 kHz'));
    expect(p.processing.detail,isNot(contains('EQ')));
    expect(p.output.detail,isNot(contains('44.1')));
    expect(p.output.uncertain,isTrue);
  });
  test('Android output is not inferred from source',(){
    final p=SignalPath.from(const AudioSnapshot(source:{'sampleRate':96000},output:{'sampleRate':44100}),android:true);
    expect(p.output.uncertain,isTrue);
    expect(p.output.detail,isNot(contains('44.1')));
    expect(p.processing.detail,isNot(contains('→')));
  });
  test('confirmed resampling and exclusive packing are separate',(){
    final p=SignalPath.from(const AudioSnapshot(selectedDevice:'exclusive:x',source:{'sampleRate':96000,'resampled':true},output:{'sampleRate':48000}),android:false);
    expect(p.processing.detail,contains('96 kHz → 48 kHz'));
    expect(p.route,SignalRoute.exclusive);
  });
}
