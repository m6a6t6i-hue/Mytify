import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/audio_models.dart';

Map<String, dynamic> snapshot() => {
  'queueToken': 'local:1', 'queueIds': ['a', 'b'], 'currentId': 'a',
  'available': true, 'index': 0, 'errorSerial': 0, 'revision': 1,
  'underrunFrames': 0, 'renderedFrames': 0, 'volume': 80,
  'positionMs': 100, 'durationMs': 10000, 'selectedDevice': 'auto',
};

void main() {
  test('compact state reuses the same queue object', () {
    final first = AudioSnapshot.fromJson(snapshot());
    final next = AudioSnapshot.fromJson(snapshot()..remove('queueIds'), previous: first);
    expect(identical(first.queueIds, next.queueIds), isTrue);
    final full = AudioSnapshot.fromJson(snapshot(), previous: next);
    expect(identical(full.queueIds, next.queueIds), isTrue);
  });

  test('changed or cleared queue replaces previous IDs', () {
    final first = AudioSnapshot.fromJson(snapshot());
    final next = AudioSnapshot.fromJson({...snapshot(), 'queueToken': 'local:2', 'queueIds': <String>[]}, previous: first);
    expect(next.queueIds, isEmpty);
    expect(() => AudioSnapshot.fromJson(snapshot()..remove('queueIds')), throwsFormatException);
  });

  test('10,000 IDs are reused for every unchanged progress tick', () {
    final first = AudioSnapshot.fromJson({...snapshot(), 'queueIds': List.generate(10000, (i) => '$i')});
    var previous = first;
    for (var i = 0; i < 400; i++) {
      final tick = snapshot()..remove('queueIds');
      tick['positionMs'] = i * 150;
      previous = AudioSnapshot.fromJson(tick, previous: previous);
      expect(identical(previous.queueIds, first.queueIds), isTrue);
    }
  });
}
