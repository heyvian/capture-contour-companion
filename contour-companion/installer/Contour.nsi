Unicode true
RequestExecutionLevel user
SetCompressor /SOLID lzma

!include "MUI2.nsh"
!include "x64.nsh"

!ifndef APP_VERSION
!define APP_VERSION "0.2.10"
!endif

Name "Contour Companion"
OutFile "dist/Contour-Companion-Setup-${APP_VERSION}-x64.exe"
InstallDir "$LOCALAPPDATA\Programs\Contour Companion"
InstallDirRegKey HKCU "Software\Contour\Companion" "InstallDir"
BrandingText "Contour Companion"
VIProductVersion "${APP_VERSION}.0"
VIAddVersionKey "ProductName" "Contour Companion"
VIAddVersionKey "FileDescription" "Contour Companion installer"
VIAddVersionKey "FileVersion" "${APP_VERSION}"
VIAddVersionKey "ProductVersion" "${APP_VERSION}"

!define MUI_ABORTWARNING
!define MUI_FINISHPAGE_RUN "$INSTDIR\ContourCompanion.exe"
!define MUI_FINISHPAGE_RUN_TEXT "Open Contour Companion"
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

Function .onInit
  ${IfNot} ${RunningX64}
    MessageBox MB_ICONSTOP "Contour Companion requires 64-bit Windows."
    Abort
  ${EndIf}
  SetShellVarContext current
FunctionEnd

Section "Install"
  SetOutPath "$INSTDIR"
  File "dist/ContourCompanion.exe"
  File "README.md"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateDirectory "$SMPROGRAMS\Contour Companion"
  CreateShortCut "$SMPROGRAMS\Contour Companion\Contour Companion.lnk" "$INSTDIR\ContourCompanion.exe"
  CreateShortCut "$SMPROGRAMS\Contour Companion\Uninstall.lnk" "$INSTDIR\Uninstall.exe"
  WriteRegStr HKCU "Software\Contour\Companion" "InstallDir" "$INSTDIR"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\ContourCompanion" "DisplayName" "Contour Companion"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\ContourCompanion" "Publisher" "Contour"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\ContourCompanion" "DisplayVersion" "${APP_VERSION}"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\ContourCompanion" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\ContourCompanion" "UninstallString" '$\"$INSTDIR\Uninstall.exe$\"'
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\ContourCompanion" "NoModify" 1
  WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\ContourCompanion" "NoRepair" 1
SectionEnd

Section "Uninstall"
  SetShellVarContext current
  Delete "$SMPROGRAMS\Contour Companion\Contour Companion.lnk"
  Delete "$SMPROGRAMS\Contour Companion\Uninstall.lnk"
  RMDir "$SMPROGRAMS\Contour Companion"
  Delete "$INSTDIR\ContourCompanion.exe"
  Delete "$INSTDIR\README.md"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
  DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\ContourCompanion"
  DeleteRegKey HKCU "Software\Contour\Companion"
SectionEnd
