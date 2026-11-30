; Pomotroid 自定义 NSIS 钩子。
;
; 目标：升级安装时**不卸载**旧版本，直接覆盖安装，从而保留用户数据
; （数据库、设置、主题、自定义音效）。
;
; 关键：数据目录是 `$APPDATA\Pomotroid`（不含 bundle id），不是
; `$APPDATA\${BUNDLEID}`。早期版本曾把数据放在 `$APPDATA\${BUNDLEID}`，
; 备份时两个都要处理，否则升级会抹掉老用户的设置。
;
; 另外还要清理**遗留的旧安装目录**：早期版本可能装在
; `C:\Program Files\Pomotroid`（perMachine），而现在是 perUser 装到
; `$LOCALAPPDATA\Pomotroid`。两个都留着会让桌面快捷方式指向旧 exe，
; 用户点桌面图标实际跑的是旧版本 —— 表现为「配置怎么都改不对」。
;
; 本文件必须是 UTF-8（无 BOM）。

!macro NSIS_HOOK_PREINSTALL
  ; --- 备份用户数据 ---
  RMDir /r "$TEMP\pomotroid-userdata-backup"
  ${If} ${FileExists} "$APPDATA\Pomotroid\*.*"
    DetailPrint "Backing up user data (Pomotroid)..."
    CreateDirectory "$TEMP\pomotroid-userdata-backup"
    CopyFiles /SILENT "$APPDATA\Pomotroid\*.*" "$TEMP\pomotroid-userdata-backup"
  ${EndIf}
  ${If} ${FileExists} "$APPDATA\${BUNDLEID}\*.*"
    DetailPrint "Backing up user data (${BUNDLEID})..."
    CreateDirectory "$TEMP\pomotroid-userdata-backup-bundle"
    CopyFiles /SILENT "$APPDATA\${BUNDLEID}\*.*" "$TEMP\pomotroid-userdata-backup-bundle"
  ${EndIf}

  ; --- 清理遗留的 perMachine 旧安装（它的桌面快捷方式指向旧 exe）---
  StrCpy $R9 ""
  ReadEnvStr $R9 "ProgramW6432"
  ${If} $R9 == ""
    ReadEnvStr $R9 "ProgramFiles"
  ${EndIf}
  ${If} $R9 != ""
    ${If} ${FileExists} "$R9\Pomotroid\pomotroid.exe"
      ${If} "$R9\Pomotroid" != "$INSTDIR"
        DetailPrint "Removing stale machine-wide install at $R9\Pomotroid..."
        SetShellVarContext all
        Delete "$DESKTOP\Pomotroid.lnk"
        Delete "$SMPROGRAMS\Pomotroid.lnk"
        SetShellVarContext current
        DeleteRegKey HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\Pomotroid"
        RMDir /r "$R9\Pomotroid"
      ${EndIf}
    ${EndIf}
  ${EndIf}
!macroend

!macro NSIS_HOOK_POSTINSTALL
  ; --- 还原用户数据：只在目标缺失时补回，避免覆盖新版本已写入的内容 ---
  ${If} ${FileExists} "$TEMP\pomotroid-userdata-backup\*.*"
    DetailPrint "Restoring user data (Pomotroid)..."
    CreateDirectory "$APPDATA\Pomotroid"
    CopyFiles /SILENT "$TEMP\pomotroid-userdata-backup\*.*" "$APPDATA\Pomotroid"
    RMDir /r "$TEMP\pomotroid-userdata-backup"
  ${EndIf}
  ${If} ${FileExists} "$TEMP\pomotroid-userdata-backup-bundle\*.*"
    DetailPrint "Restoring user data (${BUNDLEID})..."
    CreateDirectory "$APPDATA\${BUNDLEID}"
    CopyFiles /SILENT "$TEMP\pomotroid-userdata-backup-bundle\*.*" "$APPDATA\${BUNDLEID}"
    RMDir /r "$TEMP\pomotroid-userdata-backup-bundle"
  ${EndIf}
!macroend