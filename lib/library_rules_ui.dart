
import 'package:material_ui/material_ui.dart';
import 'design.dart';
import 'l10n.dart';
import 'library_rules.dart';
import 'model.dart';

String ruleLabel(String key)=>tr(switch(key){
 'title'=>'Tytuł','artist'=>'Artysta','album'=>'Album','year'=>'Rok wydania',
 'track'=>'Numer utworu','filename'=>'Nazwa pliku','duration'=>'Długość',
 'format'=>'Format','rate'=>'Częstotliwość próbkowania','depth'=>'Głębia bitowa',
 'size'=>'Rozmiar pliku','added'=>'Ostatnio dodane','played'=>'Ostatnio słuchane','plays'=>'Najczęściej słuchane',
 _=>key,
});

typedef LibraryRuleResult=({LibraryRules filters,List<SortRule> sorts});
Future<LibraryRuleResult?> editLibraryRules(BuildContext context,List<Track> tracks,LibraryRules filters,List<SortRule> sorts)
 =>showDialog<LibraryRuleResult>(context:context,builder:(_)=>_RulesDialog(tracks:tracks,filters:filters,sorts:sorts));

class _RulesDialog extends StatefulWidget{
 final List<Track> tracks;
 final LibraryRules filters;
 final List<SortRule> sorts;
 const _RulesDialog({required this.tracks,required this.filters,required this.sorts});
 @override
 State<_RulesDialog> createState()=>_RulesDialogState();
}
class _RulesDialogState extends State<_RulesDialog>{
 late final values=widget.filters.toJson();
 late final rules=List<SortRule>.of(widget.sorts);
 Widget field(String key,String label,List<(String,String)> options){
   final current=values[key] as String? ?? '';
   return Padding(padding:const EdgeInsets.only(bottom:Sp.s),child:DropdownButtonFormField<String>(
     key:ValueKey(key+':'+current),
     initialValue:options.any((o)=>o.$1==current)?current:'',
     decoration:InputDecoration(labelText:label),
     isExpanded:true,
     items:[for(final (v,l) in options)DropdownMenuItem(value:v,child:Text(l,overflow:TextOverflow.ellipsis))],
     onChanged:(v)=>setState(()=>values[key]=v??''),
   ));
 }
 @override
 Widget build(BuildContext context){
   final formats=widget.tracks.map((t)=>t.format).where((s)=>s.isNotEmpty).toSet().toList()..sort();
   final years=widget.tracks.map((t)=>t.year).where((y)=>y>0).toSet().toList()..sort((a,b)=>b.compareTo(a));
   final selectedFormat=values['format'] as String? ?? '';
   if(selectedFormat.isNotEmpty&&!formats.contains(selectedFormat))formats.add(selectedFormat);
   final selectedYear=int.tryParse(values['year'] as String? ?? '');
   if(selectedYear!=null&&!years.contains(selectedYear))years.add(selectedYear);
   final any=tr('Wszystkie');
   return AlertDialog(
     title:Text(tr('Filtry i sortowanie')),
     content:SizedBox(width:460,child:SingleChildScrollView(child:Column(
       crossAxisAlignment:CrossAxisAlignment.stretch,mainAxisSize:MainAxisSize.min,children:[
       field('format',tr('Format'),[('',any),for(final f in formats)(f,f)]),
       field('quality',tr('Jakość audio'),[('',any),('lossless','Lossless'),('hires','Hi-Res'),('lossy',tr('Stratna')),('unknown',tr('Nieznana'))]),
       field('availability',tr('Dostępność'),[('',any),('available',tr('Dostępne')),('offline',tr('Pobrane')),('remote',tr('Źródło sieciowe')),('missing',tr('Niedostępne'))]),
       field('liked',tr('Polubione'),[('',any),('yes',tr('Tylko polubione')),('no',tr('Niepolubione'))]),
       field('year',tr('Rok wydania'),[('',any),('unknown',tr('Nieznany')),for(final y in years)(y.toString(),y.toString())]),
       const SizedBox(height:Sp.m),
       Text(tr('Kolejność sortowania'),style:Txt.title),
       for(var i=0;i<rules.length;i++)Row(children:[
         Text((i+1).toString()+'.'),
         const SizedBox(width:Sp.s),
         Expanded(child:DropdownButton<String>(
           isExpanded:true,value:rules[i].field,
           items:[for(final k in SortRule.fields)
             if(k==rules[i].field || !rules.any((r)=>r.field==k))DropdownMenuItem(value:k,child:Text(ruleLabel(k),overflow:TextOverflow.ellipsis))],
           onChanged:(v){if(v!=null){setState(()=>rules[i]=SortRule(v,descending:rules[i].descending));}},
         )),
         IconButton(tooltip:tr(rules[i].descending?'Malejąco':'Rosnąco'),onPressed:()=>setState(()=>rules[i]=SortRule(rules[i].field,descending:!rules[i].descending)),icon:Icon(rules[i].descending?Icons.arrow_downward:Icons.arrow_upward)),
         IconButton(onPressed:()=>setState(()=>rules.removeAt(i)),icon:const Icon(Icons.close)),
       ]),
       if(rules.length<3)TextButton.icon(
         onPressed:()=>setState(()=>rules.add(SortRule(SortRule.fields.firstWhere((k)=>!rules.any((r)=>r.field==k))))),
         icon:const Icon(Icons.add),label:Text(tr('Dodaj poziom sortowania'))),
     ]))),
     actions:[
       TextButton(onPressed:()=>setState((){values..clear()..addAll(const LibraryRules().toJson());rules.clear();}),child:Text(tr('Wyczyść'))),
       TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
       FilledButton(onPressed:()=>Navigator.pop(context,(filters:LibraryRules.fromJson(values),sorts:List<SortRule>.of(rules))),child:Text(tr('Zastosuj'))),
     ],
   );
 }
}
