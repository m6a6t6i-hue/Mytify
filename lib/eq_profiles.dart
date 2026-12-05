/// Local, explicit device bindings. "auto" is a system route, not a physical DAC.
class EqDeviceProfiles {
  final Map<String,dynamic> _bindings;
  EqDeviceProfiles(Map<dynamic,dynamic> source):_bindings=Map<String,dynamic>.from(source);
  static bool supports(String id) => id.isNotEmpty && id!='auto' && !id.startsWith('dlna:') && !id.startsWith('test-') && !id.startsWith('android-usb:');
  Map<String,dynamic>? profile(String id){
    if(!supports(id))return null;
    final p=_bindings[id];
    if(p is! Map || p['bands'] is! List || p['preampDb'] is! num)return null;
    return Map<String,dynamic>.from(p);
  }
  void save(String id,String name,List<Map<String,dynamic>> bands,double preamp,bool enabled){
    if(!supports(id))return;
    _bindings[id]={'name':name.trim(),'bands':bands.take(20).map((b)=>Map<String,dynamic>.from(b)).toList(),'preampDb':preamp,'enabled':enabled};
  }
  void remove(String id)=>_bindings.remove(id);
  Map<String,dynamic> toJson()=>Map<String,dynamic>.from(_bindings);
  /// Never carry an explicitly bound headphone profile onto an unbound device.
  Map<String,dynamic>? transition(String from,String to){
    final next=profile(to);
    if(next!=null)return {'action':'parametricEqualizer','bands':next['bands'],'preampDb':next['preampDb'],'enabled':next['enabled']==true};
    final old=profile(from);
    if(old!=null)return {'action':'parametricEqualizer','bands':old['bands'],'preampDb':old['preampDb'],'enabled':false};
    return null;
  }
}
