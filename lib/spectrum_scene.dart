import 'dart:math' as math;
import 'dart:typed_data';

/// Display-only data. Input is the engine's *tilted* log band levels,
/// not calibrated FFT magnitudes or a reconstructed audio waveform.
class SpectrumScene {
  static const bands=40, rows=96;
  final levels=Float32List(bands);
  final peaks=Float32List(bands);
  final history=Float32List(bands*rows);
  int head=0,count=0;
  bool live=false;
  double _elapsed=0;
  void clear(){
    levels.fillRange(0,bands,0);
    peaks.fillRange(0,bands,0);
    history.fillRange(0,history.length,0);
    head=0;count=0;live=false;_elapsed=0;
  }
  void step(double dt,List<double>? values){
    if(values==null||values.length!=bands||values.any((x)=>!x.isFinite)){
      if(live)clear();
      return;
    }
    live=true;
    dt=dt.clamp(0.0,.1).toDouble();
    for(var i=0;i<bands;i++){
      final target=((values[i]+72)/72).clamp(0.0,1.0).toDouble();
      final k=1-math.exp(-dt/(target>levels[i] ? .035 : .20));
      levels[i]=levels[i]+(target-levels[i])*k;
      peaks[i]=math.max(levels[i],peaks[i]-dt*.65);
    }
    _elapsed+=dt;
    if(_elapsed>=.08){
      _elapsed%=.08;
      history.setRange(head*bands,(head+1)*bands,levels);
      head=(head+1)%rows;
      count=math.min(rows,count+1);
    }
  }
  double at(int age,int band){
    if(age<0||age>=count||band<0||band>=bands)return 0;
    return history[((head-1-age+rows)%rows)*bands+band];
  }
}
