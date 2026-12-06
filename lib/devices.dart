import 'dart:async';

import 'package:material_ui/material_ui.dart';

import 'design.dart';
import 'eq_profiles.dart';
import 'main.dart';
import 'model.dart';
import 'player_ui.dart';
import 'widgets.dart';
import 'l10n.dart';
import 'signal_path.dart';

/// Kind of output, derived from the id the engine gives it.
enum DeviceKind { local, airplay, dlna, cast, test }

DeviceKind kindOf(String id) => id.startsWith('airplay:')
    ? DeviceKind.airplay
    : id.startsWith('dlna:')
    ? DeviceKind.dlna
    : id.startsWith('cast:')
    ? DeviceKind.cast
    : id.startsWith('test-')
    ? DeviceKind.test
    : DeviceKind.local;

IconData deviceIcon(String id, String name) {
  final n = name.toLowerCase();
  return switch (kindOf(id)) {
    DeviceKind.airplay => Icons.airplay_rounded,
    DeviceKind.cast => Icons.cast_rounded,
    DeviceKind.dlna => n.contains('yamaha') ? Icons.speaker_rounded : Icons.speaker_group_rounded,
    DeviceKind.test => Icons.science_outlined,
    DeviceKind.local when id.startsWith('android-usb:') => Icons.usb_rounded,
    DeviceKind.local when id == 'auto' => isPhoneOutput ? Icons.smartphone_rounded : Icons.computer_rounded,
    _ => n.contains('słuchaw') || n.contains('headphone') || n.contains('headset')
        ? Icons.headphones_rounded
        : Icons.speaker_outlined,
  };
}

bool isPhoneOutput = false;

/// Splits "Salon · Yamaha / MusicCast (DLNA)" into a name and a short description.
(String, String?) deviceLabel(AudioDevice d) {
  if (d.id == 'auto') {
    return (isPhoneOutput ? tr('Ten telefon') : tr('Ten komputer'), isPhoneOutput ? null : tr('Domyślne wyjście systemu'));
  }
  final parts = d.name.split(' · ');
  final kind = switch (kindOf(d.id)) {
    DeviceKind.airplay => 'AirPlay',
    DeviceKind.cast => 'Google Cast',
    DeviceKind.dlna => d.name.toLowerCase().contains('yamaha') ? tr('MusicCast') : 'DLNA',
    DeviceKind.test => tr('Bez dźwięku'),
    DeviceKind.local => d.id.startsWith('exclusive:') ? 'WASAPI Exclusive' : d.id.startsWith('android-usb:') ? 'USB DAC' : null,
  };
  return (parts.first.trim(), kind);
}

/// Output devices as the app sees them. One state for the player popover and
/// Settings → Audio, so both always show the same device, volume and mute.
class OutputDevices extends ChangeNotifier {
  final LibraryScreenState app;
  OutputDevices(this.app);
  List<AudioDevice> devices = [];
  bool searching = false, searched = false;
  String? connecting, error;
  bool _prefsReady=false, _snapshotReady=false, _startupSynced=false;
  String? _observedDevice;
  static const _bindingKey='audio.lastBoundEqDevice';

  String profileDevice(AudioSnapshot s)=>EqDeviceProfiles.routeKey(s.selectedDevice,s.output);
  void markEqBinding(String id) => app.prefs.set(_bindingKey,eqProfiles.profile(id)!=null?id:'');
  void prefsReady(){_prefsReady=true;_syncProfile();}
  void observeSnapshot(){_snapshotReady=true;_syncProfile();}

  void _syncProfile(){
    if(!_prefsReady || !_snapshotReady || connecting!=null || !app.mounted)return;
    final s=app.player.state;
    if(!s.available || s.equalizer==null || SignalPath.receiver(s.selectedDevice) || EqDeviceProfiles.directLocked(s.output))return;
    final selected=profileDevice(s);
    if(_startupSynced && _observedDevice==selected)return;
    _startupSynced=true;
    _observedDevice=selected;
    final last=app.prefs.get<String>(_bindingKey,'');
    final action=eqProfiles.restore(selected,last,s.equalizer);
    if(action==null){markEqBinding(selected);return;}
    unawaited(_restoreProfile(selected,action));
  }

  Future<void> _restoreProfile(String id,Map<String,dynamic> action) async {
    connecting=id;
    notifyListeners();
    try{
      // A passive hardware route change must not issue its own play/pause commands.
      // Native EQ transitions already crossfade; recheck the route before applying.
      if(profileDevice(app.player.state)!=id || EqDeviceProfiles.directLocked(app.player.state.output))return;
      await app.player.command(action);
      if(profileDevice(app.player.state)!=id)return;
      markEqBinding(id);
    }catch(e){error='$e';}
    finally{connecting=null;notifyListeners();_syncProfile();}
  }

