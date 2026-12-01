; FabricLink installer hooks (Tauri NSIS template, per-machine install).
;
; Install:   stop the old service (its file is replaced), install the official
;            OpenVPN (OpenVPN + TAP and DCO drivers) unless OpenVPN 2.6 or newer
;            is present, then register and start fabriclink-service.
; Uninstall: remove the service; remove OpenVPN only if this installer put it
;            there. Not run for in-place updates (/UPDATE).

!define FL_REGKEY "SOFTWARE\FabricLink"
!define FL_OVPN_ADDLOCAL "OpenVPN,Drivers,Drivers.TAPWindows6,Drivers.OvpnDco"

!macro NSIS_HOOK_PREINSTALL
  ${If} ${FileExists} "$INSTDIR\fabriclink-service.exe"
    DetailPrint "Stopping the FabricLink service"
    nsExec::ExecToLog '"$INSTDIR\fabriclink-service.exe" stop'
    Pop $0
  ${EndIf}
!macroend

!macro NSIS_HOOK_POSTINSTALL
  ; OpenVPN: keep an existing 2.6+ installation (it has DCO and the
  ; management features FabricLink needs); otherwise install ours.
  StrCpy $1 "install"
  ReadRegStr $0 HKLM "SOFTWARE\OpenVPN" "exe_path"
  ${If} $0 != ""
  ${AndIf} ${FileExists} "$0"
    GetDLLVersion "$0" $2 $3
    IntOp $4 $2 >> 16      ; major
    IntOp $5 $2 & 0xFFFF   ; minor
    ${If} $4 > 2
      StrCpy $1 "keep"
    ${ElseIf} $4 == 2
    ${AndIf} $5 >= 6
      StrCpy $1 "keep"
    ${EndIf}
  ${EndIf}
  ${If} $1 == "install"
    DetailPrint "Installing OpenVPN"
    nsExec::ExecToLog 'msiexec /i "$INSTDIR\redist\OpenVPN.msi" ADDLOCAL=${FL_OVPN_ADDLOCAL} /qn /norestart'
    Pop $0
    ${If} $0 == 0
    ${OrIf} $0 == 3010
      WriteRegDWORD HKLM "${FL_REGKEY}" "InstalledOpenVPN" 1
    ${Else}
      MessageBox MB_ICONEXCLAMATION|MB_OK "OpenVPN could not be installed (error $0). FabricLink cannot connect until OpenVPN is installed." /SD IDOK
    ${EndIf}
  ${Else}
    DetailPrint "Keeping the installed OpenVPN"
  ${EndIf}

  DetailPrint "Registering the FabricLink service"
  nsExec::ExecToLog '"$INSTDIR\fabriclink-service.exe" install'
  Pop $0
  ${If} $0 != 0
    MessageBox MB_ICONEXCLAMATION|MB_OK "The FabricLink service could not be started (error $0)." /SD IDOK
  ${EndIf}
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  ${If} $UpdateMode <> 1
    DetailPrint "Removing the FabricLink service"
    nsExec::ExecToLog '"$INSTDIR\fabriclink-service.exe" uninstall'
    Pop $0
    ReadRegDWORD $0 HKLM "${FL_REGKEY}" "InstalledOpenVPN"
    ${If} $0 == 1
      DetailPrint "Removing OpenVPN"
      nsExec::ExecToLog 'msiexec /x "$INSTDIR\redist\OpenVPN.msi" /qn /norestart'
      Pop $0
    ${EndIf}
    DeleteRegKey HKLM "${FL_REGKEY}"
  ${Else}
    nsExec::ExecToLog '"$INSTDIR\fabriclink-service.exe" stop'
    Pop $0
  ${EndIf}
!macroend

!macro NSIS_HOOK_POSTUNINSTALL
  ${If} $UpdateMode <> 1
    ; Service logs and the private run directory.
    RMDir /r "$COMMONPROGRAMDATA\FabricLink"
  ${EndIf}
!macroend
