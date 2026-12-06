import 'dart:math' as math;
import 'package:material_ui/material_ui.dart';
import 'spectrum_scene.dart';

/// Uses the same 40 real band levels as the normal player. There is no
/// artificial signal when the current output does not provide samples.
class SpectrumPainter extends CustomPainter{
  final SpectrumScene data;
  final Listenable clock;
  final int scene;
  final List<Color> Function() colors;
  SpectrumPainter({required this.data,required this.clock,required this.scene,required this.colors}):super(repaint:clock);
  @override
  void paint(Canvas canvas,Size size){
    canvas.drawRect(Offset.zero & size,Paint()..color=const Color(0xff080a0b));
    if(!data.live)return;
    final palette=colors();
    final paint=Paint();
    if(scene==12){
      // Low to high horizontally, newest measured row at the bottom.
      final left=size.width*.07,width=size.width*.86;
      final top=size.height*.17,height=size.height*.60;
      final cellW=width/SpectrumScene.bands,cellH=height/SpectrumScene.rows;
      for(var age=0;age<data.count;age++){
        for(var i=0;i<SpectrumScene.bands;i++){
          final v=data.at(age,i);
          if(v<.015)continue;
          paint.color=Color.lerp(palette[0],palette[2],i/(SpectrumScene.bands-1))!.withValues(alpha:v.clamp(0.0,1.0).toDouble());
          canvas.drawRect(Rect.fromLTWH(left+i*cellW,top+height-(age+1)*cellH,cellW+.2,cellH+.2),paint);
        }
      }
      return;
    }
    if(scene==11){
      final center=Offset(size.width/2,size.height*.48);
      final radius=size.shortestSide*.18;
      paint.strokeWidth=math.max(1.0,size.shortestSide*.003);
      paint.strokeCap=StrokeCap.round;
      for(var i=0;i<SpectrumScene.bands;i++){
        final a=-math.pi/2+2*math.pi*i/SpectrumScene.bands;
        final unit=Offset(math.cos(a),math.sin(a));
        final len=data.levels[i]*size.shortestSide*.24;
        if(len<.5)continue;
        paint.color=Color.lerp(palette[0],palette[2],i/(SpectrumScene.bands-1))!;
        canvas.drawLine(center+unit*radius,center+unit*(radius+len),paint);
      }
      return;
    }
    final left=size.width*.07,width=size.width*.86,base=size.height*.74,height=size.height*.54;
    final w=width/SpectrumScene.bands;
    paint.color=Colors.white.withValues(alpha:.09);
    for(var i=0;i<=4;i++){
      final y=base-height*i/4;
      canvas.drawLine(Offset(left,y),Offset(left+width,y),paint);
    }
    for(var i=0;i<SpectrumScene.bands;i++){
      final h=data.levels[i]*height;
      paint.color=Color.lerp(palette[0],palette[1],i/(SpectrumScene.bands-1))!;
      canvas.drawRect(Rect.fromLTWH(left+i*w,base-h,w*.76,h),paint);
      if(data.peaks[i]>.01){
        paint.color=Colors.white.withValues(alpha:.75);
        canvas.drawRect(Rect.fromLTWH(left+i*w,base-data.peaks[i]*height,w*.76,2),paint);
      }
    }
  }
  @override
  bool shouldRepaint(covariant SpectrumPainter oldDelegate)=>oldDelegate.scene!=scene||oldDelegate.data!=data;
}
