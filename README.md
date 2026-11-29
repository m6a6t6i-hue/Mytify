# Mytify

Odtwarzacz muzyki na Windows i Androida (z Android Auto). Działa jak te, do których jesteś
przyzwyczajony, tylko bez tego, co przeszkadza, i z tym, czego naprawdę potrzebujesz.

- Twoja biblioteka: pliki z dysku, serwery muzyki (Subsonic/Navidrome), udziały sieciowe (SMB, WebDAV).
- Zgrywanie z płyt winylowych, CD, kaset i innych aplikacji, z automatycznym podziałem albumu na utwory.
- Muzyka z PC na telefon w sieci lokalnej: parowanie kodem QR, potem działa bez komputera.
- Android Auto, radio internetowe, AirPlay.

Pobieranie: strona Myappz. Autor: Mateusz Kanik, [kanik.dev](https://kanik.dev).

## Budowanie

Wymagania: Flutter (stable), Rust (cargo), CMake, Node.js, na Windows Visual Studio z narzędziami C++.

- Windows: `BUILD_WINDOWS.cmd` (instalator: `tools/installer.nsi`, NSIS).
- Android (ARM64): `BUILD_ANDROID.cmd`. Klucz podpisu nie jest w repozytorium; bez niego
  APK podpisuje domyślny klucz debug. W CI klucz pochodzi z sekretu `MYTIFY_KEYSTORE`.

Dokumentacja: `docs/ARCHITEKTURA.md`, testy: `docs/TESTY.md`, zmiany: `docs/changelog/`.

## Licencja

MIT, zob. [LICENSE](LICENSE). Składniki zewnętrzne mają własne licencje, zob. `docs/THIRD_PARTY_NOTICES.txt`.

---

**English.** Mytify is a music player for Windows and Android (with Android Auto): your own library from
disk, music servers and network shares, ripping from vinyl, CD, tapes and other apps with automatic
splitting into tracks, and PC to phone transfer over the local network. Build with `BUILD_WINDOWS.cmd`
or `BUILD_ANDROID.cmd`. MIT licensed; third-party notices in `docs/`.
