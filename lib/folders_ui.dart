import 'dart:async';
import 'package:material_ui/material_ui.dart';
import 'design.dart';
import 'folder_index.dart';
import 'l10n.dart';
import 'main.dart';
import 'model.dart';
import 'views.dart';
import 'widgets.dart';

class FolderBrowser extends StatefulWidget {
  final LibraryScreenState app;
  final String query;
  const FolderBrowser({super.key,required this.app,this.query=''});
  @override
  State<FolderBrowser> createState()=>_FolderBrowserState();
}
class _FolderBrowserState extends State<FolderBrowser>{
  String? _source;
  FolderNode? _root;
  final _path=<String>[];
  bool _loading=false;
  String? _error;
  int _request=0;
  Object? _index;
  LibraryScreenState get app=>widget.app;
  Future<void> _open(String id,{bool keepPath=false}) async{
    final serial=++_request;
    setState((){
      _source=id;_loading=true;_error=null;
      if(!keepPath){_path.clear();_root=null;}
    });
    try{
      final rows=await app.repository.folderLocations(id);
      final tree=FolderNode.build(rows.map(FolderLocation.fromJson));
      if(!mounted || serial!=_request)return;
      setState((){
        _root=tree;_loading=false;_index=app.index;
        while(tree.at(_path)==null && _path.isNotEmpty){_path.removeLast();}
      });
    }catch(_){
      if(mounted && serial==_request)setState((){_loading=false;_error=tr('Nie udało się odczytać folderów');});
    }
  }
  void _back(){
    setState((){
      if(_path.isNotEmpty){_path.removeLast();}
      else{_request++;_source=null;_root=null;_error=null;_loading=false;}
    });
  }
  bool _match(String s)=>widget.query.trim().isEmpty || searchKey(s).contains(searchKey(widget.query.trim()));
  List<Track> _queue(Iterable<FolderLocation> rows){
    final ids=<String>{};
    final list=<Track>[];
    for(final row in rows){
      final t=app.index.byId[row.id];
      if(t!=null && ids.add(row.id))list.add(t);
    }
    return list;
  }
  @override
  Widget build(BuildContext context){
    final source=app.librarySources.where((s)=>s.id==_source).firstOrNull;
    if(source==null){
      return ListView.builder(
        padding:pagePadding(app),
        itemCount:app.librarySources.length,
        itemBuilder:(_,i){
          final s=app.librarySources[i];
          if(!_match(s.name))return const SizedBox.shrink();
          return ListTile(leading:const Icon(Icons.folder_outlined),title:Text(s.name),
            subtitle:Text(s.address.isEmpty?s.kind:s.address,maxLines:1,overflow:TextOverflow.ellipsis),
            trailing:const Icon(Icons.chevron_right_rounded),onTap:()=>unawaited(_open(s.id)));
        },
      );
    }
    final node=_root?.at(_path);
    final children=node?.orderedChildren().where((n)=>_match(n.name)).toList()??[];
    final rows=node?.orderedFiles().where((r)=>_match(r.name)).toList()??[];
    final tracks=_queue(rows);
    final all=node==null?<Track>[]:_queue(node.recursiveFiles());
    // Folder play uses real catalog order; availability is checked by playback.
    app.visibleList=tracks;app.visiblePlaylist=null;
    return Column(children:[
      Padding(padding:pagePadding(app),child:Row(children:[
        IconButton(onPressed:_back,icon:const Icon(Icons.arrow_back_rounded)),
        Expanded(child:Text([source.name,..._path].join(' / '),maxLines:2,overflow:TextOverflow.ellipsis,style:Txt.title)),
        IconButton(tooltip:tr('Odśwież'),onPressed:_loading?null:()=>unawaited(_open(source.id,keepPath:true)),icon:const Icon(Icons.refresh_rounded)),
        IconButton(tooltip:tr('Odtwórz folder z podfolderami'),onPressed:all.isEmpty||_loading?null:()=>unawaited(app.playTracks(all)),icon:const Icon(Icons.play_arrow_rounded)),
      ])),
      if(_index!=null && !identical(_index,app.index) && !_loading)
        Padding(padding:pagePadding(app),child:TextButton(onPressed:()=>unawaited(_open(source.id,keepPath:true)),child:Text(tr('Biblioteka się zmieniła – odśwież folder')))),
      if(_loading)const LinearProgressIndicator(),
      if(_error!=null)Padding(padding:pagePadding(app),child:Text(_error!,style:Txt.sub)),
      Expanded(child:ListView.builder(
        key:ValueKey([source.id,..._path].join('\u0000')),
        padding:pagePadding(app),
        itemCount:children.length+rows.length,
        itemBuilder:(_,i){
          if(i<children.length){
            final n=children[i];
            return ListTile(leading:const Icon(Icons.folder_rounded),title:Text(n.name),
              trailing:const Icon(Icons.chevron_right_rounded),onTap:()=>setState(()=>_path.add(n.name)));
          }
          final row=rows[i-children.length];
          final t=app.index.byId[row.id];
          if(t==null)return const SizedBox.shrink();
          return ListTile(leading:Icon(Icons.audio_file_outlined,color:row.available?primaryText:secondaryText),
            title:Text(row.name,maxLines:2,overflow:TextOverflow.ellipsis),
            subtitle:Text(t.displayArtist,maxLines:1,overflow:TextOverflow.ellipsis),
            trailing:Text(t.format.toUpperCase(),style:Txt.meta),
            onTap:()=>unawaited(app.playTracks(tracks,start:t)));
        },
      )),
    ]);
  }
}