  EqDeviceProfiles get eqProfiles => EqDeviceProfiles(app.prefs.get<Map>('audio.eqDeviceProfiles', const {}));
  void saveEqProfiles(EqDeviceProfiles profiles) {
    app.prefs.set('audio.eqDeviceProfiles', profiles.toJson());
    notifyListeners();
  }

  /// Discovery only lists devices; it never switches the output.
  Future<void> refresh() async {
    if (searching) return;
    searching = true;
    error = null;
    notifyListeners();
    try {
      devices = await app.player.devices();
      searched = true;
    } catch (_) {
      error = tr('Nie udało się wyszukać urządzeń');
    } finally {
      searching = false;
      notifyListeners();
    }
  }

  /// First visit of a view that lists devices.
  void ensure() {
    if (!searched && !searching) unawaited(refresh());
  }

  Future<void> choose(String id) async {
    if (id == app.player.state.selectedDevice || connecting != null) return;
    connecting = id;
    error = null;
    notifyListeners();
    try {
      final before = app.player.state;
      final remoteSwitch=SignalPath.receiver(id)||SignalPath.receiver(before.selectedDevice);
      final eq = remoteSwitch||EqDeviceProfiles.directLocked(before.output)?null:eqProfiles.transition(profileDevice(before), id);
      // A profile transition is explicit. Pause before switching, so no old
      // headphone correction is played through the newly selected device.
      if (eq != null && before.playing) await app.player.command({'action':'pause'});
      try {
        await app.player.selectDevice(id);
      } catch(e) {
        if(isPhoneOutput||kindOf(id)!=DeviceKind.cast||!e.toString().contains('CAST_CERT_REQUIRED')) rethrow;
        if(!app.mounted)return;
        final fingerprint=await showDialog<String>(context:app.context,builder:(_)=>const _CastTrustDialog());
        if(fingerprint==null)return;
        await app.player.command({'action':'castTrust','id':id,'fingerprint':fingerprint});
        await app.player.selectDevice(id);
      }
      if(SignalPath.receiver(id)){
        for(var i=0;i<100 && app.player.state.selectedDevice!=id;i++){
          if(app.player.state.errorSerial!=before.errorSerial && app.player.state.error!=null)throw StateError(app.player.state.error!);
          await Future<void>.delayed(const Duration(milliseconds:250));
        }
        if(app.player.state.selectedDevice!=id)throw StateError(tr('Nie udało się zmienić urządzenia'));
      }
      if (eq != null) {
        if (app.player.state.selectedDevice != id) throw StateError(tr('Nie udało się zmienić urządzenia'));
        await app.player.command(eq);
        if (before.playing) await app.player.command({'action':'play'});
      }
      if(app.player.state.selectedDevice==id){
        if(eq!=null)markEqBinding(id);
        _observedDevice=null; // reconcile the real route after selection
      }
    } catch (e) {
      error = '$e'.replaceFirst('Bad state: ', '');
    } finally {
      connecting = null;
      notifyListeners();
      _syncProfile();
    }
  }

  Future<void> command(Map<String, dynamic> action) async {
    try {
      await app.player.command(action);
    } catch (e) {
      error = '$e'.replaceFirst('Bad state: ', '');
      notifyListeners();
    }
  }
}

/// Desktop: popover above the player bar. Mobile: bottom sheet.
Future<void> showDevicePicker(LibraryScreenState app, {Offset? at}) {
  isPhoneOutput = app.isPhone;
  final context = app.context;
  if (!app.desktopMode) {
    return showModalBottomSheet<void>(
      context: context,
      showDragHandle: true,
      useSafeArea: true,
      isScrollControlled: true,
      builder: (sheet) => ConstrainedBox(
        constraints: BoxConstraints(maxHeight: MediaQuery.sizeOf(context).height * .8),
        child: Padding(
          padding: EdgeInsets.only(bottom: MediaQuery.viewPaddingOf(sheet).bottom),
          child: DevicePanel(app: app),
        ),
      ),
    );
  }
  final size = MediaQuery.sizeOf(context);
  final right = at == null ? Sp.l : (size.width - at.dx - 40).clamp(Sp.l, size.width - 360);
  return showGeneralDialog<void>(
    context: context,
    barrierDismissible: true,
    barrierLabel: tr('Zamknij'),
    barrierColor: Colors.transparent,
    transitionDuration: motion(context, Dur.standard),
    pageBuilder: (context, _, _) => Stack(
      children: [
        Positioned(
          right: right.toDouble(),
          bottom: 96,
          width: 360,
          child: Material(
            color: elevated,
            elevation: 6,
            shadowColor: Colors.black54,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(Rad.panel),
              side: BorderSide(color: softBorder),
            ),
            clipBehavior: Clip.antiAlias,
            child: ConstrainedBox(
              constraints: BoxConstraints(maxHeight: size.height - 140),
              child: DevicePanel(app: app),
            ),
          ),
        ),
      ],
    ),
    transitionBuilder: (context, a, _, child) => FadeTransition(
      opacity: a,
      child: SlideTransition(
        position: Tween(begin: const Offset(0, .03), end: Offset.zero).animate(CurvedAnimation(parent: a, curve: Curves.easeOutCubic)),
        child: child,
      ),
    ),
  );
}

