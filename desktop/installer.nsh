!macro NSIS_HOOK_POSTINSTALL
  DetailPrint "Preparing Noteheim so that it opens fast"
  ExecWait '"$INSTDIR\noteheim.exe" --warm'
  ; Windows lists it in its startup apps, where it can be turned off. Tauri's uninstaller removes it.
  WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "${PRODUCTNAME}" '"$INSTDIR\noteheim.exe" --hidden'
!macroend
