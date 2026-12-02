import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:mytify/model.dart';
import 'package:mytify/smooth_scroll.dart';
import 'package:mytify/widgets.dart';

void main() {
  testWidgets('wheel animates and accumulates repeated notches', (tester) async {
    await tester.pumpWidget(MaterialApp(home: SmoothWheelScope(
      child: ListView.builder(itemExtent: 50, itemCount: 100,
        itemBuilder: (_, i) => Text('$i')),
    )));
    final position = tester.state<ScrollableState>(find.byType(Scrollable)).position;
    expect(position.pixels, 0);
    position.pointerScroll(120);
    position.pointerScroll(120);
    expect(position.pixels, 0);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 48));
    expect(position.pixels, inExclusiveRange(0, 240));
    await tester.pumpAndSettle();
    expect(position.pixels, closeTo(240, .1));
    position.pointerScroll(4);
    expect(position.pixels, closeTo(244, .1));
    position.pointerScroll(100000);
    await tester.pumpAndSettle();
    expect(position.pixels, closeTo(position.maxScrollExtent, .1));
  });

  testWidgets('desktop shelf fits complete cards, without a scrollable', (tester) async {
    await tester.pumpWidget(MaterialApp(home: Center(child: SizedBox(width: 440,
      child: Shelf(fitWidth: true, padding: EdgeInsets.zero, itemCount: 30,
        height: 100, itemWidth: 140, gap: 10,
        itemBuilder: (_, i) => Text('Card $i')),
    ))));
    expect(find.text('Card 0'), findsOneWidget);
    expect(find.text('Card 2'), findsOneWidget);
    expect(find.text('Card 3'), findsNothing);
    expect(find.byType(Scrollable), findsNothing);
  });

  testWidgets('playlist art uses four tiles even with two distinct covers', (tester) async {
    final tracks = [
      Track.fromJson({'id': 'a', 'cover': 'a'}),
      Track.fromJson({'id': 'b', 'cover': 'b'}),
      Track.fromJson({'id': 'c', 'cover': 'a'}),
    ];
    await tester.pumpWidget(MaterialApp(home: Center(child: PlaylistArt(tracks: tracks, size: 80))));
    final tiles = tester.widgetList<Artwork>(find.byType(Artwork)).toList();
    expect(tiles.map((a) => a.cover), ['a', 'b', 'a', 'b']);
    expect(tiles.every((a) => a.size == 40), isTrue);
    expect(tester.takeException(), isNull);
  });
}