class DevicePanel extends StatefulWidget {
  final LibraryScreenState app;
  const DevicePanel({super.key, required this.app});
  @override
  State<DevicePanel> createState() => _DevicePanelState();
}

class _DevicePanelState extends State<DevicePanel> {
  final pin = TextEditingController();
  int _errorSerial = 0;

  /// Phone: where Android plays media right now (speaker, headphones, Bluetooth).
  Map<String, dynamic>? system;
  Timer? _systemPoll;

  Future<void> _readSystem() async {
    final v = await app.repository.systemOutput().catchError((Object _) => null);
    if (mounted && v != null) setState(() => system = v);
  }

  String? get _systemLabel {
    final v = system;
    if (v == null) return null;
    final name = '${v['name'] ?? ''}'.trim();
    return switch (v['kind']) {
      'bluetooth' => name.isEmpty ? tr('Słuchawki Bluetooth') : tr('{0} · Bluetooth', [name]),
      'usb' => name.isEmpty ? tr('Urządzenie USB') : tr('{0} · USB', [name]),
      'wired' => tr('Słuchawki przewodowe'),
      'hdmi' => 'HDMI',
      _ => tr('Głośnik telefonu'),
    };
  }

  Future<void> _openSystemOutputs() async {
    // Bluetooth plays what the phone plays: leave AirPlay or DLNA first.
    if (app.player.state.selectedDevice != 'auto') await out.choose('auto');
    final opened = await app.repository.openSystemOutputs().catchError((Object _) => false);
    if (!opened) app.message(tr('Ten telefon nie ma systemowego wyboru wyjścia. Połącz słuchawki w ustawieniach Bluetooth.'));
  }

  LibraryScreenState get app => widget.app;
  OutputDevices get out => app.outputs;

  @override
  void initState() {
    super.initState();
    _errorSerial = app.player.state.errorSerial;
    out.addListener(_changed);
    // Looking for devices never changes the current output.
    unawaited(out.refresh());
    if (app.isPhone) {
      unawaited(_readSystem());
      // Headphones connect and disconnect while the sheet is open.
      _systemPoll = Timer.periodic(const Duration(seconds: 2), (_) => unawaited(_readSystem()));
    }
  }

