; Let Nearbox receive files: allow inbound connections to the app on private and public
; networks (direct hotspots are often marked Public). Every connection still needs TLS
; and the user's approval in the app.
; Also adds "Send with Nearbox" to Explorer's right-click menu for files and folders
; (on Windows 11 it is under "Show more options").
!macro NSIS_HOOK_POSTINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Nearbox"'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="Nearbox" dir=in action=allow program="$INSTDIR\nearbox.exe" enable=yes profile=private,public,domain'
  WriteRegStr HKLM "Software\Classes\*\shell\Nearbox" "" "Send with Nearbox"
  WriteRegStr HKLM "Software\Classes\*\shell\Nearbox" "Icon" "$INSTDIR\nearbox.exe"
  WriteRegStr HKLM "Software\Classes\*\shell\Nearbox" "MultiSelectModel" "Player"
  WriteRegStr HKLM "Software\Classes\*\shell\Nearbox\command" "" '"$INSTDIR\nearbox.exe" --send "%1"'
  WriteRegStr HKLM "Software\Classes\Directory\shell\Nearbox" "" "Send with Nearbox"
  WriteRegStr HKLM "Software\Classes\Directory\shell\Nearbox" "Icon" "$INSTDIR\nearbox.exe"
  WriteRegStr HKLM "Software\Classes\Directory\shell\Nearbox" "MultiSelectModel" "Player"
  WriteRegStr HKLM "Software\Classes\Directory\shell\Nearbox\command" "" '"$INSTDIR\nearbox.exe" --send "%1"'
  ; An update replaces nearbox.exe in place, and Windows can keep showing a blank icon for it
  ; (taskbar, Start menu) from its icon cache. Tell Explorer the app and its icons changed.
  System::Call 'shell32::SHChangeNotify(i 0x2000, i 0x5, w "$INSTDIR\nearbox.exe", i 0)'
  System::Call 'shell32::SHChangeNotify(i 0x2000, i 0x5, w "$SMPROGRAMS\Nearbox.lnk", i 0)'
  System::Call 'shell32::SHChangeNotify(i 0x2000, i 0x5, w "$DESKTOP\Nearbox.lnk", i 0)'
  System::Call 'shell32::SHChangeNotify(i 0x08000000, i 0, i 0, i 0)'
!macroend

!macro NSIS_HOOK_POSTUNINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Nearbox"'
  DeleteRegKey HKLM "Software\Classes\*\shell\Nearbox"
  DeleteRegKey HKLM "Software\Classes\Directory\shell\Nearbox"
!macroend
