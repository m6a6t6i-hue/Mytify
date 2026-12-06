
import 'dart:math' as math;
import 'package:material_ui/material_ui.dart';
import 'widgets.dart';

/// Local animation of existing artwork, not a downloaded video or fabricated
/// album cover. Only runs in the explicitly enabled listening scene.
class MovingArtwork extends StatefulWidget{
  final String? cover;
  final double size;
  final bool moving;
  const MovingArtwork({super.key,required this.cover,required this.size,required this.moving});
  @override
  State<MovingArtwork> createState()=>_MovingArtworkState();
}
class _MovingArtworkState extends State<MovingArtwork> with SingleTickerProviderStateMixin{
  late final _animation=AnimationController(vsync:this,duration:const Duration(seconds:16));
  void _sync(){
    if(widget.moving&&widget.cover!=null){
      if(!_animation.isAnimating)_animation.repeat();
    }else{_animation.stop();_animation.value=0;}
  }
  @override
  void initState(){super.initState();_sync();}
  @override
  void didUpdateWidget(covariant MovingArtwork old){super.didUpdateWidget(old);_sync();}
  @override
  void dispose(){_animation.dispose();super.dispose();}
  @override
  Widget build(BuildContext context)=>ClipRRect(borderRadius:BorderRadius.circular(4),
    child:AnimatedBuilder(animation:_animation,
      child:Artwork(widget.cover,size:widget.size,radius:0),
      builder:(_,child){
        final phase=(1-math.cos(_animation.value*2*math.pi))*.5;
        return Transform.scale(scale:1+.035*phase,child:child);
      }));
}