  void _changed() {
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    out.removeListener(_changed);
    _systemPoll?.cancel();
    pin.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => PlayerListener(
    app: app,
    builder: (context, s) {
      if (s.errorSerial != _errorSerial && s.error != null && out.connecting == null) {
        _errorSerial = s.errorSerial;
        out.error = s.error;
      }
      final devices = out.devices, searching = out.searching, connecting = out.connecting, error = out.error;
      final selected = s.selectedDevice;
      final all = [...devices];
      if (!all.any((d) => d.id == selected)) {
        all.insert(0, AudioDevice(selected, s.output?['name']?.toString() ?? tr('Zapisane urządzenie')));
      }
      final current = all.firstWhere((d) => d.id == selected);
      final others = all.where((d) => d.id != selected).toList();
      final currentMissing = out.searched && !searching && selected!='auto' && !devices.any((d) => d.id == selected);
      final yamaha = kindOf(selected) == DeviceKind.dlna &&
          '${current.name} ${s.output?['name'] ?? ''}'.toLowerCase().contains('yamaha');
      return ListView(
        shrinkWrap: true,
        padding: const EdgeInsets.fromLTRB(Sp.l, Sp.s, Sp.l, Sp.l),
        children: [
          Row(
            children: [
              Expanded(child: Text(tr('Połącz z urządzeniem'), style: Txt.title)),
              if (searching)
                const Padding(
                  padding: EdgeInsets.all(10),
                  child: SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2)),
                )
              else
                IconAction(Icons.refresh_rounded, tr('Odśwież'), () => unawaited(out.refresh()), color: secondaryText, box: 40),
            ],
          ),
          const SizedBox(height: Sp.s),
          Text(tr('Aktualne urządzenie'), style: Txt.meta),
          _DeviceTile(
            device: current,
            active: true,
            status: connecting == selected
                ? tr('Łączenie…')
                : s.pairingRequired
                ? tr('Wymaga PIN')
                : currentMissing
                ? tr('Niedostępne')
                : s.buffering
                ? tr('Buforowanie')
                : selected == 'auto' && _systemLabel != null
                ? _systemLabel!
                : s.playing
                ? tr('Odtwarza')
                : tr('Połączono'),
            onTap: null,
          ),
          if(s.currentId!=null && s.output!=null)
            SignalPathView(path:SignalPath.from(s,track:app.index.byId[s.currentId],android:app.isPhone),compact:true),
          if (s.pairingRequired) ...[
            const SizedBox(height: Sp.s),
            Row(
              children: [
                Expanded(
                  child: TextField(
                    controller: pin,
                    keyboardType: TextInputType.number,
                    maxLength: 4,
                    autofocus: true,
                    decoration: InputDecoration(hintText: tr('PIN z ekranu odbiornika'), counterText: ''),
                    onSubmitted: (v) => unawaited(out.command({'action': 'pin', 'value': v.trim()})),
                  ),
                ),
                const SizedBox(width: Sp.s),
                FilledButton(
                  onPressed: () => unawaited(out.command({'action': 'pin', 'value': pin.text.trim()})),
                  child: Text(tr('Połącz')),
                ),
              ],
            ),
          ],
          if (yamaha)
            Align(
              alignment: Alignment.centerLeft,
              child: TextButton.icon(
                onPressed: () => unawaited(out.command({'action': 'receiverPower'})),
                icon: const Icon(Icons.power_settings_new_rounded, size: 18),
                label: Text(tr('Włącz amplituner')),
              ),
            ),
          const SizedBox(height: Sp.s),
          Row(
            children: [
              IconAction(
                s.volume <= 0 ? Icons.volume_off_rounded : Icons.volume_up_rounded,
                s.volume <= 0 ? tr('Przywróć dźwięk') : tr('Wycisz'),
                s.volumeAvailable ? () => unawaited(app.toggleMute()) : null,
                color: secondaryText,
              ),
              Expanded(
                child: Slider(
                  value: app.volume.clamp(0.0, 100.0),
                  max: 100,
                  onChanged: s.volumeAvailable ? app.setVolumeLive : null,
                  onChangeEnd: s.volumeAvailable ? (v) => unawaited(app.commitVolume(v)) : null,
                ),
              ),
            ],
          ),
          if (!s.volumeAvailable)
            Padding(
              padding: EdgeInsets.only(left: 44),
              child: Text(tr('Głośność ustawisz na odbiorniku'), style: Txt.meta),
            ),
          if (error != null && kindOf(selected)!=DeviceKind.local && connecting==null)
            Align(alignment:Alignment.centerLeft,child:TextButton.icon(
              onPressed:()=>unawaited(out.command({'action':'retryReceiver'})),
              icon:const Icon(Icons.refresh_rounded,size:18),label:Text(tr('Połącz ponownie')))),
          if (error != null)
            Container(
              margin: const EdgeInsets.only(top: Sp.s),
              padding: const EdgeInsets.all(Sp.m),
              decoration: BoxDecoration(
                color: const Color(0x22ff6b6b),
                borderRadius: BorderRadius.circular(Rad.control),
              ),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Icon(Icons.error_outline_rounded, size: 18, color: dangerText),
                  const SizedBox(width: Sp.s),
                  Expanded(child: Text(trMessage(error), style: const TextStyle(fontSize: 13))),
                ],
              ),
            ),
          const SizedBox(height: Sp.m),
          Divider(height: 1, color: softBorder),
          const SizedBox(height: Sp.m),
          Text(tr('Dostępne urządzenia'), style: Txt.meta),
          if (!searching && others.isEmpty)
            Padding(
              padding: EdgeInsets.symmetric(vertical: Sp.m),
              child: Text(tr('Nie znaleziono innych urządzeń w tej sieci'), style: Txt.sub),
            ),
          for(final group in [false,true]) ...[
            if(others.any((d)=> (kindOf(d.id)!=DeviceKind.local && kindOf(d.id)!=DeviceKind.test)==group))
              Padding(padding:const EdgeInsets.only(top:Sp.m,bottom:Sp.xs),child:Text(tr(group?'Sieć lokalna':'Wyjścia lokalne'),style:Txt.meta)),
            for (final d in others.where((d)=>(kindOf(d.id)!=DeviceKind.local&&kindOf(d.id)!=DeviceKind.test)==group))
            _DeviceTile(
              device: d,
              active: false,
              status: connecting == d.id ? tr('Łączenie…') : null,
              onTap: connecting == null ? () => unawaited(out.choose(d.id)) : null,
            ),
          ],
          if (searching && others.isEmpty)
            Padding(
              padding: EdgeInsets.symmetric(vertical: Sp.m),
              child: Text(tr('Szukam urządzeń…'), style: Txt.sub),
            ),
          if (app.isPhone)
            InkWell(
              onTap: connecting == null ? () => unawaited(_openSystemOutputs()) : null,
              borderRadius: BorderRadius.circular(Rad.control),
              child: Padding(
                padding: const EdgeInsets.symmetric(vertical: 10, horizontal: Sp.xs),
                child: Row(
                  children: [
                    Container(
                      width: 40,
                      height: 40,
                      decoration: BoxDecoration(color: hoverFill, borderRadius: BorderRadius.circular(Rad.control)),
                      child: Icon(Icons.bluetooth_audio_rounded, color: primaryText, size: 22),
                    ),
                    const SizedBox(width: Sp.m),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(tr('Bluetooth i słuchawki'), style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600)),
                          Text(tr('Wybór wyjścia Androida'), style: Txt.meta),
                        ],
                      ),
                    ),
                    Icon(Icons.chevron_right_rounded, color: secondaryText),
                  ],
                ),
              ),
            ),
        ],
      );
    },
  );
}

