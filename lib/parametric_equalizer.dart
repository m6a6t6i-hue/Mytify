import 'package:material_ui/material_ui.dart';
import 'audio_models.dart';
import 'autoeq.dart';
import 'design.dart';
import 'equalizer.dart';
import 'eq_profiles.dart';
import 'l10n.dart';
import 'main.dart';

const peqKinds = <String, String>{
  'peak': 'Peak', 'lowShelf': 'Low shelf', 'highShelf': 'High shelf',
  'lowPass': 'Low pass', 'highPass': 'High pass', 'notch': 'Notch',
};

class EqualizerModePanel extends StatefulWidget {
  final LibraryScreenState app;
  final AudioSnapshot snapshot;
  const EqualizerModePanel({super.key, required this.app, required this.snapshot});
  @override
  State<EqualizerModePanel> createState() => _EqualizerModePanelState();
}
class _EqualizerModePanelState extends State<EqualizerModePanel> {
  List<Map<String, dynamic>> saved = [];
  double savedPreamp = 0;
  bool busy = false;
  Map<String, dynamic>? get advanced {
    final p = widget.snapshot.equalizer?['parametric'];
    return p is Map ? Map<String, dynamic>.from(p) : null;
  }
  List<Map<String, dynamic>> get bands => [
    for (final b in (advanced?['bands'] as List? ?? const []))
      if (b is Map) Map<String, dynamic>.from(b),
  ];
  double get preamp => (advanced?['preampDb'] as num?)?.toDouble() ?? 0;
  bool get enabled => widget.snapshot.equalizer?['enabled'] == true;
  Future<void> send(Map<String, dynamic> command) async {
    if (busy) return;
    setState(() => busy = true);
    try {
      await widget.app.player.command(command);
    } catch (e) {
      widget.app.message(tr('Nie udało się zmienić korektora: {0}', [e]));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }
  Future<void> apply(List<Map<String, dynamic>> filters, double gain, bool on) => send({
    'action': 'parametricEqualizer', 'enabled': on, 'bands': filters, 'preampDb': gain,
  });
  Future<void> mode(bool parametric) async {
    if (parametric) {
      await apply(saved, savedPreamp, false);
    } else {
      saved = bands;
      savedPreamp = preamp;
      await send({'action':'equalizer','enabled':false,'gains':eqFrom(widget.snapshot)?.$2 ?? List.filled(10,0.0)});
    }
  }
  Future<void> edit(int? index) async {
    final items = bands;
    final result = await showDialog<Map<String, dynamic>>(context: context,
      builder: (context) => _BandDialog(band: index == null ? null : items[index]));
    if (!mounted || result == null) return;
    if (index == null) { items.add(result); } else { items[index] = result; }
    await apply(items, preamp, enabled);
  }
  Future<void> editPreamp() async {
    final result = await showDialog<double>(context: context, builder: (context) => _PreampDialog(value: preamp));
    if (mounted && result != null) await apply(bands, result, enabled);
  }
  Future<void> bindProfile() async {
    final id=widget.app.outputs.profileDevice(widget.snapshot);
    final items=bands;
    final gain=preamp;
    final on=enabled;
    final name=await showDialog<String>(context:context,builder:(_)=>const _ProfileNameDialog());
    if(!mounted||name==null||widget.app.outputs.profileDevice(widget.app.player.state)!=id)return;
    final profiles=widget.app.outputs.eqProfiles;
    profiles.save(id,name,items,gain,on);
    widget.app.outputs.saveEqProfiles(profiles);
    widget.app.outputs.markEqBinding(id);
    setState((){});
  }
  Future<void> importAutoEq() async {
    final result=await showDialog<AutoEqProfile>(context:context,builder:(_)=>const _AutoEqDialog());
    if(!mounted||result==null)return;
    await apply(result.bands,result.preampDb,false);
  }
  @override
  Widget build(BuildContext context) {
    final param = advanced != null;
    final items = bands;
    final device=widget.app.outputs.profileDevice(widget.snapshot);
    final binding=widget.app.outputs.eqProfiles.profile(device);
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      Wrap(spacing: Sp.s, children: [
        ChoiceChip(label: Text(tr('Graficzny')), selected: !param, onSelected: busy || !param ? null : (_) => mode(false)),
        ChoiceChip(label: Text(tr('Parametryczny')), selected: param, onSelected: busy || param ? null : (_) => mode(true)),
      ]),
      Align(alignment: Alignment.centerLeft, child: TextButton.icon(icon: const Icon(Icons.download), label: Text(tr('Import AutoEQ')), onPressed: busy ? null : importAutoEq)),
      if (!param) EqualizerPanel(app: widget.app, snapshot: widget.snapshot)
      else ...[
        if (EqDeviceProfiles.supports(device) && !EqDeviceProfiles.directLocked(widget.snapshot.output)) ...[
          ListTile(contentPadding:EdgeInsets.zero,title:Text(tr('Profil urządzenia')),
            subtitle:Text([if(widget.snapshot.output?['physicalRouteName'] case final String name)name, binding==null?tr('Brak przypisanego profilu'):binding['name'].toString()].join(' · ')),
            trailing:binding==null?null:IconButton(tooltip:tr('Usuń'),icon:const Icon(Icons.close),onPressed:busy?null:(){final p=widget.app.outputs.eqProfiles;p.remove(device);widget.app.outputs.saveEqProfiles(p);widget.app.outputs.markEqBinding(device);setState((){});}),
            onTap:busy?null:bindProfile),
          Align(alignment:Alignment.centerLeft,child:TextButton.icon(icon:const Icon(Icons.save_outlined),label:Text(tr('Zapisz profil dla tego wyjścia')),onPressed:busy||items.isEmpty?null:bindProfile)),
        ],
        if(device=='auto' && !EqDeviceProfiles.directLocked(widget.snapshot.output))
          Text(tr('Profil urządzenia dostępny po rozpoznaniu wyjścia audio.'),style:Ctl.label),
        SwitchListTile(contentPadding: EdgeInsets.zero, title: Text(tr('Korektor')), value: enabled,
          onChanged: busy ? null : (on) => apply(items, preamp, on)),
        ListTile(contentPadding: EdgeInsets.zero, title: Text(tr('Preamp')), subtitle: Text(tr('Automatyczna rezerwa dla podbić')), trailing: Text('${preamp.toStringAsFixed(1)} dB'), onTap: busy ? null : editPreamp),
        for (var i = 0; i < items.length; i++) ListTile(
          contentPadding: EdgeInsets.zero,
          leading: Checkbox(value: items[i]['enabled'] != false, onChanged: busy ? null : (v) {
            items[i]['enabled'] = v == true; apply(items, preamp, enabled);
          }),
          title: Text('${i+1}. ${peqKinds[items[i]['kind']] ?? 'Peak'} · ${items[i]['hz']} Hz'),
          subtitle: Text('${items[i]['db']} dB · Q ${items[i]['q']}'),
          onTap: busy ? null : () => edit(i),
          trailing: IconButton(tooltip: tr('Usuń'), icon: const Icon(Icons.close), onPressed: busy ? null : () {
            items.removeAt(i); apply(items, preamp, enabled);
          }),
        ),
        Align(alignment: Alignment.centerLeft, child: TextButton.icon(
          icon: const Icon(Icons.add), label: Text('${tr('Dodaj filtr')} (${items.length}/20)'),
          onPressed: busy || items.length >= 20 ? null : () => edit(null))),
      ],
    ]);
  }
}
class _BandDialog extends StatefulWidget {
  final Map<String,dynamic>? band;
  const _BandDialog({this.band});
  @override State<_BandDialog> createState() => _BandDialogState();
}
class _BandDialogState extends State<_BandDialog> {
  final form = GlobalKey<FormState>();
  late String kind;
  late TextEditingController hz, db, q;
  @override void initState() {
    super.initState();
    kind = peqKinds.containsKey(widget.band?['kind']) ? widget.band!['kind'] as String : 'peak';
    hz=TextEditingController(text:'${widget.band?['hz'] ?? 1000}');
    db=TextEditingController(text:'${widget.band?['db'] ?? 0}');
    q=TextEditingController(text:'${widget.band?['q'] ?? 1}');
  }
  @override void dispose(){hz.dispose();db.dispose();q.dispose();super.dispose();}
  double? parse(String? s) => double.tryParse((s ?? '').replaceAll(',', '.'));
  Widget field(String label, TextEditingController c, double min, double max) => TextFormField(
    controller:c, decoration:InputDecoration(labelText:label),
    keyboardType:const TextInputType.numberWithOptions(decimal:true,signed:true),
    validator:(s){final v=parse(s);return v==null||!v.isFinite||v<min||v>max ? '$min – $max' : null;},
  );
  @override Widget build(BuildContext context)=>AlertDialog(
    title:Text(tr('Filtr parametryczny')),
    content:SingleChildScrollView(child:Form(key:form, child:Column(mainAxisSize:MainAxisSize.min,children:[
      DropdownButtonFormField<String>(initialValue:kind,items:[for(final e in peqKinds.entries) DropdownMenuItem(value:e.key,child:Text(e.value))],
        onChanged:(v){if(v!=null)setState(()=>kind=v);}),
      field('Hz',hz,20,20000),field('Gain (dB)',db,-24,24),field('Q',q,0.1,18),
    ]))),
    actions:[
      TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
      FilledButton(onPressed:(){if(form.currentState!.validate())Navigator.pop(context,{'kind':kind,'hz':parse(hz.text)!,'db':parse(db.text)!,'q':parse(q.text)!,'enabled':widget.band?['enabled']!=false});},child:Text(tr('Zastosuj'))),
    ],
  );
}
class _PreampDialog extends StatefulWidget {
  final double value;
  const _PreampDialog({required this.value});
  @override State<_PreampDialog> createState()=>_PreampDialogState();
}
class _PreampDialogState extends State<_PreampDialog> {
  late double value=widget.value.clamp(-60.0,0.0).toDouble();
  @override Widget build(BuildContext context)=>AlertDialog(title:Text(tr('Preamp')),
    content:Column(mainAxisSize:MainAxisSize.min,children:[Text('${value.toStringAsFixed(1)} dB'),
      Slider(value:value,min:-60,max:0,divisions:120,onChanged:(v)=>setState(()=>value=v))]),
    actions:[TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
      FilledButton(onPressed:()=>Navigator.pop(context,value),child:Text(tr('Zastosuj')))]);
}

