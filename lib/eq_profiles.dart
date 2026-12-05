/// Local, explicit device bindings. "auto" is a system route, not a physical DAC.
class EqDeviceProfiles {
  final Map<String,dynamic> _bindings;
  EqDeviceProfiles(Map<dynamic,dynamic> source):_bindings=Map<String,dynamic>.from(source);
  static bool supports(String id) => id.isNotEmpty && id!='auto' && !id.startsWith('dlna:') && !id.startsWith('test-') && !id.startsWith('android-usb:');
  /// Only use an observed hardware identity, not a connected-device list or name.
  static String routeKey(String selected,Map<String,dynamic>? output){
    if(selected!='auto')return selected;
    final physical=output?['physicalProfileId'];
    if(physical is String && physical.startsWith('android-route:bt:') &&
        RegExp(r'^android-route:bt:[0-9a-f]{64}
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
  /// Startup uses the actual selected output and the last bound output marker.
  /// A saved profile is a snapshot, not an automatically overwritten preset.
  Map<String,dynamic>? restore(String selected,String lastBound,Map<String,dynamic>? equalizer){
    if(equalizer==null)return null;
    final next=profile(selected);
    if(next!=null){
      if(matches(next,equalizer))return null;
      return transition('',selected);
    }
    final old=profile(lastBound);
    if(old!=null && lastBound!=selected && matches(old,equalizer) && equalizer['enabled']==true){
      return transition(lastBound,selected);
    }
    return null;
  }
  static bool matches(Map<String,dynamic> profile,Map<String,dynamic> eq){
    if((profile['enabled']==true)!=(eq['enabled']==true))return false;
    final p=eq['parametric'];
    if(p is! Map || p['bands'] is! List || profile['bands'] is! List)return false;
    bool near(dynamic a,dynamic b)=>a is num && b is num && (a-b).abs()<0.0001;
    if(!near(p['preampDb'],profile['preampDb']))return false;
    final a=p['bands'] as List,b=profile['bands'] as List;
    if(a.length!=b.length)return false;
    for(var i=0;i<a.length;i++){
      final x=a[i],y=b[i];
      if(x is! Map || y is! Map || x['kind']!=y['kind'] ||
          (x['enabled']!=false)!=(y['enabled']!=false) ||
          !near(x['hz'],y['hz']) || !near(x['db'],y['db']) || !near(x['q'],y['q'])) {
        return false;
      }
    }
    return true;
  }
  /// Never carry an explicitly bound headphone profile onto an unbound device.
  Map<String,dynamic>? transition(String from,String to){
    final next=profile(to);
    if(next!=null)return {'action':'parametricEqualizer','bands':next['bands'],'preampDb':next['preampDb'],'enabled':next['enabled']==true};
    final old=profile(from);
    if(old!=null)return {'action':'parametricEqualizer','bands':old['bands'],'preampDb':old['preampDb'],'enabled':false};
    return null;
  }
}
).hasMatch(physical)) {
      return physical;
    }
    final endpoint=output?['deviceId'];
    if(endpoint is String && endpoint.startsWith('wasapi:') && output?['testSink']!=true) {
      return endpoint;
    }
    return 'auto';
  }
  static bool directLocked(Map<String,dynamic>? output)=>
      output?['usbPcm32']==true ||
      (output?['usbDirectState'] is String && output?['usbDirectState']!='off');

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
  /// Startup uses the actual selected output and the last bound output marker.
  /// A saved profile is a snapshot, not an automatically overwritten preset.
  Map<String,dynamic>? restore(String selected,String lastBound,Map<String,dynamic>? equalizer){
    if(equalizer==null)return null;
    final next=profile(selected);
    if(next!=null){
      if(matches(next,equalizer))return null;
      return transition('',selected);
    }
    final old=profile(lastBound);
    if(old!=null && lastBound!=selected && matches(old,equalizer) && equalizer['enabled']==true){
      return transition(lastBound,selected);
    }
    return null;
  }
  static bool matches(Map<String,dynamic> profile,Map<String,dynamic> eq){
    if((profile['enabled']==true)!=(eq['enabled']==true))return false;
    final p=eq['parametric'];
    if(p is! Map || p['bands'] is! List || profile['bands'] is! List)return false;
    bool near(dynamic a,dynamic b)=>a is num && b is num && (a-b).abs()<0.0001;
    if(!near(p['preampDb'],profile['preampDb']))return false;
    final a=p['bands'] as List,b=profile['bands'] as List;
    if(a.length!=b.length)return false;
    for(var i=0;i<a.length;i++){
      final x=a[i],y=b[i];
      if(x is! Map || y is! Map || x['kind']!=y['kind'] ||
          (x['enabled']!=false)!=(y['enabled']!=false) ||
          !near(x['hz'],y['hz']) || !near(x['db'],y['db']) || !near(x['q'],y['q'])) {
        return false;
      }
    }
    return true;
  }
  /// Never carry an explicitly bound headphone profile onto an unbound device.
  Map<String,dynamic>? transition(String from,String to){
    final next=profile(to);
    if(next!=null)return {'action':'parametricEqualizer','bands':next['bands'],'preampDb':next['preampDb'],'enabled':next['enabled']==true};
    final old=profile(from);
    if(old!=null)return {'action':'parametricEqualizer','bands':old['bands'],'preampDb':old['preampDb'],'enabled':false};
    return null;
  }
}
