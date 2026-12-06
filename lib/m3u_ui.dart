
import 'dart:async';
import 'package:material_ui/material_ui.dart';
import 'main.dart';
import 'model.dart';
import 'l10n.dart';
import 'm3u.dart';

Future<M3uIndex> _locations(LibraryScreenState app) async{
  final rows=<M3uLocation>[];
  for(final source in app.librarySources){
    if(const {'webdav','subsonic','jellyfin'}.contains(source.kind)||const {'webdav','subsonic','jellyfin'}.contains(source.protocol))continue;
    final items=await app.repository.folderLocations(source.id);
    for(final row in items){
      final id=row['id'] as String?;
      final name=row['name'] as String?;
      if(id==null||name==null||!app.index.byId.containsKey(id))continue;
      final dirs=(row['folders'] as List? ?? []).cast<String>();
      final physical=row['physicalPath'] as String? ?? '';
      final relative=dirs.isEmpty?'':[...dirs,name].join('/');
      rows.add(M3uLocation(id,relative,physical,row['available']==true));
    }
  }
  return M3uIndex(rows);
}

Future<T?> _busy<T>(BuildContext context,Future<T> Function() work) async{
  if(!context.mounted)return null;
  final nav=Navigator.of(context,rootNavigator:true);
  final route=DialogRoute<void>(context:context,barrierDismissible:false,builder:(_)=>PopScope(
    canPop:false,child:AlertDialog(content:Row(children:[const CircularProgressIndicator(),
      const SizedBox(width:16),Expanded(child:Text(tr('Przygotowywanie playlisty…')))]))));
  unawaited(nav.push(route));
  try{return await work();}
  finally{if(route.isActive)nav.removeRoute(route);}
}

Future<void> importM3u(LibraryScreenState app,BuildContext context) async{
  final repo=app.playlistRepo;
  if(repo==null)return;
  try{
    final file=await app.repository.pickM3u();
    if(file==null||!context.mounted||!app.mounted)return;
    final doc=M3uDocument.parse(file['text'] as String);
    final index=await _busy(context,()=>_locations(app));
    if(index==null||!context.mounted||!app.mounted)return;
    final match=index.resolve(doc,base:file['base'] as String? ?? '');
    final name=(file['name'] as String? ?? 'Playlist').trim();
    final selected=await showDialog<String>(context:context,builder:(_)=>_ImportPreview(name:name,match:match));
    if(selected==null||!app.mounted)return;
    final before=app.playlists.map((p)=>p.id).toSet();
    await repo.savePlaylist(null,selected,match.ids);
    final all=await repo.playlists();
    if(!app.mounted)return;
    app.refresh(()=>app.playlists=all);
    final created=all.where((p)=>!before.contains(p.id)).firstOrNull;
    if(created!=null)app.go(Nav('playlist',created.id));
  }catch(_){if(app.mounted)app.message(tr('Nie udało się zaimportować playlisty M3U'));}
}

class _ImportPreview extends StatefulWidget{
  final String name;
  final M3uMatch match;
  const _ImportPreview({required this.name,required this.match});
  @override
  State<_ImportPreview> createState()=>_ImportPreviewState();
}
class _ImportPreviewState extends State<_ImportPreview>{
  late final _name=TextEditingController(text:widget.name.isEmpty?'Playlist':widget.name.length>100?widget.name.substring(0,100):widget.name);
  @override
  void dispose(){_name.dispose();super.dispose();}
  @override
  Widget build(BuildContext context){
    final m=widget.match;
    return AlertDialog(title:Text(tr('Import M3U / M3U8')),
      content:SingleChildScrollView(child:Column(mainAxisSize:MainAxisSize.min,crossAxisAlignment:CrossAxisAlignment.start,children:[
        TextField(controller:_name,maxLength:100,decoration:InputDecoration(labelText:tr('Nazwa playlisty')),onChanged:(_)=>setState((){})),
        Text(tr('Dopasowane: {0}',[m.ids.length])),
        Text(tr('Brak w bibliotece: {0}',[m.missing])),
        Text(tr('Niejednoznaczne: {0}',[m.ambiguous])),
        Text(tr('Duplikaty: {0}',[m.duplicates])),
        Text(tr('Pominięte wpisy: {0}',[m.skipped])),
        const SizedBox(height:12),
        Text(tr('Import obejmuje tylko utwory już w bibliotece. Nie pobiera ani nie kopiuje muzyki.')),
      ])),
      actions:[TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
        FilledButton(onPressed:m.ids.isEmpty||_name.text.trim().isEmpty?null:()=>Navigator.pop(context,_name.text.trim()),
          child:Text(tr('Importuj')))]);
  }
}

Future<void> exportM3u(LibraryScreenState app,BuildContext context,String name,List<Track> tracks) async{
  if(tracks.isEmpty)return;
  try{
    final index=await _busy(context,()=>_locations(app));
    if(index==null||!context.mounted||!app.mounted)return;
    final result=index.export(tracks);
    if(result.omitted==tracks.length){app.message(tr('Brak przenośnych ścieżek do utworów'));return;}
    final ext=await showDialog<String>(context:context,builder:(ctx)=>AlertDialog(
      title:Text(tr('Eksport playlisty')),
      content:Column(mainAxisSize:MainAxisSize.min,crossAxisAlignment:CrossAxisAlignment.start,children:[
        Text(tr('Zapisane utwory: {0}',[tracks.length-result.omitted])),
        if(result.omitted>0)Text(tr('Pominięte utwory bez przenośnej ścieżki: {0}',[result.omitted])),
        if(result.relative>0)Text(tr('Ścieżki względne: {0}. Zapisz playlistę w katalogu głównym źródła muzyki.',[result.relative])),
        Text(tr('Plik zawiera ścieżki do muzyki, nie pliki audio. Oba formaty używają UTF-8.')),
      ]),
      actions:[TextButton(onPressed:()=>Navigator.pop(ctx),child:Text(tr('Anuluj'))),
        TextButton(onPressed:()=>Navigator.pop(ctx,'m3u'),child:const Text('M3U')),
        FilledButton(onPressed:()=>Navigator.pop(ctx,'m3u8'),child:const Text('M3U8'))],
    ));
    if(ext==null||!app.mounted)return;
    if(await app.repository.saveM3u(name,ext,result.text)&&app.mounted)app.message(tr('Playlista zapisana'));
  }catch(_){if(app.mounted)app.message(tr('Nie udało się wyeksportować playlisty M3U'));}
}
