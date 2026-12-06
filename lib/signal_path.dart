import 'package:material_ui/material_ui.dart';
import 'audio_models.dart';
import 'model.dart';
import 'design.dart';
import 'l10n.dart';

enum SignalRoute { local, exclusive, airplay, receiver, usbDirect, test }
class SignalStage {
  final String label, detail;
  final bool uncertain;
  const SignalStage(this.label,this.detail,{this.uncertain=false});
}

/// Report what the engine knows, not the DAC's assumed electrical output.
/// File metadata is a fallback for the SOURCE only, never for output.
class SignalPath {
  final SignalRoute route;
  final SignalStage source, processing, output;
  final String note;
  const SignalPath(this.route,this.source,this.processing,this.output,this.note);
  static int positive(dynamic value)=>value is num&&value.isFinite&&value>0?value.toInt():0;
  static String rate(int hz)=>'${(hz/1000).toStringAsFixed(hz%1000==0?0:hz%100==0?1:3)} kHz';
  static String format(int hz,int bits,[String? codec])=>[
    if(codec!=null&&codec.isNotEmpty)codec,
    if(bits>0)'$bits bit',
    if(hz>0)rate(hz)
  ].join(' · ');
  static bool receiver(String id)=>id.startsWith('dlna:')||id.startsWith('cast:');
  factory SignalPath.from(AudioSnapshot s,{Track? track,required bool android}){
    final o=s.output,src=s.source,id=s.selectedDevice;
    final t=track?.id==s.currentId?track:null;
    final hz=positive(src?['sampleRate']),bits=positive(src?['bitDepth']);
    final sourceHz=hz>0?hz:t?.sampleRate??0;
    final sourceBits=bits>0?bits:t?.bitDepth??0;
    final sourceText=s.radio!=null?[
      tr('Radio internetowe'),if(s.radio!['codec'] is String && (s.radio!['codec'] as String).isNotEmpty)s.radio!['codec'] as String,
      if(positive(s.radio!['bitrate'])>0)'${positive(s.radio!['bitrate'])} kb/s'
    ].join(' · '):format(sourceHz,sourceBits,t?.format);
    final input=SignalStage(tr('Źródło'),sourceText.isEmpty?tr('Format nieustalony'):sourceText,uncertain:sourceText.isEmpty);
    final name=(o?['physicalRouteName']??o?['name']??'').toString();
    final deviceName=name.isEmpty?tr('Urządzenie odtwarzania'):name;
    final outHz=positive(o?['sampleRate']);
    final activeDsp=[
      if(s.equalizer?['enabled']==true)'EQ',
      if(s.replayGain!=null&&s.replayGain!='off')'ReplayGain',
      if((s.crossfeed??0)>0)'Crossfeed',
      if(s.volumeAvailable&&s.volume<99.99)tr('Głośność {0}%',[s.volume.round()])
    ];
    if(o?['testSink']==true||id.startsWith('test-')){
      return SignalPath(SignalRoute.test,input,SignalStage(tr('Przetwarzanie'),tr('Wyjście testowe')),SignalStage(tr('Wyjście'),tr('Bez dźwięku')),tr('Wyjście testowe, bez dźwięku'));
    }
    if(receiver(id)){
      return SignalPath(SignalRoute.receiver,input,SignalStage(tr('Przetwarzanie'),tr('Dekodowanie w odbiorniku · bez lokalnego DSP')),
        SignalStage(tr('Wyjście'),deviceName,uncertain:true),tr('Parametry DAC-a odbiornika nie są raportowane.'));
    }
    if(id.startsWith('airplay:')){
      return SignalPath(SignalRoute.airplay,input,SignalStage(tr('Przetwarzanie'),[
        'ALAC · 16 bit / 44.1 kHz',...activeDsp
      ].join(' · ')),SignalStage(tr('Wyjście'),deviceName,uncertain:true),
        tr('Format transportu AirPlay, nie pomiar wyjścia DAC.'));
    }
    final direct=o?['usbDirectState'];
    if(o?['usbPcm32']==true||direct is String&&direct!='off'){
      final verified=o?['usbDirectRouteVerified']==true;
      final label=o?['usbPcm32']==true?'Native PCM32': 'USB Direct';
      final requested=format(positive(o?['usbDirectRate']),positive(o?['usbDirectBits']));
      return SignalPath(SignalRoute.usbDirect,input,SignalStage(tr('Przetwarzanie'),[
        label,if(requested.isNotEmpty)requested,if(direct=='blocked')tr('Odtwarzanie zablokowane'),if(direct=='armed')tr('Oczekiwanie na format PCM')
      ].join(' · ')),SignalStage(tr('Wyjście'),deviceName,uncertain:!verified),
        tr('Bit-perfect niezweryfikowane sprzętowo.'));
    }
    final exclusive=id.startsWith('exclusive:');
    final conversion=src?['resampled']==true&&hz>0&&outHz>0&&hz!=outHz;
    final processing=[
      if(s.directPcm&&s.directPcmExact)tr('Dokładne pakowanie ostatniego bufora PCM')
      else if(s.directPcm)tr('Bypass DSP · dokładność niepotwierdzona')
      else ...activeDsp,
      if(conversion)'${rate(hz)} → ${rate(outHz)}'
    ];
    final outputText=[deviceName,if(!android&&outHz>0)rate(outHz),if(!android&&o?['sampleFormat'] is String)o!['sampleFormat'] as String].join(' · ');
    return SignalPath(exclusive?SignalRoute.exclusive:SignalRoute.local,input,
      SignalStage(tr('Przetwarzanie'),processing.isEmpty?tr('Brak aktywnych korekcji'):processing.join(' · ')),
      SignalStage(tr('Wyjście'),outputText,uncertain:android||!exclusive||outHz==0),
      android?tr('Format fizycznego wyjścia wybiera Android.'):exclusive?tr('Bit-perfect niezweryfikowane sprzętowo.'):tr('Format silnika, nie pomiar wyjścia DAC.'));
  }
}

class SignalPathView extends StatelessWidget{
  final SignalPath path;
  final bool compact;
  const SignalPathView({super.key,required this.path,this.compact=false});
  @override Widget build(BuildContext context){
    final stages=[path.source,path.processing,path.output];
    final icons=[Icons.music_note_rounded,Icons.tune_rounded,Icons.speaker_outlined];
    return Padding(padding:EdgeInsets.symmetric(vertical:compact?Sp.xs:Sp.m),child:Column(
      crossAxisAlignment:CrossAxisAlignment.start,children:[
        if(!compact)Padding(padding:const EdgeInsets.only(bottom:Sp.m),child:Text(tr('Ścieżka sygnału'),style:Txt.item)),
        for(var i=0;i<stages.length;i++)Row(crossAxisAlignment:CrossAxisAlignment.start,children:[
          SizedBox(width:32,child:Column(children:[
            Icon(icons[i],size:18,color:stages[i].uncertain?secondaryText:accent),
            if(i<stages.length-1)Container(height:compact?18:24,width:1,color:softBorder),
          ])),
          const SizedBox(width:Sp.s),
          Expanded(child:Padding(padding:const EdgeInsets.only(bottom:Sp.s),child:Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
            Text(stages[i].label,style:Txt.meta),
            Text(stages[i].detail,style:Txt.itemDesktop,maxLines:compact?2:4,overflow:TextOverflow.ellipsis),
          ]))),
        ]),
        Padding(padding:const EdgeInsets.only(left:40),child:Text(path.note,style:Txt.meta)),
      ],
    ));
  }
}
