import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/autoeq.dart';
void main(){
 test('imports AutoEQ peak and shelf with exact settings',(){
 final p=AutoEqProfile.parse('Preamp: -6.4 dB\nFilter 1: ON PK Fc 100 Hz Gain 4.2 dB Q 0.7\nFilter 2: OFF HS Fc 8000 Hz Gain -2 dB Q 1.0');
 expect(p.preampDb,-6.4);expect(p.bands.length,2);
 expect(p.bands[0],{'enabled':true,'kind':'peak','hz':100.0,'db':4.2,'q':0.7});
 expect(p.bands[1]['enabled'],false);expect(p.bands[1]['kind'],'highShelf');
 });
 test('rejects unknown processing and out of range values',(){
 expect(()=>AutoEqProfile.parse('GraphicEQ: 20 1; 100 3'),throwsFormatException);
 expect(()=>AutoEqProfile.parse('Filter 1: ON PK Fc 0 Hz Gain 4 dB Q 1'),throwsFormatException);
 expect(()=>AutoEqProfile.parse('Preamp: 2 dB\nFilter 1: ON PK Fc 100 Hz Gain 4 dB Q 1'),throwsFormatException);
 });
}