class _DeviceTile extends StatelessWidget {
  final AudioDevice device;
  final bool active;
  final String? status;
  final VoidCallback? onTap;
  const _DeviceTile({required this.device, required this.active, required this.status, required this.onTap});
  @override
  Widget build(BuildContext context) {
    final (name, kind) = deviceLabel(device);
    final sub = [?kind, ?status].join(' · ');
    return InkWell(
      onTap: onTap,
      borderRadius: BorderRadius.circular(Rad.control),
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 10, horizontal: Sp.xs),
        child: Row(
          children: [
            AnimatedContainer(
              duration: motion(context, Dur.standard),
              width: 40,
              height: 40,
              decoration: BoxDecoration(
                color: active ? selectedFill : hoverFill,
                borderRadius: BorderRadius.circular(Rad.control),
              ),
              child: Icon(deviceIcon(device.id, device.name), color: active ? accent : primaryText, size: 22),
            ),
            const SizedBox(width: Sp.m),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    name,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: active ? accent : primaryText),
                  ),
                  if (sub.isNotEmpty) Text(sub, maxLines: 1, overflow: TextOverflow.ellipsis, style: Txt.meta),
                ],
              ),
            ),
            if (status == tr('Łączenie…'))
              const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
            else if (active)
              Icon(Icons.check_circle_rounded, color: accent, size: 20),
          ],
        ),
      ),
    );
  }
}

class _CastTrustDialog extends StatefulWidget {
  const _CastTrustDialog();
  @override
  State<_CastTrustDialog> createState()=>_CastTrustDialogState();
}
class _CastTrustDialogState extends State<_CastTrustDialog>{
  final controller=TextEditingController();
  bool get valid=>RegExp(r'^[a-fA-F0-9]{64}$').hasMatch(controller.text.trim().replaceAll(':',''));
  @override
  void dispose(){controller.dispose();super.dispose();}
  @override
  Widget build(BuildContext context)=>AlertDialog(
    title:const Text('Google Cast · experimental'),
    content:Column(mainAxisSize:MainAxisSize.min,children:[
      Text(tr('Podaj niezależnie zweryfikowany odcisk SHA-256 certyfikatu odbiornika. Nie akceptujemy automatycznie certyfikatów znalezionych w sieci.')),
      TextField(controller:controller,decoration:const InputDecoration(labelText:'SHA-256'),onChanged:(_)=>setState((){}))
    ]),
    actions:[TextButton(onPressed:()=>Navigator.pop(context),child:Text(tr('Anuluj'))),
      FilledButton(onPressed:valid?()=>Navigator.pop(context,controller.text.trim()):null,child:Text(tr('Połącz')))]
  );
}
