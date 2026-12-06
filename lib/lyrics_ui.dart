import 'dart:async';
import 'package:material_ui/material_ui.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'design.dart';
import 'l10n.dart';
import 'lyrics.dart';
import 'main.dart';
import 'model.dart';
import 'player_ui.dart';
import 'radio.dart';
import 'widgets.dart';

void openLyrics(LibraryScreenState app, BuildContext context) {
  unawaited(Navigator.of(context).push(MaterialPageRoute<void>(
    builder: (_) => Scaffold(
      backgroundColor: background,
      appBar: AppBar(title: Text(tr('Tekst utworu'))),
      body: SafeArea(child: Column(children: [
        Expanded(child: LyricsPanel(app: app, fullscreen: true)),
        Padding(padding: const EdgeInsets.all(Sp.l), child: PlayerListener(
          app: app, builder: (_, s) => Column(children: [
            trackSeek(app,s), TransportControls(app:app),
          ]),
        )),
      ])),
    ),
  )));
}

class LyricsPanel extends StatelessWidget {
  final LibraryScreenState app;
  final bool fullscreen;
  const LyricsPanel({super.key, required this.app, this.fullscreen=false});
  @override
  Widget build(BuildContext context) => PlayerListener(app: app,builder: (_,s) {
    final t=app.index.byId[s.currentId] ?? app.current;
    if(t==null || isRadio(t.id)) {
      return EmptyState(icon: Icons.music_note_rounded,text:tr('Tekst utworu niedostępny'));
    }
    return _TrackLyrics(key:ValueKey(t.id),app:app,track:t,fullscreen:fullscreen,
      position:s.currentId==t.id?s.position.inMilliseconds:-1);
  });
}

