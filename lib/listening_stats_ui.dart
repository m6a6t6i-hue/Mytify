
import 'dart:async';
import 'package:material_ui/material_ui.dart';
import 'design.dart';
import 'l10n.dart';
import 'listening_stats.dart';
import 'main.dart';
import 'widgets.dart';
import 'views.dart';

String listeningDuration(int ms){
  final minutes=ms~/60000;
  if(minutes==0&&ms>0)return tr('Mniej niż minuta');
  return minutes>=60?tr('{0} godz. {1} min',[minutes~/60,minutes%60]):tr('{0} min',[minutes]);
}
class ListeningStatsPage extends StatefulWidget {
  final LibraryScreenState app;
  const ListeningStatsPage({super.key,required this.app});
  @override
  State<ListeningStatsPage> createState()=>_ListeningStatsPageState();
}
class _ListeningStatsPageState extends State<ListeningStatsPage>{
  int _period=30;
  late final Timer _refresh;
  Object? _key;
  ListeningReport? _cached;
  LibraryScreenState get app=>widget.app;
  @override
  void initState(){
    super.initState();
    _refresh=Timer.periodic(const Duration(seconds:5),(_){if(mounted)setState((){});});
  }
  @override
  void dispose(){_refresh.cancel();super.dispose();}
  ListeningReport _report(){
    final now=DateTime.now();
    final s=app.prefs.stats;
    final key=(s,s.revision,app.index,_period,statsDay(now));
    if(_key==key&&_cached!=null)return _cached!;
    _key=key;
    return _cached=s.report(app.index,_period,now);
  }
  @override
  Widget build(BuildContext context){
    app.visibleList=[];app.visiblePlaylist=null;
    final r=_report();
    return ListView(padding:pagePadding(app).copyWith(bottom:Sp.xxl),children:[
      Text(tr('Statystyki słuchania'),style:Txt.display),
      const SizedBox(height:Sp.m),
      Wrap(spacing:Sp.s,runSpacing:Sp.s,children:[
        for(final n in [7,30,365])ChoiceChip(label:Text(tr('{0} dni',[n])),selected:_period==n,
          onSelected:(_)=>setState(()=>_period=n)),
      ]),
      const SizedBox(height:Sp.l),
      Text(listeningDuration(r.ms),style:Txt.display.copyWith(fontSize:36,color:accent)),
      Text(tr('Zarejestrowany czas słuchania'),style:Txt.meta),
      const SizedBox(height:Sp.m),
      Wrap(spacing:Sp.xl,runSpacing:Sp.m,children:[
        _metric(r.plays,tr('Odtworzenia')),
        _metric(r.tracks,tr('Utwory')),
        _metric(r.artists,tr('Artyści')),
        _metric(r.albums,tr('Albumy')),
      ]),
      const SizedBox(height:Sp.xl),
      Text(tr('Aktywność'),style:Txt.title),
      const SizedBox(height:Sp.m),
      _ActivityBars(report:r),
      const SizedBox(height:Sp.xl),
      if(r.ms==0)Text(tr('Statystyki pojawią się po rozpoczęciu słuchania muzyki.'),style:Txt.sub),
      _ranking(tr('Najczęściej słuchani artyści'),r.topArtists,(v)=>app.go(Nav('artist',v.key)),circle:true),
      _ranking(tr('Najczęściej słuchane albumy'),r.topAlbums,(v)=>app.go(Nav('album',v.key))),
      _ranking(tr('Najczęściej słuchane utwory'),r.topTracks,(v){
        final tracks=r.topTracks.take(10).map((x)=>app.index.byId[x.key]).nonNulls.toList();
        final t=app.index.byId[v.key];
        if(t!=null)unawaited(app.playTracks(tracks,start:t));
      }),
      if(r.unknownMs>0)Text(tr('Czas usuniętych utworów: {0}',[listeningDuration(r.unknownMs)]),style:Txt.meta),
      const SizedBox(height:Sp.m),
      Text(tr('Dane tylko na tym urządzeniu, z ostatnich 365 dni. Czas jest mierzony od tej wersji, gdy aplikacja odbiera postęp odtwarzania. Starsza historia i odsłuch bez aktywnego interfejsu mogą nie być uwzględnione.'),style:Txt.meta),
    ]);
  }
  Widget _metric(int value,String label)=>Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
    Text(value.toString(),style:Txt.title.copyWith(fontSize:23)),Text(label,style:Txt.meta),
  ]);
  Widget _ranking(String title,List<ListeningRank> ranks,void Function(ListeningRank) open,{bool circle=false}){
    if(ranks.isEmpty)return const SizedBox.shrink();
    final max=ranks.first.ms;
    return Padding(padding:const EdgeInsets.only(bottom:Sp.xl),child:Column(crossAxisAlignment:CrossAxisAlignment.start,children:[
      Text(title,style:Txt.title),
      for(final (i,v) in ranks.take(10).indexed)ListTile(
        contentPadding:EdgeInsets.zero,
        leading:Artwork(v.cover,size:44,circle:circle),
        title:Text((i+1).toString()+'. '+v.title,maxLines:1,overflow:TextOverflow.ellipsis),
        subtitle:Padding(padding:const EdgeInsets.only(top:4),child:LinearProgressIndicator(
          value:max>0?v.ms/max:0,color:accent,backgroundColor:softBorder,minHeight:3)),
        trailing:Text(listeningDuration(v.ms),style:Txt.meta),onTap:()=>open(v)),
    ]));
  }
}
class _ActivityBars extends StatelessWidget{
  final ListeningReport report;
  const _ActivityBars({required this.report});
  @override
  Widget build(BuildContext context){
    final days=report.daily;
    // At year scale use seven-day groups, not hundreds of tiny controls.
    final step=days.length>60?7:1;
    final values=<({String day,int ms})>[];
    for(var i=0;i<days.length;i+=step){
      final slice=days.skip(i).take(step);
      values.add((day:days[i].day,ms:slice.fold<int>(0,(a,b)=>a+b.ms)));
    }
    final max=values.fold<int>(1,(a,b)=>a>b.ms?a:b.ms);
    return Column(children:[
      SizedBox(height:100,child:Row(crossAxisAlignment:CrossAxisAlignment.end,children:[
        for(final v in values)Expanded(child:Tooltip(
          message:v.day+' · '+listeningDuration(v.ms),
          child:Padding(padding:const EdgeInsets.symmetric(horizontal:1),child:Container(
            height:v.ms==0?2:2+98*v.ms/max,color:v.ms==0?softBorder:accent)),
        )),
      ])),
      const SizedBox(height:Sp.s),
      Row(mainAxisAlignment:MainAxisAlignment.spaceBetween,children:[
        Text(days.first.day,style:Txt.meta),Text(days.last.day,style:Txt.meta),
      ]),
    ]);
  }
}
