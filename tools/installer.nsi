; Mytify installer for Windows 10/11 x64: per-user install (no admin), Start menu and desktop shortcuts,
; uninstaller, WebView2 check. The music library in %LOCALAPPDATA%\Mytify stays on uninstall.
; makensis -DEXE=<mytify.exe> -DOUT=<setup.exe> -DICON=<ico> -DVERSION=<x.y.z> tools/installer.nsi
Unicode true
!include "MUI2.nsh"
Name "Mytify"
OutFile "${OUT}"
InstallDir "$LOCALAPPDATA\Programs\Mytify"
RequestExecutionLevel user
SetCompressor /SOLID lzma
VIProductVersion "${VERSION}.0"
VIAddVersionKey /LANG=1045 "ProductName" "Mytify"
VIAddVersionKey /LANG=1045 "FileDescription" "Instalator Mytify"
VIAddVersionKey /LANG=1045 "FileVersion" "${VERSION}"
VIAddVersionKey /LANG=1045 "ProductVersion" "${VERSION}"
VIAddVersionKey /LANG=1045 "CompanyName" "Mateusz Kanik"
VIAddVersionKey /LANG=1045 "LegalCopyright" "Mateusz Kanik, kanik.dev"
!define MUI_ICON "${ICON}"
!define MUI_UNICON "${ICON}"
!define MUI_FINISHPAGE_RUN "$INSTDIR\Mytify.exe"
!define MUI_FINISHPAGE_RUN_TEXT "Uruchom Mytify"
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "Polish"

!define UNKEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\Mytify"
!define WEBVIEW2 "{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}"

; Mytify draws its window with Microsoft Edge WebView2 (part of Windows 11, usually present on Windows 10)
Function .onInit
  ReadRegStr $0 HKLM "SOFTWARE\WOW6432Node\Microsoft\EdgeUpdate\Clients\${WEBVIEW2}" "pv"
  StrCmp $0 "" 0 found
  ReadRegStr $0 HKCU "Software\Microsoft\EdgeUpdate\Clients\${WEBVIEW2}" "pv"
  StrCmp $0 "" 0 found
  MessageBox MB_YESNO|MB_ICONINFORMATION "Mytify potrzebuje składnika Microsoft Edge WebView2, którego nie ma na tym komputerze.$\r$\n$\r$\nOtworzyć stronę pobierania? Zainstaluj go, a potem uruchom ten instalator ponownie." IDNO found
  ExecShell "open" "https://go.microsoft.com/fwlink/p/?LinkId=2124703"
  Abort
  found:
FunctionEnd

Section "Mytify"
  nsExec::Exec 'taskkill /IM Mytify.exe /F'
  Sleep 500
  SetOutPath "$INSTDIR"
  File "/oname=Mytify.exe" "${EXE}"
  !ifdef AIRPLAY
    File "/oname=mytify_airplay.dll" "${AIRPLAY}"
  !endif
  File "/oname=Mytify.ico" "${ICON}"
  CreateShortcut "$SMPROGRAMS\Mytify.lnk" "$INSTDIR\Mytify.exe" "" "$INSTDIR\Mytify.ico"
  CreateShortcut "$DESKTOP\Mytify.lnk" "$INSTDIR\Mytify.exe" "" "$INSTDIR\Mytify.ico"
  WriteUninstaller "$INSTDIR\Odinstaluj.exe"
  WriteRegStr HKCU "${UNKEY}" "DisplayName" "Mytify"
  WriteRegStr HKCU "${UNKEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNKEY}" "Publisher" "Mateusz Kanik"
  WriteRegStr HKCU "${UNKEY}" "URLInfoAbout" "https://kanik.dev"
  WriteRegStr HKCU "${UNKEY}" "DisplayIcon" "$INSTDIR\Mytify.ico"
  WriteRegStr HKCU "${UNKEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${UNKEY}" "UninstallString" '"$INSTDIR\Odinstaluj.exe"'
  WriteRegDWORD HKCU "${UNKEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNKEY}" "NoRepair" 1
SectionEnd

Section "Uninstall"
  nsExec::Exec 'taskkill /IM Mytify.exe /F'
  Sleep 500
  Delete "$SMPROGRAMS\Mytify.lnk"
  Delete "$DESKTOP\Mytify.lnk"
  RMDir /r "$INSTDIR"
  DeleteRegKey HKCU "${UNKEY}"
SectionEnd
