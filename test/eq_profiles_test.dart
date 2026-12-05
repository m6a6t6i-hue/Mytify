import 'package:flutter_test/flutter_test.dart';
import 'package:mytify/eq_profiles.dart';
void main(){
 test('profile follows explicit device and does not leak to unbound output',(){
  final p=EqDeviceProfiles({});
  p.save('wasapi:a','Headphones',[{'kind':'peak','hz':1000.0,'db':-3.0,'q':1.0,'enabled':true}],-6,true);
  final restored=EqDeviceProfiles(p.toJson());
  expect(restored.transition('auto','wasapi:a')?['enabled'],true);
  expect(restored.transition('wasapi:a','wasapi:b')?['enabled'],false);
  expect(restored.transition('wasapi:b','auto'),isNull);
  restored.remove('wasapi:a');
  expect(restored.profile('wasapi:a'),isNull);
 });
 test('system default and DLNA are not physical profile bindings',(){
  final p=EqDeviceProfiles({});
  p.save('auto','Unknown',[],0,true);
  p.save('dlna:x','Remote',[],0,true);
  expect(p.toJson(),isEmpty);
 });
}