class _AutoEqDialog extends StatefulWidget {
  const _AutoEqDialog();
  @override State<_AutoEqDialog> createState()=>_AutoEqDialogState();
}
class _AutoEqDialogState extends State<_AutoEqDialog> {
  final controller=TextEditingController();
  String? error;
  @override void dispose(){controller.dispose();super.dispose();}
  @override Widget build(BuildContext context)=>AlertDialog(
    title:Text(tr('Import AutoEQ')),
    content:SizedBox(width:560,child:SingleChildScrollView(child:Column(mainAxisSize:MainAxisSize.min,children:[
      Text(tr('Wklej profil parametryczny AutoEQ (Equalizer APO). Import zastępuje filtry, ale pozostawia korektor wyłączony.')),
      const SizedBox(height:12),
      TextField(controller:controller,minLines:5,maxLines:10,decoration:InputDecoration(hintText:'Preamp: -6.0 dB\nFilter 1: ON PK Fc 100 Hz Gain 3 dB Q 1.0',errorText:error),onChanged:(_){if(error!=null)setState(()=>error=null);}),
    ]))),
    actions:[TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
      FilledButton(onPressed:(){try{Navigator.pop(context,AutoEqProfile.parse(controller.text));}on FormatException catch(e){setState(()=>error=e.message.toString());}},child:Text(tr('Importuj')))],
  );
}

class _ProfileNameDialog extends StatefulWidget {
  const _ProfileNameDialog();
  @override State<_ProfileNameDialog> createState()=>_ProfileNameDialogState();
}
class _ProfileNameDialogState extends State<_ProfileNameDialog> {
  final name=TextEditingController();
  @override void dispose(){name.dispose();super.dispose();}
  @override Widget build(BuildContext context)=>AlertDialog(
    title:Text(tr('Zapisz profil dla tego wyjścia')),
    content:TextField(controller:name,maxLength:80,decoration:InputDecoration(labelText:tr('Nazwa profilu')),onChanged:(_)=>setState((){})),
    actions:[TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
      FilledButton(onPressed:name.text.trim().isEmpty?null:()=>Navigator.pop(context,name.text.trim()),child:Text(tr('Zapisz')))],
  );
}
