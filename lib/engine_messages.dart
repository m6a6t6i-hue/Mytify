/// Short Polish texts for technical messages the engines write in English. Codes and
/// protocol details stay in the logs; the listener needs to know what to do.
final _rules = <(RegExp, String)>[
  for (final (pattern, text) in const [
    // Jellyfin and Plex
    (r'Invalid Jellyfin login response.*', 'Jellyfin: nieprawidłowa odpowiedź serwera.'),
    (r'(Jellyfin login failed|Invalid Jellyfin (login|credentials)|Jellyfin HTTP 401|Jellyfin user does not match).*', 'Nieprawidłowy login lub hasło Jellyfin.'),
    (r'Enter Jellyfin .*', 'Podaj login i hasło Jellyfin.'),
    (r'(Add a new (Jellyfin|Plex) source|Plex server identity changed).*', 'Inny serwer lub konto dodaj jako nowe źródło.'),
    (r'(Jellyfin|Plex) playlist .*(unconfirmed|refresh before retrying).*', 'Nie wiadomo, czy playlista powstała. Odśwież bibliotekę.'),
    (r'Every track must belong .*', 'Na serwer można wysłać tylko utwory, które na nim są.'),
    (r'Invalid Plex playlist \(.*', 'Na Plex można wysłać playlistę do 200 utworów.'),
    (r'No reachable HTTPS Plex .*', 'Serwer Plex nie odpowiada albo nie ma na nim muzyki.'),
    (r'(Plex sign-in expired|Invalid Plex PIN|Unexpected Plex PIN).*', 'Logowanie wygasło. Zacznij od nowa.'),
    (r'(Jellyfin (connection failed|response|source is closed|audio read|HTTP 5)|Incomplete Jellyfin|Truncated Jellyfin).*', 'Brak połączenia z Jellyfin.'),
    (r'(Plex (account )?(connection failed|response|source is closed|audio read|HTTP 5|account HTTP 5)|Incomplete Plex|Truncated Plex).*', 'Brak połączenia z Plex.'),
    (r'((Invalid|Missing|Empty|Unexpected|Unsupported|Encoded|Unknown|Wrong|Duplicate|Unconfirmed|Premature|Select a|Too many)( [\w-]+){0,4} Jellyfin\b|Jellyfin (HTTP|server|playlist|favorite|logout|login|library|original|returned|requires|file) ).*', 'Jellyfin: operacja się nie powiodła.'),
    (r'((Invalid|Missing|Empty|Unexpected|Unsupported|Encoded|Unknown|Wrong|Duplicate|Unconfirmed|Premature|Select a|Too many)( [\w-]+){0,4} Plex\b|Plex (HTTP|server|playlist|write|library|original|returned|requires|file|account|sync) ).*', 'Plex: operacja się nie powiodła.'),
    (r'(Original audio read failed|Missing original audio stream).*', 'Nie można odczytać pliku z serwera.'),
    // Receivers
    (r'Cast radio is not yet supported.*', 'Chromecast nie odtwarza jeszcze radia.'),
    (r'(Disconnect the current|Disconnect and select).*', 'Najpierw rozłącz obecny odbiornik.'),
    (r'Cast (disconnected|connection lost).*', 'Utracono połączenie z Chromecastem.'),
    (r'(Could not start Cast|Google Cast unavailable|(Invalid|Missing|Unsupported|Unexpected|No|Truncated|Duplicate) Cast [a-z]|Cast (session|receiver|queue|connection|resume|rejected|response|load|playback|needs|requires|request|varint|frame)).*', 'Nie udało się połączyć z Chromecastem.'),
    (r'(Receiver connection|Receiver unavailable|No receiver selected).*', 'Odbiornik nie odpowiada.'),
    (r'Shuffle is not yet supported .*', 'Losowa kolejność nie działa na tym odbiorniku.'),
    (r'(An output change is|Output change in progress).*', 'Trwa zmiana urządzenia.'),
    // USB and exclusive output
    (r'USB DAC disconnected.*', 'Odłączono DAC USB.'),
    (r'(USB DAC unavailable|Select a USB DAC).*', 'Wybierz DAC USB.'),
    (r'Requires Android 14.*', 'Wymaga Androida 14.'),
    (r'(PCM32 requires|Disable EQ|USB direct requires|Disable (ordinary )?USB|Disable direct USB|USB direct stopped).*', 'Wyłącz korektor, ReplayGain i crossfeed, a głośność ustaw na 100%.'),
    (r'((Cannot (prime|select)|Invalid|Local|Exact|Not stereo integer|Native) )?(USB )?(PCM32|FLAC32) .*', 'Urządzenie nie przyjmuje tego pliku bezpośrednio.'),
    // Loudness
    (r'Analysis cancelled.*', 'Przerwano analizę.'),
    (r'(Analysis already running|A scan is already running).*', 'Analiza już trwa.'),
    (r'(Album analysis requires|Analysis requires).*', 'Analiza działa tylko dla plików na tym urządzeniu.'),
    (r'Album does not contain current track.*', 'Włącz utwór z tego albumu.'),
    (r'(Analysis failed|Album exceeds analysis limit|Invalid loudness measurement|Missing audio codec).*', 'Nie udało się przeanalizować utworu.'),
  ])
    (RegExp(pattern, dotAll: true), text),
];

/// Only whole messages: the words are too common to look for inside a title.
final _whole = RegExp(
  r'^(Invalid (album|playlist|track|track list|track id|track ID|station\.?|music server \w+)|Missing (source|playlist name|volume)|No (playback session|player|track selected|audio track)|Local player required)$',
);

String plainMessage(String message) {
  if (_whole.hasMatch(message)) return 'Operacja się nie powiodła.';
  for (final (rule, text) in _rules) {
    final m = rule.firstMatch(message);
    // From the start of a message or after "Source name: ", never from the middle of a word.
    if (m != null && (m.start == 0 || message[m.start - 1] == ' ')) {
      return message.replaceRange(m.start, message.length, text);
    }
  }
  return message;
}
