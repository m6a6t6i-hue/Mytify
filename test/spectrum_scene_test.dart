
import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/spectrum_scene.dart';
void main(){
 test('real bands update peaks and bounded history; missing signal clears',(){
   final s=SpectrumScene();
   final b=List<double>.filled(40,-72)..[3]=0;
   for(var i=0;i<300;i++){s.step(.08,b);}
   expect(s.live,true);
   expect(s.count,SpectrumScene.rows);
   expect(s.levels[3],closeTo(1,.01));
   expect(s.levels[0],0);
   expect(s.at(0,3),closeTo(1,.01));
   s.step(.08,null);
   expect(s.live,false);
   expect(s.count,0);
   expect(s.levels[3],0);
 });
 test('invalid band count and nonfinite values never synthesize signal',(){
   final s=SpectrumScene();
   s.step(.08,List<double>.filled(39,0));
   expect(s.live,false);
   s.step(.08,List<double>.filled(40,double.nan));
   expect(s.live,false);
 });
}
