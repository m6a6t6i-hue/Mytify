import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/widgets.dart';

/// Wheel notches become short, accumulated animations rather than pixel jumps.
class SmoothWheelController extends ScrollController {
  @override
  ScrollPosition createScrollPosition(
    ScrollPhysics physics, ScrollContext context, ScrollPosition? oldPosition,
  ) => _WheelPosition(
    physics: physics, context: context, oldPosition: oldPosition,
    initialPixels: initialScrollOffset, keepScrollOffset: keepScrollOffset,
    debugLabel: debugLabel,
  );
}

class _WheelPosition extends ScrollPositionWithSingleContext {
  _WheelPosition({
    required super.physics, required super.context, super.oldPosition,
    super.initialPixels, super.keepScrollOffset, super.debugLabel,
  });

  double? _target;
  int _generation = 0;

  @override
  void pointerScroll(double delta) {
    final notificationContext = context.notificationContext;
    // Small high-resolution deltas (trackpad) stay direct. Touch gestures,
    // keyboard, scrollbars and drag/reorder use Flutter's normal paths.
    if (delta.abs() < 12 ||
        (notificationContext != null &&
            MediaQuery.maybeOf(notificationContext)?.disableAnimations == true)) {
      _generation++;
      _target = null;
      super.pointerScroll(delta);
      return;
    }
    final target = ((_target ?? pixels) + delta)
        .clamp(minScrollExtent, maxScrollExtent).toDouble();
    if (target == _target || (_target == null && target == pixels)) return;
    final generation = ++_generation;
    _target = target;
    unawaited(animateTo(
      target,
      duration: const Duration(milliseconds: 125),
      curve: Curves.easeOutCubic,
    ).whenComplete(() {
      if (_generation == generation) _target = null;
    }));
  }
}

/// One independent controller per desktop scroll region. ScrollView's normal
/// primary-controller boundary prevents nested lists sharing this controller.
class SmoothWheelScope extends StatefulWidget {
  final Widget child;
  const SmoothWheelScope({super.key, required this.child});

  @override
  State<SmoothWheelScope> createState() => _SmoothWheelScopeState();
}

class _SmoothWheelScopeState extends State<SmoothWheelScope> {
  final _controller = SmoothWheelController();

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => PrimaryScrollController(
    controller: _controller,
    automaticallyInheritForPlatforms: TargetPlatform.values.toSet(),
    child: widget.child,
  );
}
