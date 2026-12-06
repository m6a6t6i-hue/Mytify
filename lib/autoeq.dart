/// Offline parser for AutoEQ / Equalizer APO parametric presets.
class AutoEqProfile {
  final double preampDb;
  final List<Map<String,dynamic>> bands;
  const AutoEqProfile(this.preampDb,this.bands);

  static AutoEqProfile parse(String text) {
    if(text.length>65536) throw const FormatException('Preset is too large');
    final pre=RegExp(r'^Preamp:\s*([+-]?\d+(?:[.,]\d+)?)\s*dB\s*$',caseSensitive:false);
    final filter=RegExp(r'^Filter\s+\d+:\s*(ON|OFF)\s+([A-Z]+)\s+Fc\s+([+-]?\d+(?:[.,]\d+)?)\s*Hz(?:\s+Gain\s+([+-]?\d+(?:[.,]\d+)?)\s*dB)?\s+Q\s+([+-]?\d+(?:[.,]\d+)?)\s*$',caseSensitive:false);
    const kinds={'PK':'peak','LS':'lowShelf','HS':'highShelf','LP':'lowPass','HP':'highPass','NO':'notch'};
    double number(String? s,double min,double max){
      final v=double.tryParse((s??'').replaceAll(',','.'));
      if(v==null||!v.isFinite||v<min||v>max)throw FormatException('Value outside supported range: $s');
      return v;
    }
    double gain=0;
    bool hadPreamp=false;
    final bands=<Map<String,dynamic>>[];
    for(final raw in text.split(RegExp(r'\r?\n'))){
      final line=raw.replaceFirst('\uFEFF','').trim();
      if(line.isEmpty||line.startsWith('#')||line.startsWith(';'))continue;
      final p=pre.firstMatch(line);
      if(p!=null){
        if(hadPreamp)throw const FormatException('Duplicate preamp');
        hadPreamp=true;gain=number(p[1],-60,0);continue;
      }
      final f=filter.firstMatch(line);
      if(f==null)throw FormatException('Unsupported line: $line');
      final kind=kinds[f[2]!.toUpperCase()];
      if(kind==null)throw FormatException('Unsupported filter: ${f[2]}');
      if(bands.length>=20)throw const FormatException('Maximum 20 filters');
      final needsGain=['peak','lowShelf','highShelf'].contains(kind);
      bands.add({'enabled':f[1]!.toUpperCase()=='ON','kind':kind,
        'hz':number(f[3],20,20000),'db':needsGain?number(f[4],-24,24):0.0,
        'q':number(f[5],.1,18)});
    }
    if(bands.isEmpty)throw const FormatException('No supported filters found');
    return AutoEqProfile(gain,bands);
  }
}
