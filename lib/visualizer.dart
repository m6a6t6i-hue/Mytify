import 'dart:async';
import 'dart:math' as math;
import 'dart:ui' as ui;

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:material_ui/material_ui.dart';

import 'audio_player.dart';
import 'cover_tint.dart';
import 'design.dart';
import 'main.dart';
import 'model.dart';
import 'player_ui.dart';
import 'widgets.dart';
import 'l10n.dart';
import 'ui_prefs.dart';
import 'spectrum_scene.dart';
import 'spectrum_painter.dart';
import 'waveform_scene.dart';
import 'moving_artwork.dart';

/// Full screen scenes. Order matches uMode in shaders/visualizer.frag.
/// Scenes in cycling order; the number is the shader's uMode. Ids never change meaning.
const visualizerModes = <(int, String)>[
  (0, 'Plazma'),
  (1, 'Wstęgi'),
  (2, 'Wir'),
  (3, 'Retro'),
  (4, 'Lot przez kosmos'),
  (5, 'Morze'),
  (6, 'Aurora'),
  (7, 'Prism Club'),
  (8, 'Stroboskop'),
  (9, 'Retro Amiga'),
  (10, 'Widmo'),
  (11, 'Widmo kołowe'),
  (12, 'Spektrogram'),
  (13, 'Tryb słuchania'),
  (14, 'Oscyloskop'),
];

/// Stroboskop only after an explicit opt-in, and never with reduced motion.
List<(int, String)> availableScenes(UiPrefs prefs, {bool reducedMotion = false}) => [
  for (final m in visualizerModes)
    if (m.$1 != 8 || (prefs.get<bool>('viz.strobe', false) && !reducedMotion)) m,
];

String sceneName(int mode) => tr(visualizerModes.firstWhere((m) => m.$1 == mode, orElse: () => visualizerModes.first).$2);

/// Mytify colours of the scenes: teal, green, violet.
const mytifyPalette = [Color(0xff00c7bd), Color(0xff00e676), Color(0xff6b3dfa)];

/// Colours the scene shows now; eases towards [target] when the track changes.
class ScenePalette {
  List<Color> target = mytifyPalette, shown = mytifyPalette;
  void step(double dt) {
    final k = 1 - math.exp(-dt / .8);
    shown = [for (var i = 0; i < 3; i++) Color.lerp(shown[i], target[i], k)!];
  }
}

/// Loudness features from real band levels: bass, mids, highs, overall energy and a
/// beat pulse on bass onsets. Without data every value falls to zero.
class AudioFeatures {
  double bass = 0, mid = 0, high = 0, energy = 0, beat = 0;
  double _peak = -40, _slowBass = 0, _sinceBeat = 1;
  List<double> _bandPeak = const [];
  bool live = false;

  static double _avg(List<double> v, int from, int to) {
    var s = 0.0;
    for (var i = from; i < to; i++) {
      s += v[i];
    }
    return s / (to - from);
  }

  void step(double dt, List<double>? bands) {
    live = bands != null && bands.length >= 8;
    double tb = 0, tm = 0, th = 0;
    if (live) {
      final b = bands!;
      final loudest = b.reduce((a, c) => a > c ? a : c);
      _peak = loudest > _peak ? loudest : math.max(-40.0, _peak - dt * 4);
      if (_bandPeak.length != b.length) _bandPeak = List.filled(b.length, -60.0);
      const range = 28.0;
      final floor = _peak - range;
      // Mix of the whole-song level and each band's own recent peak, then lifted,
      // so quiet passages and thin high frequencies still move the picture.
      final norm = <double>[];
      for (var i = 0; i < b.length; i++) {
        _bandPeak[i] = b[i] > _bandPeak[i] ? b[i] : math.max(_peak - 30, _bandPeak[i] - dt * 3);
        final global = ((b[i] - floor) / range).clamp(0.0, 1.0);
        final local = ((b[i] - (_bandPeak[i] - 20)) / 20).clamp(0.0, 1.0);
        norm.add(math.pow(global * .5 + local * .5, .75).toDouble());
      }
      final n = norm.length;
      tb = _avg(norm, 0, n * 8 ~/ 40);
      tm = _avg(norm, n * 8 ~/ 40, n * 24 ~/ 40);
      th = _avg(norm, n * 24 ~/ 40, n);
    }
    double follow(double cur, double target) {
      final rate = target > cur ? 1 - math.exp(-dt / .025) : 1 - math.exp(-dt / .2);
      return cur + (target - cur) * rate;
    }

    bass = follow(bass, tb);
    mid = follow(mid, tm);
    high = follow(high, th);
    energy = follow(energy, (tb * .5 + tm * .35 + th * .15));
    _slowBass += (bass - _slowBass) * (1 - math.exp(-dt / .5));
    _sinceBeat += dt;
    if (live && bass - _slowBass > .07 && _sinceBeat > .22) {
      beat = 1;
      _sinceBeat = 0;
    }
    beat *= math.exp(-dt / .18);
  }
}

