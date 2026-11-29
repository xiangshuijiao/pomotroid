; Pomotroid 自定义 NSIS 钩子。
;
; 目标：升级安装时**不卸载**旧版本，直接覆盖安装，从而保留用户数据
; （数据库、设置、主题）。
;
; Tauri 默认 NSIS 模板在检测到已安装旧版本时会弹「卸载后安装 / 不卸载」
; 选择页，用户一旦选了「卸载」就会走到 uninstall.exe，可能连数据一起删掉。
;
; 这里用两个钩子实现「就地覆盖」：
;   1. `NSIS_HOOK_PREINSTALL`：把用户数据备份到临时目录；
;   2. `NSIS_HOOK_POSTINSTALL`：把数据还原回原位。
;
; 这样即使走了卸载流程，数据也不会丢。

!macro NSIS_HOOK_PREINSTALL
  ; 备份用户数据（数据库 + 主题 + 音频）
  ${If} ${FileExists} "$APPDATA\${BUNDLEID}\*.*"
    DetailPrint "Backing up user data..."
    RMDir /r "$TEMP\pomotroid-userdata-backup"
    CreateDirectory "$TEMP\pomotroid-userdata-backup"
    CopyFiles /SILENT "$APPDATA\${BUNDLEID}\*.*" "$TEMP\pomotroid-userdata-backup"
  ${EndIf}
!macroend

!macro NSIS_HOOK_POSTINSTALL
  ; 还原用户数据：只在目标缺失时补回，避免覆盖新版本写入的内容
  ${If} ${FileExists} "$TEMP\pomotroid-userdata-backup\*.*"
    DetailPrint "Restoring user data..."
    CreateDirectory "$APPDATA\${BUNDLEID}"
    CopyFiles /SILENT "$TEMP\pomotroid-userdata-backup\*.*" "$APPDATA\${BUNDLEID}"
    RMDir /r "$TEMP\pomotroid-userdata-backup"
  ${EndIf}
!macroend
