
import 'package:material_ui/material_ui.dart';
import 'main.dart';
import 'l10n.dart';
import 'playlists.dart';

Future<void> publishJellyfinPlaylist(LibraryScreenState app,MusicPlaylist playlist,{String protocol='jellyfin'}) async{
  final sources=app.librarySources.where((s)=>s.protocol==protocol).toList();
  if(sources.isEmpty||playlist.ids.isEmpty)return;
  final ids=List<String>.of(playlist.ids);
  if(protocol=='plex'&&ids.length>200){app.message(tr('Plex: maksymalnie 200 utworów w jednej wysyłanej kopii.'));return;}
  final selected=await showDialog<({String source,String name})>(
    context:app.context,builder:(_)=>_PublishDialog(sources:sources.map((s)=>(id:s.id,name:s.name)).toList(),name:playlist.name,count:ids.length,protocol:protocol));
  if(selected==null||!app.mounted)return;
  final nav=Navigator.of(app.context,rootNavigator:true);
  final route=DialogRoute<void>(context:app.context,barrierDismissible:false,builder:(_)=>PopScope(canPop:false,
    child:AlertDialog(content:Row(children:[const CircularProgressIndicator(),const SizedBox(width:16),Expanded(child:Text(tr('Wysyłanie playlisty…')))]))));
  nav.push(route);
  try{
    if(protocol=='plex'){await app.repository.publishPlex(selected.source,selected.name,ids);}else{await app.repository.publishJellyfin(selected.source,selected.name,ids);}
    if(app.mounted)app.message(tr(protocol=='plex'?'Utworzono kopię playlisty w Plex':'Utworzono kopię playlisty w Jellyfin'));
  }catch(_){
    if(app.mounted)app.message(tr('Nie potwierdzono wysłania playlisty. Wszystkie utwory muszą należeć do wybranego źródła. Odśwież bibliotekę przed ponowieniem.'));
  }finally{if(route.isActive)nav.removeRoute(route);}
}
class _PublishDialog extends StatefulWidget{
  final List<({String id,String name})> sources;
  final String name;
  final int count;
  final String protocol;
  const _PublishDialog({required this.sources,required this.name,required this.count,required this.protocol});
  @override
  State<_PublishDialog> createState()=>_PublishDialogState();
}
class _PublishDialogState extends State<_PublishDialog>{
  late String source=widget.sources.first.id;
  late final name=TextEditingController(text:widget.name);
  @override
  void dispose(){name.dispose();super.dispose();}
  @override
  Widget build(BuildContext context)=>AlertDialog(
    title:Text(tr(widget.protocol=='plex'?'Wyślij kopię do Plex':'Wyślij kopię do Jellyfin')),
    content:SingleChildScrollView(child:Column(mainAxisSize:MainAxisSize.min,crossAxisAlignment:CrossAxisAlignment.stretch,children:[
      DropdownButtonFormField<String>(initialValue:source,items:widget.sources.map((s)=>DropdownMenuItem(value:s.id,child:Text(s.name,overflow:TextOverflow.ellipsis))).toList(),
        isExpanded:true,onChanged:(v){if(v!=null)setState(()=>source=v);}),
      const SizedBox(height:12),
      TextField(controller:name,maxLength:100,decoration:InputDecoration(labelText:tr('Nazwa playlisty')),onChanged:(_)=>setState((){})),
      Text(tr('Utwory: {0}',[widget.count])),
      const SizedBox(height:8),
      Text(tr('Powstanie nowa prywatna playlista. Żadna istniejąca playlista nie zostanie zmieniona. Wszystkie utwory muszą należeć do wybranego serwera.')),
    ])),
    actions:[TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
      FilledButton(onPressed:name.text.trim().isEmpty?null:()=>Navigator.pop(context,(source:source,name:name.text.trim())),child:Text(tr('Wyślij kopię')))]);
}
