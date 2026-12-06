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
  int _last=-2, _offsetMs=0;
  int get _lyricPosition=>widget.position<0?-1:widget.position-_offsetMs;
  String get _cacheKey=>_storageKey+'.lrclib';
  String get _offsetKey=>_storageKey+'.offset';
  final _keys=<GlobalKey>[];
  final _scroll=ScrollController();
  String get _storageKey=>'mytify.lyrics.v1.'+widget.track.id;
  @override
  void initState(){super.initState();unawaited(_load());}
  Future<void> _load() async {
    try{
      final prefs=await SharedPreferences.getInstance();
      final saved=prefs.getString(_storageKey);
      Map<String,dynamic>? found;
      if(saved==null){
        try{found=await widget.app.repository.localLyrics(widget.track.id);}catch(_){/* local source unavailable; use cached copy */}
      }
      final cached=prefs.getString(_cacheKey);
      final raw=saved ?? (found?['text'] as String?) ?? cached ?? '';
      if(!mounted)return;
      _offsetMs=(prefs.getInt(_offsetKey)??0).clamp(-10000,10000).toInt();
      _source=saved!=null?'manual':(found?['source'] as String?) ?? (cached!=null?'lrclib':'');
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
    final i=_doc?.activeIndex(_lyricPosition) ?? -1;
    if(!_follow || i==_last)return;
    _last=i;
    if(i<0){
      WidgetsBinding.instance.addPostFrameCallback((_){
        if(mounted && _follow && _last==i && _scroll.hasClients)_scroll.jumpTo(0);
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
  Future<void> _lookup() async {
    if(_saving || _loading || (_source.isNotEmpty && _source!='lrclib'))return;
    final confirm=await showDialog<bool>(context:context,builder:(ctx)=>AlertDialog(
      title:Text(tr('Szukaj w LRCLIB')),
      content:Text(tr('Do LRCLIB zostanie wysłany tytuł, wykonawca, album i długość utworu. Plik audio pozostaje na urządzeniu.')),
      actions:[TextButton(onPressed:()=>Navigator.pop(ctx,false),child:Text(tr('Anuluj'))),
        FilledButton(onPressed:()=>Navigator.pop(ctx,true),child:Text(tr('Szukaj')))],
    ));
    if(confirm!=true || !mounted)return;
    setState((){_saving=true;_error=null;});
    try{
      final result=await widget.app.repository.findLyrics(widget.track);
      final raw=result?['text'] as String?;
      if(raw==null || LyricsDocument.parse(raw).lines.isEmpty){
        if(mounted)setState(()=>_error=tr('Nie znaleziono pasującego tekstu'));
        return;
      }
      final prefs=await SharedPreferences.getInstance();
      if(!await prefs.setString(_cacheKey,raw))throw StateError('Storage unavailable');
      if(mounted){_source='lrclib';_replace(raw);}
    }catch(_){
      if(mounted)setState(()=>_error=tr('Nie udało się pobrać tekstu'));
    }finally{
      if(mounted)setState(()=>_saving=false);
    }
  }
  Future<void> _adjust() async {
    var ms=_offsetMs;
    final value=await showDialog<int>(context:context,builder:(ctx)=>StatefulBuilder(
      builder:(_,setLocal)=>AlertDialog(
        title:Text(tr('Przesunięcie tekstu')),
        content:Column(mainAxisSize:MainAxisSize.min,children:[
          Text(tr('Dodatnia wartość opóźnia tekst.')),
          Text((ms/1000).toStringAsFixed(2)+' s',style:Txt.title),
          Slider(min:-10000,max:10000,divisions:400,value:ms.toDouble(),onChanged:(v)=>setLocal(()=>ms=v.round())),
          Row(mainAxisAlignment:MainAxisAlignment.center,children:[
            TextButton(onPressed:()=>setLocal(()=>ms=(ms-100).clamp(-10000,10000).toInt()),child:const Text('−100 ms')),
            TextButton(onPressed:()=>setLocal(()=>ms=0),child:const Text('0')),
            TextButton(onPressed:()=>setLocal(()=>ms=(ms+100).clamp(-10000,10000).toInt()),child:const Text('+100 ms')),
          ]),
        ]),
        actions:[TextButton(onPressed:()=>Navigator.pop(ctx),child:Text(tr('Anuluj'))),
          FilledButton(onPressed:()=>Navigator.pop(ctx,ms),child:Text(tr('Zapisz')))],
      ),
    ));
    if(value==null || !mounted)return;
    try{
      final prefs=await SharedPreferences.getInstance();
      if(!await prefs.setInt(_offsetKey,value))throw StateError('Storage unavailable');
      if(mounted){setState((){_offsetMs=value;_last=-2;});_sync();}
    }catch(_){if(mounted)setState(()=>_error=tr('Nie udało się zapisać tekstu'));}
  }
  @override
  void dispose(){_scroll.dispose();super.dispose();}
  @override
  Widget build(BuildContext context){
    final doc=_doc;
    final active=doc?.activeIndex(_lyricPosition) ?? -1;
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
          PopupMenuButton<String>(
            enabled:!_loading&&!_saving,
            onSelected:(action){
              if(action=='edit'){unawaited(_edit());}
              if(action=='lookup'){unawaited(_lookup());}
              if(action=='offset'){unawaited(_adjust());}
            },
            itemBuilder:(_)=>[
              PopupMenuItem(value:'edit',child:Text(tr('Wklej tekst, LRC lub TTML'))),
              if(_source.isEmpty || _source=='lrclib')PopupMenuItem(value:'lookup',child:Text(tr('Szukaj w LRCLIB'))),
              if(doc?.synchronized==true)PopupMenuItem(value:'offset',child:Text(tr('Przesunięcie tekstu'))),
            ],
          ),
        ])),
      if(_error!=null)Padding(padding:const EdgeInsets.all(Sp.s),child:Text(_error!,style:Txt.meta)),
      Expanded(child:_loading?const Center(child:CircularProgressIndicator()):
        doc==null||doc.lines.isEmpty?Center(child:Column(mainAxisSize:MainAxisSize.min,children:[
          TextButton.icon(onPressed:_saving?null:()=>unawaited(_edit()),icon:const Icon(Icons.add),label:Text(tr('Dodaj tekst utworu'))),
          TextButton(onPressed:_saving?null:()=>unawaited(_lookup()),child:Text(tr('Szukaj w LRCLIB'))),
          if(_saving)const LinearProgressIndicator(),
        ])):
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
      for(final w in line.words)TextSpan(text:w.text,style:TextStyle(color:w.ms<=_lyricPosition?accent:primaryText)),
    ])):Text(line.text.isEmpty?' ':line.text,style:style);
    return Padding(key:key,padding:const EdgeInsets.symmetric(vertical:Sp.s),child:InkWell(
      onTap:line.ms==null?null:(){
        if(widget.app.current?.id!=widget.track.id)return;
        final end=widget.app.player.state.duration.inMilliseconds;
        final adjusted=line.ms!+_offsetMs;
        final ms=adjusted.clamp(0,end>0?end:86400000).toInt();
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
    title:Text(tr('Wklej tekst, LRC lub TTML')),
    content:SizedBox(width:560,child:TextField(controller:_controller,autofocus:true,
      maxLength:LyricsDocument.maxLength,minLines:5,maxLines:12,
      decoration:InputDecoration(hintText:tr('Zwykły tekst lub znaczniki czasu [00:12.34]')))),
    actions:[
      TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
      FilledButton(onPressed:()=>Navigator.pop(context,_controller.text),child:Text(tr('Zapisz'))),
    ],
  );
}
