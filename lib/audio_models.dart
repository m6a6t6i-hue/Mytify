class AudioDevice {
  final String id, name;
  const AudioDevice(this.id, this.name);
  factory AudioDevice.fromJson(Map<String, dynamic> j) =>
      AudioDevice(j['id'] as String, j['name'] as String);
}

class AudioSnapshot {
  final bool available,
      playing,
      completed,
      buffering,
      repeat,
      shuffled,
      pairingRequired,
      volumeAvailable;
  final List<String> queueIds;
  final String? queueToken;
  final String? currentId, error;
  final int index, errorSerial, revision, underrunFrames, renderedFrames;
  final double volume;
  final Duration position, duration;
  final Map<String, dynamic>? source, output;

  /// {enabled, gains[10]} when this platform has the equalizer.
  final Map<String, dynamic>? equalizer;
  final bool directPcm, directPcmExact;
  final String? replayGain;
  final int? crossfeed;
  final bool? loudnessBusy;
  final bool loudnessAlbum;
  final List<int>? loudnessProgress;
  final Map<String,dynamic>? loudnessResult;
  final String? loudnessError;

  /// The station on air: {id, name, url, logo, title, station, codec, bitrate, reconnecting}.
  /// `title` is only what the station itself reports.
  final Map<String, dynamic>? radio;
  final String selectedDevice;
  const AudioSnapshot({
    this.volumeAvailable = true,
    this.pairingRequired = false,
    this.available = true,
    this.playing = false,
    this.completed = false,
    this.buffering = false,
    this.repeat = false,
    this.shuffled = false,
    this.queueIds = const [],
    this.queueToken,
    this.currentId,
    this.error,
    this.index = 0,
    this.errorSerial = 0,
    this.revision = 0,
    this.underrunFrames = 0,
    this.renderedFrames = 0,
    this.volume = 80,
    this.position = Duration.zero,
    this.duration = Duration.zero,
    this.source,
    this.output,
    this.equalizer,
    this.directPcm = false,
    this.directPcmExact = false,
    this.replayGain,
    this.crossfeed,
    this.loudnessBusy,
    this.loudnessAlbum = false,
    this.loudnessProgress,
    this.loudnessResult,
    this.loudnessError,
    this.radio,
    this.selectedDevice = 'auto',
  });
  factory AudioSnapshot.fromJson(Map<String, dynamic> j, {AudioSnapshot? previous}) => AudioSnapshot(
    volumeAvailable: j['volumeAvailable'] != false,
    pairingRequired: j['pairingRequired'] == true,
    available: j['available'] == true,
    playing: j['playing'] == true,
    completed: j['completed'] == true,
    buffering: j['buffering'] == true,
    repeat: j['repeat'] == true,
    shuffled: j['shuffled'] == true,
    queueIds: _queue(j, previous),
    queueToken: j['queueToken'] as String?,
    currentId: j['currentId'] as String?,
    error: j['error'] as String?,
    index: (j['index'] as num).toInt(),
    errorSerial: (j['errorSerial'] as num).toInt(),
    revision: (j['revision'] as num).toInt(),
    underrunFrames: (j['underrunFrames'] as num).toInt(),
    renderedFrames: (j['renderedFrames'] as num).toInt(),
    volume: (j['volume'] as num).toDouble(),
    position: Duration(milliseconds: (j['positionMs'] as num).toInt()),
    duration: Duration(milliseconds: (j['durationMs'] as num).toInt()),
    source: j['source'] as Map<String, dynamic>?,
    output: j['output'] as Map<String, dynamic>?,
    equalizer: j['equalizer'] as Map<String, dynamic>?,
    directPcm: j['directPcm'] == true,
    directPcmExact: j['directPcmExact'] == true,
    replayGain: j['replayGain'] as String?,
    crossfeed: (j['crossfeed'] as num?)?.toInt(),
    loudnessBusy: j['loudnessBusy'] as bool?,
    loudnessAlbum: j['loudnessAlbum'] == true,
    loudnessProgress: j['loudnessProgress'] is List ? (j['loudnessProgress'] as List).map((v)=>(v as num).toInt()).toList() : null,
    loudnessResult: j['loudnessResult'] is Map ? Map<String,dynamic>.from(j['loudnessResult'] as Map) : null,
    loudnessError: j['loudnessError'] as String?,
    radio: j['radio'] is Map ? Map<String, dynamic>.from(j['radio'] as Map) : null,
    selectedDevice: j['selectedDevice'] as String,
  );
}

List<String> _queue(Map<String, dynamic> j, AudioSnapshot? previous) {
  final incoming = j['queueIds'];
  final old = previous?.queueIds;
  if (incoming == null) {
    if (previous != null && previous.queueToken != null &&
        j['queueToken'] == previous.queueToken) {
      return previous.queueIds;
    }
    throw const FormatException('Missing audio queue');
  }
  final ids = (incoming as List).cast<String>();
  if (old != null && old.length == ids.length) {
    var same = true;
    for (var i = 0; i < ids.length; i++) {
      if (old[i] != ids[i]) {
        same = false;
        break;
      }
    }
    if (same) return old;
  }
  return List<String>.unmodifiable(ids);
}
