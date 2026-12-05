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
 test('startup restores saved snapshot and clears only a matching stale binding',(){
  final p=EqDeviceProfiles({});
  final bands=[<String,dynamic>{'kind':'peak','hz':1000.0,'db':-3.0,'q':1.0,'enabled':true}];
  p.save('wasapi:a','Headphones',bands,-6,true);
  final eq=<String,dynamic>{'enabled':true,'parametric':{'bands':bands,'preampDb':-6.0}};
  expect(p.restore('wasapi:a','',eq),isNull);
  expect(p.restore('wasapi:a','',{'enabled':false})?['enabled'],true);
  expect(p.restore('auto','wasapi:a',eq)?['enabled'],false);
  expect(p.restore('auto','wasapi:a',{'enabled':true,'gains':[1,2]}),isNull);
  expect(p.restore('wasapi:a','',null),isNull);
 });
 test('physical route keys only come from observed stable identities',(){
  final bt='android-route:bt:${List.filled(64,'a').join()}';
  expect(EqDeviceProfiles.routeKey('auto',{'physicalProfileId':bt}),bt);
  expect(EqDeviceProfiles.routeKey('auto',{'physicalProfileId':'android-route:bt:unknown'}),'auto');
  expect(EqDeviceProfiles.routeKey('auto',{'physicalRouteName':'My headphones'}),'auto');
  expect(EqDeviceProfiles.routeKey('auto',{'deviceId':'wasapi:abc'}),'wasapi:abc');
  expect(EqDeviceProfiles.routeKey('auto',{'deviceId':'wasapi:abc','testSink':true}),'auto');
  expect(EqDeviceProfiles.routeKey('exclusive:wasapi:abc',{'deviceId':'wasapi:abc'}),'exclusive:wasapi:abc');
  expect(EqDeviceProfiles.directLocked({'usbDirectState':'requested'}),true);
  expect(EqDeviceProfiles.directLocked({'usbPcm32':true}),true);
  expect(EqDeviceProfiles.directLocked({'usbDirectState':'off'}),false);
 });
 test('system default and DLNA are not physical profile bindings',(){
  final p=EqDeviceProfiles({});
  p.save('auto','Unknown',[],0,true);
  p.save('dlna:x','Remote',[],0,true);
  expect(p.toJson(),isEmpty);
 });
}
