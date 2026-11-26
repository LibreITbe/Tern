; Hooks for Tauri's NSIS installer (the .exe setup).
;
; Registers Tern as a mail app (mailto: links) the way Windows expects, so it is
; listed under Settings › Apps › Default apps and the user can pick it there.
; Tern does not take over mailto: itself: Windows keeps the user's choice.
;
; The .exe installs per user without admin rights, so everything goes to HKCU.
; The MSI writes the same keys machine-wide (src-tauri/wix/mailto.wxs).
; src-tauri/src/mailto.rs looks for both.

!macro NSIS_HOOK_POSTINSTALL
  ; ProgID for mailto: links.
  WriteRegStr HKCU "Software\Classes\Tern.Url.mailto" "" "Tern mailto link"
  WriteRegStr HKCU "Software\Classes\Tern.Url.mailto" "URL Protocol" ""
  WriteRegStr HKCU "Software\Classes\Tern.Url.mailto" "FriendlyTypeName" "Tern mailto link"
  WriteRegStr HKCU "Software\Classes\Tern.Url.mailto\DefaultIcon" "" '"$INSTDIR\${MAINBINARYNAME}.exe",0'
  WriteRegStr HKCU "Software\Classes\Tern.Url.mailto\shell\open\command" "" '"$INSTDIR\${MAINBINARYNAME}.exe" "%1"'
  ; Capabilities: what Default apps lists for Tern.
  WriteRegStr HKCU "Software\LibreIT\Tern\Capabilities" "ApplicationName" "Tern"
  WriteRegStr HKCU "Software\LibreIT\Tern\Capabilities" "ApplicationDescription" "Mail, calendar and contacts for JMAP servers"
  WriteRegStr HKCU "Software\LibreIT\Tern\Capabilities" "ApplicationIcon" '"$INSTDIR\${MAINBINARYNAME}.exe",0'
  WriteRegStr HKCU "Software\LibreIT\Tern\Capabilities\URLAssociations" "mailto" "Tern.Url.mailto"
  WriteRegStr HKCU "Software\RegisteredApplications" "Tern" "Software\LibreIT\Tern\Capabilities"
!macroend

!macro NSIS_HOOK_POSTUNINSTALL
  DeleteRegValue HKCU "Software\RegisteredApplications" "Tern"
  DeleteRegKey HKCU "Software\LibreIT\Tern"
  DeleteRegKey /ifempty HKCU "Software\LibreIT"
  DeleteRegKey HKCU "Software\Classes\Tern.Url.mailto"
!macroend