class VisualizerScreen extends StatefulWidget {
  final LibraryScreenState app;

  /// Opened by idle time on PC: any key, click or mouse move closes it.
  final bool screensaver;
  final bool listening;
  const VisualizerScreen({super.key, required this.app, this.screensaver = false,this.listening=false});
  @override
  State<VisualizerScreen> createState() => _VisualizerScreenState();
}

class _VisualizerScreenState extends State<VisualizerScreen> with SingleTickerProviderStateMixin, WidgetsBindingObserver {
  /// Loaded once per app run; a failed load falls back to the simple painter.
  static ui.FragmentProgram? _program;
  ui.FragmentShader? shader;
  late final ticker = createTicker(_tick);
  StreamSubscription<Object?>? _player;
  final features = AudioFeatures();
  final spectrum=SpectrumScene();
  late final waveform=WaveformFeed(app.repository.audioWaveform);
  late bool movingCover=app.prefs.get<bool>('viz.movingCover',false);
  String? _lastTrack;
  bool _reducedMotion=false;
  final palette = ScenePalette();
  String? _paletteFor;
  Offset? _firstPointer;
  final time = ValueNotifier<double>(0);
  Duration last = Duration.zero;
  double sceneTime = 0, noDataFor = 0;
  LevelFeed? feed;
  late bool controls = !widget.screensaver;
  bool resumed = true;
  Timer? hide;
  late int scene = _initialScene();

  int _initialScene() {
    if(widget.listening)return 13;
    final saved = widget.app.prefs.get<int>('viz.scene', 0);
    // Unknown or switched-off scene (e.g. Stroboskop turned off): Lot przez kosmos.
    return availableScenes(widget.app.prefs).any((m) => m.$1 == saved) ? saved : 4;
  }
  late bool coverColors = widget.app.prefs.get<bool>('viz.cover', true);

