
import 'dart:async';
import 'package:material_ui/material_ui.dart';

class WaveformFrame{
  final int sampleRate,frames;
  final List<(double,double)> points;
  const WaveformFrame(this.sampleRate,this.frames,this.points);
  static WaveformFrame? parse(Map<String,dynamic>? value){
    if(value==null)return null;
    final rate=value['sampleRate'],frames=value['frames'],raw=value['points'];
    if(rate is! int||rate<=0||rate>768000||frames is! int||frames!=2048||raw is! List||raw.length!=128)return null;
    final points=<(double,double)>[];
    for(final item in raw){
      if(item is! List||item.length!=2||item[0] is! num||item[1] is! num)return null;
      final lo=(item[0] as num).toDouble(),hi=(item[1] as num).toDouble();
      if(!lo.isFinite||!hi.isFinite||lo>hi||lo< -1||hi>1)return null;
      points.add((lo,hi));
    }
    return WaveformFrame(rate,frames,List.unmodifiable(points));
  }
}
class WaveformFeed extends ValueNotifier<WaveformFrame?>{
  final Future<Map<String,dynamic>?> Function() read;
  WaveformFeed(this.read):super(null);
  Timer? _timer;
  int _epoch=0;
  bool _active=false;
  void setActive(bool active){
    if(_active==active)return;
    _active=active;_epoch++;
    _timer?.cancel();
    if(active){unawaited(_poll(_epoch));}else{value=null;}
  }
  void restart(){if(_active){setActive(false);setActive(true);}}
  Future<void> _poll(int epoch) async{
    WaveformFrame? frame;
    try{frame=WaveformFrame.parse(await read());}catch(_){}
    if(!_active||epoch!=_epoch)return;
    value=frame;
    _timer=Timer(Duration(milliseconds:frame==null?300:50),()=>unawaited(_poll(epoch)));
  }
  @override
  void dispose(){setActive(false);super.dispose();}
}
class WaveformPainter extends CustomPainter{
  final WaveformFeed feed;
  final Color color;
  WaveformPainter(this.feed,this.color):super(repaint:feed);
  @override
  void paint(Canvas canvas,Size size){
    canvas.drawRect(Offset.zero & size,Paint()..color=const Color(0xff080a0b));
    final left=size.width*.07,width=size.width*.86,center=size.height*.47,amp=size.height*.26;
    final line=Paint()..color=Colors.white.withValues(alpha:.12)..strokeWidth=1;
    for(final offset in [-1.0,0.0,1.0]){
      final y=center+offset*amp;
      canvas.drawLine(Offset(left,y),Offset(left+width,y),line);
    }
    final frame=feed.value;
    if(frame==null)return;
    final paint=Paint()..color=color..strokeWidth=(width/128*.7).clamp(1.0,5.0).toDouble();
    for(var i=0;i<frame.points.length;i++){
      final (lo,hi)=frame.points[i];
      final x=left+(i+.5)*width/frame.points.length;
      canvas.drawLine(Offset(x,center-hi*amp),Offset(x,center-lo*amp),paint);
    }
  }
  @override
  bool shouldRepaint(covariant WaveformPainter old)=>old.feed!=feed||old.color!=color;
}
