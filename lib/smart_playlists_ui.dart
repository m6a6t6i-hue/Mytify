
import 'dart:async';
import 'package:material_ui/material_ui.dart';
import 'design.dart';
import 'l10n.dart';
import 'library_rules.dart';
import 'library_rules_ui.dart';
import 'main.dart';
import 'smart_playlists.dart';
import 'm3u_ui.dart';
import 'views.dart';
import 'widgets.dart';

Future<void> editSmartPlaylist(LibraryScreenState app,BuildContext context,[SmartPlaylist? existing]) async{
  final result=await showDialog<SmartPlaylist>(context:context,builder:(_)=>_SmartEditor(app:app,existing:existing));
  if(result==null||!context.mounted||!app.mounted)return;
  try{
    app.refresh(()=>app.smartPlaylists.save(result));
    if(existing==null)app.go(Nav('smart-playlist',result.id));
  }catch(_){app.message(tr('Nie udało się zapisać playlisty'));}
}
Future<void> deleteSmartPlaylist(LibraryScreenState app,BuildContext context,SmartPlaylist p) async{
  final confirm=await showDialog<bool>(context:context,builder:(ctx)=>AlertDialog(
    title:Text(tr('Usunąć playlistę?')),content:Text(p.name),
    actions:[TextButton(onPressed:()=>Navigator.pop(ctx,false),child:Text(tr('Anuluj'))),
      FilledButton(onPressed:()=>Navigator.pop(ctx,true),child:Text(tr('Usuń')))],
  ));
  if(confirm!=true||!context.mounted||!app.mounted)return;
  app.refresh(()=>app.smartPlaylists.remove(p.id));
  if(app.route==Nav('smart-playlist',p.id))app.back();
}
class SmartPlaylistList extends StatelessWidget{
  final LibraryScreenState app;
  final String query;
  const SmartPlaylistList({super.key,required this.app,this.query=''});
  @override
  Widget build(BuildContext context){
    final list=app.smartPlaylists.items.where((p)=>p.name.toLowerCase().contains(query.toLowerCase())).toList();
    app.visibleList=[];app.visiblePlaylist=null;
    return ListView.builder(padding:pagePadding(app),itemCount:list.length+1,itemBuilder:(_,i){
      if(i==0) {
        return Align(alignment:Alignment.centerLeft,child:TextButton.icon(
        onPressed:()=>unawaited(editSmartPlaylist(app,context)),
        icon:const Icon(Icons.add),label:Text(tr('Nowa inteligentna playlista'))));
      }
      final p=list[i-1];
      final tracks=app.smartPlaylists.tracks(p,app.index,app.prefs.history);
      return ListTile(leading:PlaylistArt(tracks:tracks,size:48),
        title:Text(p.name,maxLines:1,overflow:TextOverflow.ellipsis),
        subtitle:Text(trackCount(tracks.length)),
        trailing:IconButton(tooltip:tr('Odtwórz'),icon:const Icon(Icons.play_arrow_rounded),
          onPressed:tracks.isEmpty?null:()=>unawaited(app.playTracks(tracks))),
        onTap:()=>app.go(Nav('smart-playlist',p.id)));
    });
  }
}
class SmartPlaylistPage extends StatelessWidget{
  final LibraryScreenState app;
  final String id;
  const SmartPlaylistPage({super.key,required this.app,required this.id});
  @override
  Widget build(BuildContext context){
    final p=app.smartPlaylists.byId(id);
    if(p==null)return EmptyState(icon:Icons.queue_music_rounded,text:tr('Tej playlisty już nie ma'));
    final list=app.smartPlaylists.tracks(p,app.index,app.prefs.history);
    app.visibleList=list;app.visiblePlaylist=null;
    return CustomScrollView(key:PageStorageKey('smart:$id'),slivers:[
      SliverToBoxAdapter(child:Padding(padding:pagePadding(app).copyWith(top:Sp.l,bottom:Sp.l),
        child:Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
          Row(children:[
            PlaylistArt(tracks:list,size:104),
            const SizedBox(width:Sp.m),
            Expanded(child:Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
              Text(tr('Inteligentna playlista'),style:Txt.meta),
              Text(p.name,style:Txt.display,maxLines:2,overflow:TextOverflow.ellipsis),
              Text(trackCount(list.length),style:Txt.meta),
            ])),
          ]),
          const SizedBox(height:Sp.m),
          Row(children:[
            PlayButton(playing:false,size:48,onPressed:list.isEmpty?null:()=>unawaited(app.playTracks(list))),
            IconAction(Icons.shuffle_rounded,tr('Odtwórz losowo'),list.isEmpty?null:()=>unawaited(app.playTracks(list,shuffle:true))),
            IconAction(Icons.tune_rounded,tr('Edytuj reguły'),()=>unawaited(editSmartPlaylist(app,context,p))),
            IconAction(Icons.file_download_outlined,tr('Eksport M3U / M3U8'),list.isEmpty?null:()=>unawaited(exportM3u(app,context,p.name,list))),
            const Spacer(),
            IconAction(Icons.delete_outline,tr('Usuń playlistę'),()=>unawaited(deleteSmartPlaylist(app,context,p))),
          ]),
        ]))),
      if(list.isEmpty)SliverToBoxAdapter(child:Padding(padding:const EdgeInsets.all(Sp.xl),
        child:Text(tr('Żaden utwór nie spełnia reguł. Lista zaktualizuje się automatycznie.'),style:Txt.sub))),
      SliverList.builder(itemCount:list.length,itemBuilder:(_,i)=>TrackRow(
        app:app,track:list[i],list:list,showCover:true,showAlbum:app.desktopMode)),
      const SliverToBoxAdapter(child:SizedBox(height:Sp.xxl)),
    ]);
  }
}
class _SmartEditor extends StatefulWidget{
  final LibraryScreenState app;
  final SmartPlaylist? existing;
  const _SmartEditor({required this.app,this.existing});
  @override
  State<_SmartEditor> createState()=>_SmartEditorState();
}
class _SmartEditorState extends State<_SmartEditor>{
  late final _name=TextEditingController(text:widget.existing?.name??'');
  late final _query=TextEditingController(text:widget.existing?.query??'');
  late final _from=TextEditingController(text:(widget.existing?.fromYear??0)>0?widget.existing!.fromYear.toString():'');
  late final _to=TextEditingController(text:(widget.existing?.toYear??0)>0?widget.existing!.toYear.toString():'');
  late final _days=TextEditingController(text:(widget.existing?.days??30).toString());
  late final _limit=TextEditingController(text:(widget.existing?.limit??0)>0?widget.existing!.limit.toString():'');
  late final String _id=widget.existing?.id??SmartPlaylist.newId();
  late String _mode=widget.existing?.historyMode??'';
  late LibraryRules _filters=widget.existing?.filters??const LibraryRules();
  late List<SortRule> _sorts=widget.existing?.sorts??const [];
  String? _error;
  int? _num(TextEditingController c,int min,int max,{int empty=0}){
    if(c.text.trim().isEmpty)return empty;
    final n=int.tryParse(c.text.trim());
    return n!=null&&n>=min&&n<=max?n:null;
  }
  SmartPlaylist? _draft(){
    final from=_num(_from,1000,9999),to=_num(_to,1000,9999),days=_num(_days,1,3650,empty:30),limit=_num(_limit,1,100000);
    if(from==null||to==null||days==null||limit==null||(from>0&&to>0&&from>to))return null;
    return SmartPlaylist(id:_id,name:_name.text.trim(),query:_query.text.trim(),historyMode:_mode,
      fromYear:from,toYear:to,days:days,limit:limit,filters:_filters,sorts:_sorts);
  }
  Widget number(TextEditingController c,String label)=>TextField(controller:c,keyboardType:TextInputType.number,
    decoration:InputDecoration(labelText:label),onChanged:(_)=>setState(()=>_error=null));
  @override
  void dispose(){
    for(final c in [_name,_query,_from,_to,_days,_limit]){c.dispose();}
    super.dispose();
  }
  @override
  Widget build(BuildContext context){
    final modes=[('',tr('Wszystkie')),('never',tr('Nigdy niesłuchane')),('recent',tr('Ostatnio słuchane')),
      ('notRecent',tr('Dawno niesłuchane')),('frequent',tr('Co najmniej 5 odtworzeń'))];
    return AlertDialog(title:Text(tr('Inteligentna playlista')),
      content:SizedBox(width:460,child:SingleChildScrollView(child:Column(
        crossAxisAlignment:CrossAxisAlignment.stretch,mainAxisSize:MainAxisSize.min,children:[
          TextField(controller:_name,maxLength:100,decoration:InputDecoration(labelText:tr('Nazwa playlisty'))),
          TextField(controller:_query,maxLength:200,decoration:InputDecoration(labelText:tr('Tytuł, artysta lub album'))),
          Row(children:[Expanded(child:number(_from,tr('Rok od'))),const SizedBox(width:Sp.s),Expanded(child:number(_to,tr('Rok do')))]),
          const SizedBox(height:Sp.s),
          DropdownButtonFormField<String>(initialValue:modes.any((m)=>m.$1==_mode)?_mode:'',
            decoration:InputDecoration(labelText:tr('Historia słuchania')),isExpanded:true,
            items:[for(final (v,l) in modes)DropdownMenuItem(value:v,child:Text(l))],
            onChanged:(v)=>setState(()=>_mode=v??'')),
          if(_mode=='recent'||_mode=='notRecent')number(_days,tr('Liczba dni')),
          number(_limit,tr('Limit utworów (opcjonalnie)')),
          TextButton.icon(icon:const Icon(Icons.tune_rounded),label:Text(tr('Filtry i sortowanie')),
            onPressed:()async{
              final result=await editLibraryRules(context,widget.app.tracks,_filters,_sorts);
              if(mounted&&result!=null)setState((){_filters=result.filters;_sorts=result.sorts;});
            }),
          if(_filters.active||_sorts.isNotEmpty)Text(tr('Dodatkowe reguły aktywne'),style:Txt.meta),
          if(_error!=null)Text(_error!,style:Txt.sub),
        ]))),
      actions:[
        TextButton(onPressed:(){
          final draft=_draft();
          if(draft==null){setState(()=>_error=tr('Sprawdź zakresy liczb'));return;}
          final count=draft.evaluate(widget.app.index,widget.app.prefs.history,DateTime.now()).length;
          setState(()=>_error=trackCount(count));
        },child:Text(tr('Podgląd'))),
        TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
        FilledButton(onPressed:(){
          final draft=_draft();
          if(draft==null||draft.name.isEmpty){setState(()=>_error=tr('Podaj nazwę i poprawne reguły'));return;}
          Navigator.pop(context,draft);
        },child:Text(tr('Zapisz'))),
      ]);
  }
}
