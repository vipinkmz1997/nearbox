; Let Nearbox receive files: allow inbound connections to the app on private and public
; networks (direct hotspots are often marked Public). Every connection still needs TLS
; and the user's approval in the app.
!macro NSIS_HOOK_POSTINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Nearbox"'
  nsExec::ExecToLog 'netsh advfirewall firewall add rule name="Nearbox" dir=in action=allow program="$INSTDIR\nearbox.exe" enable=yes profile=private,public,domain'
!macroend

!macro NSIS_HOOK_POSTUNINSTALL
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Nearbox"'
!macroend