class _TrackLyrics extends StatefulWidget {
  final LibraryScreenState app;
  final Track track;
  final bool fullscreen;
  final int position;
  const _TrackLyrics({super.key,required this.app,required this.track,required this.fullscreen,required this.position});
  @override
  State<_TrackLyrics> createState()=>_TrackLyricsState();
}
class _TrackLyricsState extends State<_TrackLyrics> {
  String _raw='';
  String _source='';
  LyricsDocument? _doc;
  bool _loading=true, _follow=true, _saving=false;
  String? _error;
  int _last=-2;
  final _keys=<GlobalKey>[];
  final _scroll=ScrollController();
  String get _storageKey=>'mytify.lyrics.v1.'+widget.track.id;
  @override
  void initState(){super.initState();unawaited(_load());}
  Future<void> _load() async {
    try{
      final prefs=await SharedPreferences.getInstance();
      final saved=prefs.getString(_storageKey);
      final found=saved==null?await widget.app.repository.localLyrics(widget.track.id):null;
      final raw=saved ?? found?['text'] as String? ?? '';
      if(!mounted)return;
      _source=saved!=null?'manual':found?['source'] as String? ?? '';
      _replace(raw);
    }catch(_){
      if(mounted)setState((){_loading=false;_error=tr('Nie udało się odczytać tekstu');});
    }
  }
  void _replace(String raw){
    final doc=LyricsDocument.parse(raw);
    setState((){
      _raw=raw;_doc=doc;_loading=false;_error=null;_last=-2;
      _keys.clear();_keys.addAll(List.generate(doc.lines.length,(_)=>GlobalKey()));
    });
    _sync();
  }
  @override
  void didUpdateWidget(covariant _TrackLyrics oldWidget){super.didUpdateWidget(oldWidget);_sync();}
  void _sync(){
    final i=_doc?.activeIndex(widget.position) ?? -1;
    if(!_follow || i==_last)return;
    _last=i;
    if(i<0){
      WidgetsBinding.instance.addPostFrameCallback((_){
        if(mounted && _follow && _scroll.hasClients)_scroll.jumpTo(0);
      });
      return;
    }
    WidgetsBinding.instance.addPostFrameCallback((_){
      if(!mounted || !_follow || i!=_last || i>=_keys.length)return;
      final c=_keys[i].currentContext;
      if(c!=null)unawaited(Scrollable.ensureVisible(c,alignment:.35,duration:const Duration(milliseconds:280),curve:Curves.easeOut));
    });
  }
  Future<void> _edit() async {
    final raw=await showDialog<String>(context:context,builder:(_)=>_LyricsEditor(raw:_raw));
    if(raw==null || !mounted)return;
    try{
      LyricsDocument.parse(raw);
      setState(()=>_saving=true);
      final prefs=await SharedPreferences.getInstance();
      final ok=raw.trim().isEmpty?await prefs.remove(_storageKey):await prefs.setString(_storageKey,raw);
      if(!ok)throw StateError('Storage unavailable');
      if(mounted){
        if(raw.trim().isEmpty){await _load();}else{_source='manual';_replace(raw);}
      }
    }catch(_){
      if(mounted)setState(()=>_error=tr('Nie udało się zapisać tekstu'));
    }finally{
      if(mounted)setState(()=>_saving=false);
    }
  }
  @override
  void dispose(){_scroll.dispose();super.dispose();}
  @override
  Widget build(BuildContext context){
    final doc=_doc;
    final active=doc?.activeIndex(widget.position) ?? -1;
    final activeMs=active<0?null:doc!.lines[active].ms;
    final size=widget.fullscreen?30.0:19.0;
    return Column(crossAxisAlignment:CrossAxisAlignment.stretch,children:[
      Padding(padding:const EdgeInsets.symmetric(horizontal:Sp.l,vertical:Sp.s),
        child:Row(children:[
          Expanded(child:Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
            Text(widget.track.title,maxLines:1,overflow:TextOverflow.ellipsis,style:Txt.title),
            Text(widget.track.displayArtist,maxLines:1,overflow:TextOverflow.ellipsis,style:Txt.meta),
            if(_source.isNotEmpty)Text(switch(_source){'manual'=>tr('Zapisany tekst'),'embedded'=>tr('Tekst z metadanych'),_=>_source.toUpperCase()},style:Txt.meta),
          ])),
          if(doc?.synchronized==true)
            IconButton(tooltip:tr('Śledź tekst'),icon:Icon(Icons.my_location_rounded,color:_follow?accent:secondaryText),
              onPressed:(){setState((){_follow=true;_last=-2;});_sync();}),
          if(!widget.fullscreen)
            IconButton(tooltip:tr('Tekst na pełnym ekranie'),icon:const Icon(Icons.open_in_full_rounded),onPressed:()=>openLyrics(widget.app,context)),
          IconButton(tooltip:tr('Wklej tekst lub LRC'),icon:const Icon(Icons.edit_outlined),onPressed:_loading||_saving?null:()=>unawaited(_edit())),
        ])),
      if(_error!=null)Padding(padding:const EdgeInsets.all(Sp.s),child:Text(_error!,style:Txt.meta)),
      Expanded(child:_loading?const Center(child:CircularProgressIndicator()):
        doc==null||doc.lines.isEmpty?Center(child:TextButton.icon(
          onPressed:_saving?null:()=>unawaited(_edit()),icon:const Icon(Icons.add),label:Text(tr('Dodaj tekst utworu')))):
        NotificationListener<ScrollNotification>(
          onNotification:(n){
            if(n is ScrollStartNotification && n.dragDetails!=null && _follow)setState(()=>_follow=false);
            return false;
          },
          child:SingleChildScrollView(controller:_scroll,padding:const EdgeInsets.fromLTRB(Sp.l,Sp.xl,Sp.l,100),
            child:Column(crossAxisAlignment:CrossAxisAlignment.stretch,children:[
              for(var i=0;i<doc.lines.length;i++)
                _line(doc.lines[i],_keys[i],activeMs!=null && doc.lines[i].ms==activeMs,
                  doc.synchronized,size),
            ])),
        )),
    ]);
  }
  Widget _line(LyricLine line,GlobalKey key,bool active,bool synced,double size){
    final style=TextStyle(fontSize:size,height:1.35,fontWeight:active?FontWeight.w800:FontWeight.w600,
      color:!synced||active?primaryText:secondaryText);
    final text=line.words.isNotEmpty&&active?Text.rich(TextSpan(style:style,children:[
      for(final w in line.words)TextSpan(text:w.text,style:TextStyle(color:w.ms<=widget.position?accent:primaryText)),
    ])):Text(line.text.isEmpty?' ':line.text,style:style);
    return Padding(key:key,padding:const EdgeInsets.symmetric(vertical:Sp.s),child:InkWell(
      onTap:line.ms==null?null:(){
        if(widget.app.current?.id!=widget.track.id)return;
        final end=widget.app.player.state.duration.inMilliseconds;
        final ms=end>0?line.ms!.clamp(0,end).toInt():line.ms!;
        setState(()=>_follow=true);
        unawaited(widget.app.seek(Duration(milliseconds:ms)));
      },
      child:text,
    ));
  }
}
class _LyricsEditor extends StatefulWidget {
  final String raw;
  const _LyricsEditor({required this.raw});
  @override
  State<_LyricsEditor> createState()=>_LyricsEditorState();
}
class _LyricsEditorState extends State<_LyricsEditor> {
  late final _controller=TextEditingController(text:widget.raw);
  @override
  void dispose(){_controller.dispose();super.dispose();}
  @override
  Widget build(BuildContext context)=>AlertDialog(
    title:Text(tr('Wklej tekst lub LRC')),
    content:SizedBox(width:560,child:TextField(controller:_controller,autofocus:true,
      maxLength:LyricsDocument.maxLength,minLines:5,maxLines:12,
      decoration:InputDecoration(hintText:tr('Zwykły tekst lub znaczniki czasu [00:12.34]')))),
    actions:[
      TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
      FilledButton(onPressed:()=>Navigator.pop(context,_controller.text),child:Text(tr('Zapisz'))),
    ],
  );
}