  LibraryScreenState get app => widget.app;
  bool get phone => !kIsWeb && defaultTargetPlatform == TargetPlatform.android;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    if (_program != null) {
      shader = _program!.fragmentShader();
    } else {
      unawaited(
        ui.FragmentProgram.fromAsset('shaders/visualizer.frag').then((p) {
          _program = p;
          if (mounted) setState(() => shader = p.fragmentShader());
        }, onError: (Object _) {}),
      );
    }
    app.visualizerOpen = true;
    _player = app.player.stream.snapshot.listen((_) => _sync());
    if (phone) {
      unawaited(SystemChrome.setEnabledSystemUIMode(SystemUiMode.immersiveSticky));
      unawaited(app.repository.keepScreenOn(true));
    } else if (app.canFloat) {
      unawaited(app.repository.windowAction({'action': 'mode', 'mode': 'fullscreen'}));
    }
    if (!widget.screensaver) _poke();
    _sync();
  }

  /// Cover colours of the current track, or the Mytify palette.
  void _updatePalette() {
    final cover = coverColors ? app.current?.cover : null;
    if (cover == _paletteFor) return;
    _paletteFor = cover;
    if (cover == null) {
      palette.target = mytifyPalette;
      return;
    }
    unawaited(CoverTint.palette(cover).then((p) {
      if (mounted && _paletteFor == cover) palette.target = p ?? mytifyPalette;
    }));
  }

  void _toggleCoverColors() {
    setState(() => coverColors = !coverColors);
    app.prefs.set('viz.cover', coverColors);
    _updatePalette();
    _poke();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    resumed = state == AppLifecycleState.resumed;
    _sync();
  }

  bool get _reduced => _reducedMotion;
  @override
  void didChangeDependencies(){
    super.didChangeDependencies();
    _reducedMotion=MediaQuery.maybeDisableAnimationsOf(context)??false;
    // Enforce reduced motion even when opening a previously saved strobe.
    if(!availableScenes(app.prefs,reducedMotion:_reducedMotion).any((m)=>m.$1==scene))scene=13;
    _sync();
  }

  /// Runs while playing and visible; paused, hidden or minimised freezes the picture.
  void _sync() {
    if (!mounted) return;
    _updatePalette();
    final s=app.player.state;
    final playing=s.playing && !s.buffering;
    if(_lastTrack!=s.currentId){_lastTrack=s.currentId;spectrum.clear();waveform.restart();noDataFor=0;}
    waveform.setActive(playing&&resumed&&scene==14&&!_reduced);
    final want = playing && resumed && scene!=13 && scene!=14 && !_reduced;
    if (want && feed == null) {
      feed = LevelFeed.current?..attach();
    } else if (!want && feed != null) {
      feed!.detach();
      feed = null;
    }
    if (!want){spectrum.clear();}
    if (want) {
      if (!ticker.isActive) {
        last = Duration.zero;
        ticker.start();
      }
    } else if (ticker.isActive) {
      ticker.stop();
    }
    if(!want){features.step(.1,null);time.value=sceneTime+.000001;}
    setState(() {});
  }

  void _tick(Duration elapsed) {
    final dt = ((elapsed - last).inMicroseconds / 1e6).clamp(0.0, .1);
    last = elapsed;
    final bands = feed?.bands;
    features.step(dt, bands);
    if(scene>=10&&scene<=12)spectrum.step(dt,bands);
    palette.step(dt);
    noDataFor = bands == null ? noDataFor + dt : 0;
    // Louder music moves the scene faster. Without data only a slow, even drift.
    final speed = features.live ? .15 + 1.6 * features.energy + .8 * features.beat : (app.player.state.playing ? .05 : 0.0);
    sceneTime += dt * (_reduced ? speed * .25 : speed);
    time.value = sceneTime;
    if (!app.player.state.playing && features.energy <= .01 && features.beat <= .01) ticker.stop();
  }

  void _poke() {
    if (widget.screensaver) return _close();
    hide?.cancel();
    if (!controls) setState(() => controls = true);
    if(scene==13)return;
    hide = Timer(const Duration(seconds: 3), () {
      if (mounted) setState(() => controls = false);
    });
  }

  void _scene(int delta) {
    final list = availableScenes(app.prefs, reducedMotion: MediaQuery.disableAnimationsOf(context));
    final at = list.indexWhere((m) => m.$1 == scene);
    setState(() => scene = list[((at < 0 ? 0 : at) + delta) % list.length].$1);
    spectrum.clear();
    app.prefs.set('viz.scene', scene);
    _sync();
    _poke();
  }

  bool _closing = false;
  void _close() {
    if (_closing) return;
    _closing = true;
    Navigator.of(context).maybePop();
  }

  @override
  void dispose() {
    app.visualizerOpen = false;
    hide?.cancel();
    feed?.detach();
    waveform.dispose();
    unawaited(_player?.cancel());
    WidgetsBinding.instance.removeObserver(this);
    ticker.dispose();
    shader?.dispose();
    time.dispose();
    if (phone) {
      unawaited(SystemChrome.setEnabledSystemUIMode(SystemUiMode.edgeToEdge));
      unawaited(app.repository.keepScreenOn(false));
    } else if (app.canFloat) {
      unawaited(app.repository.windowAction({'action': 'mode', 'mode': 'normal'}));
    }
    super.dispose();
  }

  KeyEventResult _key(FocusNode _, KeyEvent e) {
    if (e is! KeyDownEvent) return KeyEventResult.ignored;
    if (widget.screensaver) {
      _close();
      return KeyEventResult.handled;
    }
    final k = e.logicalKey;
    final ctrl = HardwareKeyboard.instance.isControlPressed;
    if (k == LogicalKeyboardKey.escape) {
      _close();
    } else if (k == LogicalKeyboardKey.space) {
      unawaited(app.togglePlay());
    } else if (ctrl && k == LogicalKeyboardKey.arrowRight) {
      unawaited(app.nextTrack());
    } else if (ctrl && k == LogicalKeyboardKey.arrowLeft) {
      unawaited(app.previousTrack());
    } else if (k == LogicalKeyboardKey.arrowRight) {
      _scene(1);
    } else if (k == LogicalKeyboardKey.arrowLeft) {
      _scene(-1);
    } else {
      return KeyEventResult.ignored;
    }
    _poke();
    return KeyEventResult.handled;
  }

  @override
  Widget build(BuildContext context) {
    final t = app.current;
    final s = app.player.state;
    final showControls=controls||scene==13;
    return Focus(
      autofocus: true,
      onKeyEvent: _key,
      child: MouseRegion(
        cursor: controls ? SystemMouseCursors.basic : SystemMouseCursors.none,
        onHover: (e) {
          // The screensaver ignores a tiny jitter of the mouse, any real move closes it.
          if (widget.screensaver) {
            final first = _firstPointer ??= e.position;
            if ((e.position - first).distance > 12) _close();
            return;
          }
          _poke();
        },
        child: GestureDetector(
          behavior: HitTestBehavior.opaque,
          onTap: () {
            if (widget.screensaver) return _close();
            if (controls) {
              hide?.cancel();
              setState(() => controls = false);
            } else {
              _poke();
            }
          },
          onHorizontalDragEnd: (d) {
            final v = d.primaryVelocity ?? 0;
            if (v.abs() > 300) _scene(v < 0 ? 1 : -1);
          },
          child: Material(
            color: Colors.black,
            child: Stack(
              fit: StackFit.expand,
              children: [
                RepaintBoundary(
                  child: scene==13?_listeningArt(t):
                    scene==14?CustomPaint(painter:WaveformPainter(waveform,const Color(0xff1db954))):
                    scene>=10?CustomPaint(painter:SpectrumPainter(data:spectrum,clock:time,scene:scene,colors:()=>palette.shown)):
                    CustomPaint(painter:_ScenePainter(shader: shader, time: time, features: features, scene: _reduced&&scene==8?0:scene, palette: palette)),
                ),
                AnimatedOpacity(
                  opacity: showControls ? 1 : 0,
                  duration: motion(context, Dur.standard),
                  child: IgnorePointer(
                    ignoring: !showControls,
                    child: SafeArea(
                      child: Padding(
                        padding: const EdgeInsets.all(Sp.l),
                        child: Column(
                          children: [
                            Row(
                              children: [
                                Image.asset('assets/mytify-badge.png', width: 22, height: 22),
                                const SizedBox(width: Sp.s),
                                const Text('Mytify', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700)),
                                const Spacer(),
                                IconAction(Icons.chevron_left_rounded, tr('Poprzednia wizualizacja (←)'), () => _scene(-1), color: secondaryText),
                                SizedBox(
                                  width: 84,
                                  child: Text(sceneName(scene), textAlign: TextAlign.center, style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600)),
                                ),
                                IconAction(Icons.chevron_right_rounded, tr('Następna wizualizacja (→)'), () => _scene(1), color: secondaryText),
                                const SizedBox(width: Sp.s),
                                if(scene==13)IconAction(Icons.motion_photos_on_outlined,tr('Animacja okładki'),(){
                                  setState(()=>movingCover=!movingCover);
                                  app.prefs.set('viz.movingCover',movingCover);
                                },active:movingCover,color:movingCover?accent:secondaryText)
                                else IconAction(
                                  Icons.palette_outlined,
                                  coverColors ? tr('Kolory okładki: włączone') : tr('Kolory okładki: wyłączone'),
                                  _toggleCoverColors,
                                  active: coverColors,
                                  color: coverColors ? accent : secondaryText,
                                ),
                                const SizedBox(width: Sp.s),
                                IconAction(Icons.close_rounded, tr('Zamknij wizualizację (Esc)'), _close, color: primaryText),
                              ],
                            ),
                            const Spacer(),
                            if (scene!=13 && scene!=14 && !_reduced && s.playing && noDataFor > 1.5)
                              Padding(
                                padding: EdgeInsets.only(bottom: Sp.m),
                                child: Text(
                                  tr('Brak danych o dźwięku z tego wyjścia: obraz nie reaguje na muzykę.'),
                                  style: TextStyle(fontSize: 12.5, color: secondaryText),
                                ),
                              ),
                            if(scene>=10&&scene<=12)Text(tr('Pasma częstotliwości · widok względny'),style:const TextStyle(color:Colors.white70,fontSize:11)),
                            if(scene==14)ValueListenableBuilder<WaveformFrame?>(valueListenable:waveform,builder:(_,frame,__)=>Text(
                              frame==null?tr('Brak próbek PCM'):tr('Mono PCM · {0} ms · przed regulacją głośności',[(frame.frames*1000/frame.sampleRate).toStringAsFixed(1)]),
                              style:const TextStyle(color:Colors.white70,fontSize:11))),
                            _bottom(t, s.playing),
                          ],
                        ),
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _listeningArt(Track? t)=>LayoutBuilder(builder:(context,box){
    final side=math.min(box.maxWidth*.72,box.maxHeight*.48).clamp(0.0,540.0).toDouble();
    return ColoredBox(color:const Color(0xff080a0b),child:Align(
      alignment:const Alignment(0,-.20),
      child:AnimatedSwitcher(duration:_reduced?Duration.zero:const Duration(milliseconds:350),
        child:Column(key:ValueKey(t?.id),mainAxisSize:MainAxisSize.min,children:[
          MovingArtwork(cover:t?.cover,size:side,moving:movingCover&&resumed&&!_reduced&&app.player.state.playing&&!app.player.state.buffering),
          const SizedBox(height:Sp.m),
          SizedBox(width:math.max(side,box.maxWidth*.65),child:Text(t?.title??tr('Wybierz utwór'),
            maxLines:2,overflow:TextOverflow.ellipsis,textAlign:TextAlign.center,
            style:TextStyle(color:Colors.white,fontSize:box.maxWidth<500?20:28,fontWeight:FontWeight.w700))),
          if(t!=null)SizedBox(width:math.max(side,box.maxWidth*.65),child:Text(t.displayArtist,
            maxLines:1,overflow:TextOverflow.ellipsis,textAlign:TextAlign.center,
            style:const TextStyle(color:Colors.white70,fontSize:14))),
        ])),
    ));
  });

  Widget _bottom(Track? t, bool playing) => LayoutBuilder(
    builder: (context, box) {
      final narrow = box.maxWidth < 560;
      final info = Row(
        children: [
          if (t != null && scene!=13) Artwork(t.cover, size: 44, radius: 6),
          const SizedBox(width: Sp.m),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(t?.title ?? tr('Wybierz utwór'), maxLines: 1, overflow: TextOverflow.ellipsis, style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w700)),
                if (t != null) Text(t.displayArtist, maxLines: 1, overflow: TextOverflow.ellipsis, style: Txt.meta),
              ],
            ),
          ),
          if (!narrow) TransportControls(app: app, play: 44, icon: 22, gap: Sp.xs),
        ],
      );
      return Container(
        constraints: const BoxConstraints(maxWidth: 720),
        padding: const EdgeInsets.all(Sp.m),
        decoration: BoxDecoration(
          color: Colors.black.withValues(alpha: .45),
          borderRadius: BorderRadius.circular(Rad.panel),
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            info,
            if (narrow) ...[
              const SizedBox(height: Sp.s),
              TransportControls(app: app, play: 52, icon: 24, gap: Sp.s),
            ],
            PlayerListener(app: app, builder: (context, s) => trackSeek(app, s, compact: true, timesBelow: false)),
          ],
        ),
      );
    },
  );
}

class _ScenePainter extends CustomPainter {
  final ui.FragmentShader? shader;
  final ValueNotifier<double> time;
  final AudioFeatures features;
  final int scene;
  final ScenePalette palette;
  _ScenePainter({required this.shader, required this.time, required this.features, required this.scene, required this.palette}) : super(repaint: time);

  @override
  void paint(Canvas canvas, Size size) {
    final f = features;
    final s = shader;
    if (s == null) {
      // Fallback when the GPU program is unavailable: soft glow driven by the same features.
      final c = size.center(Offset.zero);
      canvas.drawRect(Offset.zero & size, Paint()..color = const Color(0xff030609));
      for (var i = 0; i < 3; i++) {
        final a = time.value * (.3 + i * .17) + i * 2.1;
        final p = c + Offset(math.cos(a), math.sin(a * 1.3)) * size.shortestSide * (.18 + i * .07);
        final r = size.shortestSide * (.35 + f.bass * .25);
        canvas.drawCircle(
          p,
          r,
          Paint()
            ..shader = ui.Gradient.radial(p, r, [
              palette.shown[i].withValues(alpha: .25 + f.energy * .4),
              Colors.transparent,
            ]),
        );
      }
      return;
    }
    s
      ..setFloat(0, size.width)
      ..setFloat(1, size.height)
      ..setFloat(2, time.value)
      ..setFloat(3, f.bass)
      ..setFloat(4, f.mid)
      ..setFloat(5, f.high)
      ..setFloat(6, f.energy)
      ..setFloat(7, f.beat)
      ..setFloat(8, scene.toDouble());
    for (var i = 0; i < 3; i++) {
      final c = palette.shown[i];
      s
        ..setFloat(9 + i * 3, c.r)
        ..setFloat(10 + i * 3, c.g)
        ..setFloat(11 + i * 3, c.b);
    }
    canvas.drawRect(Offset.zero & size, Paint()..shader = s);
  }

  @override
  bool shouldRepaint(_ScenePainter old) => old.shader != shader || old.scene != scene;
}
