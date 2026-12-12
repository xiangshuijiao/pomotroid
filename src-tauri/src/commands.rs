/// All #[tauri::command] functions exposed to the Svelte frontend via Tauri IPC.
///
/// Commands are grouped by domain: Timer, Settings, Themes, Stats.
/// Each command returns `Result<T, String>` so errors surface cleanly in JS.
use log::LevelFilter;
use tauri::{AppHandle, Emitter, Manager, State};

use std::sync::Arc;

use crate::audio::{self, AudioManager};
use crate::notifications;
use crate::db::{queries, DbState};
use crate::reminder::{self, ReminderSnapshot};
use crate::settings::{self, Settings};
use crate::shortcuts;
use crate::themes::{self, Theme};
use crate::timer::{TimerController, TimerSnapshot};
use crate::tray::{self, TrayState};
use crate::websocket::{self, WsState};

// ---------------------------------------------------------------------------
// CMD-01 — Timer commands
// ---------------------------------------------------------------------------

/// Toggle the timer: start if idle, resume if paused, pause if running.
/// This is the primary action bound to the space bar and the play/pause button.
#[tauri::command]
pub fn timer_toggle(timer: State<'_, TimerController>) {
    timer.toggle();
}

/// Reset the current round's timer without advancing the sequence.
#[tauri::command]
pub fn timer_reset(timer: State<'_, TimerController>) {
    timer.reset();
}

/// Skip the current round: fires Complete immediately and advances to the next.
#[tauri::command]
pub fn timer_skip(timer: State<'_, TimerController>) {
    timer.skip();
}

/// Restart the current round from zero without advancing the sequence.
/// Round type and round number are preserved; only elapsed time is reset.
#[tauri::command]
pub fn timer_restart_round(timer: State<'_, TimerController>) {
    timer.restart_round();
}

/// Return a full snapshot of the current timer state.
/// Called once on frontend mount to hydrate stores.
#[tauri::command]
pub fn timer_get_state(timer: State<'_, TimerController>) -> TimerSnapshot {
    timer.get_snapshot()
}

// ---------------------------------------------------------------------------
// CMD-02 — Settings commands
// ---------------------------------------------------------------------------

/// Return all current settings.
#[tauri::command]
pub fn settings_get(db: State<'_, DbState>) -> Result<Settings, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    settings::load(&conn).map_err(|e| {
        log::error!("[settings] failed to load settings: {e}");
        e.to_string()
    })
}

/// Persist a single setting and emit `settings:changed` with the updated set.
///
/// `key` must be one of the DB column names (see `settings::defaults::DEFAULTS`).
/// `value` is always a string; the loader converts it to the appropriate type.
///
/// 必须是 async：同步命令在主线程执行，而开启悬浮球时 `floating::sync` 会调用
/// `WebviewWindowBuilder::build()`，它需要主线程消息循环才能完成窗口创建。
/// 在主线程里阻塞等待主线程 = 死锁（表现为点开关后整个软件卡死）。
#[tauri::command(async)]
pub fn settings_set(
    key: String,
    value: String,
    db: State<'_, DbState>,
    timer: State<'_, TimerController>,
    tray_state: State<'_, Arc<TrayState>>,
    ws_state: State<'_, Arc<WsState>>,
    app: AppHandle,
) -> Result<Settings, String> {
    log::debug!("[settings] set {key}={value}");
    let new_settings = {
        let conn = db.lock().map_err(|e| e.to_string())?;
        settings::save_setting(&conn, &key, &value).map_err(|e| {
            log::error!("[settings] failed to save '{key}': {e}");
            e.to_string()
        })?;
        // When SIT is turned off, cascade-reset the dependent tray settings so
        // the close-to-tray handler cannot hide the window with no icon to
        // restore from.
        if key == "tray_icon_enabled" && value == "false" {
            settings::save_setting(&conn, "min_to_tray", "false").map_err(|e| e.to_string())?;
            settings::save_setting(&conn, "min_to_tray_on_close", "false").map_err(|e| e.to_string())?;
        }
        settings::load(&conn).map_err(|e| {
            log::error!("[settings] failed to reload after save: {e}");
            e.to_string()
        })?
    };

    // Apply verbose_logging change immediately without a restart.
    if key == "verbose_logging" {
        if new_settings.verbose_logging {
            log::set_max_level(LevelFilter::Debug);
            log::info!("Verbose logging enabled — log level set to DEBUG");
        } else {
            log::set_max_level(LevelFilter::Info);
            log::info!("Verbose logging disabled — log level set to INFO");
        }
    }

    // Keep the timer engine in sync when time-related settings change.
    timer.apply_settings(new_settings.clone());
    // 同步共享设置句柄，供强提醒定时线程读取最新配置
    if let Some(state) = app.try_state::<crate::settings::SettingsState>() {
        *state.lock().unwrap() = new_settings.clone();
    }
    // 强提醒相关设置变化后重新评估空闲督促循环：
    // 关掉强提醒要停掉循环，改间隔要按新间隔走，改静默时段要重新判断。
    if key.starts_with("reminder_") || key.starts_with("quiet_") {
        crate::reminder::refresh_idle_loop(&app, &new_settings);
    }
    // 悬浮球：设置变化后立即同步（开关、尺寸、置顶、显示时机）
    if key.starts_with("floating_ball_") {
        let in_background = crate::floating::main_in_background(&app);
        crate::floating::sync(&app, &new_settings, in_background);
    }
    // Broadcast an updated snapshot so the frontend immediately reflects any
    // changed settings (round count, durations, etc.) regardless of timer
    // state.  The timer:reset handler only calls timerState.set(), so emitting
    // while running does not interrupt the countdown; the next timer:tick
    // event will reconcile total_secs from the engine within one second.
    app.emit("timer:reset", &timer.get_snapshot()).ok();

    // Propagate volume and tick-sound changes to the audio engine (optional state).
    if let Some(audio) = app.try_state::<Arc<AudioManager>>() {
        audio.apply_settings(&new_settings);
    }

    // Apply always-on-top window flag immediately when the setting changes,
    // accounting for the current round type so break_always_on_top takes
    // effect without waiting for the next round transition.
    if matches!(key.as_str(), "always_on_top" | "break_always_on_top") {
        if let Some(window) = app.get_webview_window("main") {
            let snap = timer.get_snapshot();
            let is_break = snap.round_type != "work";
            let effective_aot = new_settings.always_on_top
                && !(new_settings.break_always_on_top && is_break);
            let _ = window.set_always_on_top(effective_aot);
        }
    }

    // Sync tray countdown mode when the dial setting changes, then immediately
    // re-render the icon so it matches the dial without waiting for a timer event.
    if key == "dial_countdown" {
        *tray_state.countdown_mode.lock().unwrap() = new_settings.dial_countdown;
        let snap = timer.get_snapshot();
        let progress = if snap.total_secs > 0 {
            snap.elapsed_secs as f32 / snap.total_secs as f32
        } else {
            0.0
        };
        tray::update_icon(&tray_state, &snap.round_type, snap.is_paused, progress);
    }

    // Update tray icon colors when the active theme changes.
    if matches!(key.as_str(), "theme_mode" | "theme_light" | "theme_dark") {
        let data_dir = crate::resolve_data_dir(&app);
        let tray_theme_name = match new_settings.theme_mode.as_str() {
            "dark" => &new_settings.theme_dark,
            _ => &new_settings.theme_light,
        };
        if let Some(theme) = themes::find(&data_dir, tray_theme_name) {
            *tray_state.colors.lock().unwrap() = tray::TrayColors::from_colors_map(&theme.colors);
            let snap = timer.get_snapshot();
            let progress = if snap.total_secs > 0 {
                snap.elapsed_secs as f32 / snap.total_secs as f32
            } else {
                0.0
            };
            tray::update_icon(&tray_state, &snap.round_type, snap.is_paused, progress);
        }
    }

    // Create or destroy the tray when tray_icon_enabled or min_to_tray changes.
    // The tray exists when either flag is true.
    // On Linux, spawn tray creation on a background thread to avoid blocking
    // the main thread on KDE Plasma 6 / Wayland (D-Bus StatusNotifier hang).
    if matches!(key.as_str(), "tray_icon_enabled" | "min_to_tray") {
        if new_settings.tray_icon_enabled || new_settings.min_to_tray {
            #[cfg(target_os = "linux")]
            {
                let app_handle = app.clone();
                let ts = Arc::clone(&tray_state);
                std::thread::spawn(move || {
                    tray::create_tray(&app_handle, &ts);
                });
            }
            #[cfg(not(target_os = "linux"))]
            tray::create_tray(&app, &tray_state);
        } else {
            tray::destroy_tray(&tray_state);
        }
    }

    // Re-register global shortcuts when any shortcut key changes or the enabled flag toggles.
    if matches!(key.as_str(), "shortcut_toggle" | "shortcut_reset" | "shortcut_skip" | "shortcut_restart" | "global_shortcuts_enabled") {
        shortcuts::register_all(&app, &new_settings);
    }

    // Start or stop the WebSocket server when the enabled flag or port changes.
    if matches!(key.as_str(), "websocket_enabled" | "websocket_port") {
        let ws = Arc::clone(&*ws_state);
        let port = new_settings.websocket_port;
        let enabled = new_settings.websocket_enabled;
        let app_clone = app.clone();
        tauri::async_runtime::spawn(async move {
            // Always stop the old server first.
            websocket::stop(&ws).await;
            if enabled {
                websocket::start(port, app_clone, &ws).await;
            }
        });
    }

    app.emit("settings:changed", &new_settings).ok();
    Ok(new_settings)
}

// ---------------------------------------------------------------------------
// CMD-06 — Shortcuts command
// ---------------------------------------------------------------------------

/// Re-register all global shortcuts from the current settings.
/// The frontend can call this after bulk-updating shortcut settings.
#[tauri::command]
pub fn shortcuts_reload(db: State<'_, DbState>, app: AppHandle) -> Result<(), String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let s = settings::load(&conn).map_err(|e| e.to_string())?;
    shortcuts::register_all(&app, &s);
    Ok(())
}

/// Reset all settings to factory defaults and return the resulting settings.
#[tauri::command]
pub fn settings_reset_defaults(
    db: State<'_, DbState>,
    timer: State<'_, TimerController>,
    tray_state: State<'_, Arc<TrayState>>,
    app: AppHandle,
) -> Result<Settings, String> {
    log::info!("[settings] reset to defaults");
    crate::focus::reset_task(&app)?;
    let new_settings = {
        let conn = db.lock().map_err(|e| e.to_string())?;
        // Tempo credentials and uncertain submissions are independent of timer defaults.
        conn.execute("DELETE FROM settings WHERE key NOT IN ('tempo_local_config', 'tempo_submission_journal')", [])
            .map_err(|e| e.to_string())?;
        settings::seed_defaults(&conn).map_err(|e| e.to_string())?;
        settings::load(&conn).map_err(|e| e.to_string())?
    };

    timer.apply_settings(new_settings.clone());
    if let Some(state) = app.try_state::<crate::settings::SettingsState>() {
        *state.lock().unwrap() = new_settings.clone();
    }
    *tray_state.countdown_mode.lock().unwrap() = new_settings.dial_countdown;

    // Broadcast a reset snapshot so the frontend dial and display reflect the
    // restored default durations without requiring the user to manually reset.
    {
        let snap = timer.get_snapshot();
        if !snap.is_running && !snap.is_paused {
            app.emit("timer:reset", &snap).ok();
        }
    }

    // After reset, defaults have tray_icon_enabled=false and min_to_tray=false,
    // so destroy any active tray icon.
    tray::destroy_tray(&tray_state);

    let data_dir = crate::resolve_data_dir(&app);

    // Clear custom alert sounds: delete files from disk and reset in-memory paths.
    if let Some(audio_state) = app.try_state::<Arc<AudioManager>>() {
        let audio_dir = data_dir.join("audio");
        for stem in [audio::STEM_WORK, audio::STEM_SHORT, audio::STEM_LONG] {
            if let Ok(entries) = std::fs::read_dir(&audio_dir) {
                for entry in entries.filter_map(|e| e.ok()) {
                    let p = entry.path();
                    if p.file_stem().and_then(|s| s.to_str()) == Some(stem) {
                        let _ = std::fs::remove_file(&p);
                    }
                }
            }
        }
        audio_state.clear_custom_path("work_alert");
        audio_state.clear_custom_path("short_break_alert");
        audio_state.clear_custom_path("long_break_alert");
        log::info!("[audio] custom sounds cleared on settings reset");
    }

    let tray_theme_name = match new_settings.theme_mode.as_str() {
        "dark" => &new_settings.theme_dark,
        _ => &new_settings.theme_light,
    };
    if let Some(theme) = themes::find(&data_dir, tray_theme_name) {
        *tray_state.colors.lock().unwrap() = tray::TrayColors::from_colors_map(&theme.colors);
    }
    shortcuts::register_all(&app, &new_settings);
    app.emit("settings:changed", &new_settings).ok();
    Ok(new_settings)
}

// ---------------------------------------------------------------------------
// CMD-03 — Theme commands
// ---------------------------------------------------------------------------

/// List all available themes (17 bundled + any user-created ones).
#[tauri::command]
pub fn themes_list(app: AppHandle) -> Result<Vec<Theme>, String> {
    let data_dir = crate::resolve_data_dir(&app);
    Ok(themes::list_all(&data_dir))
}

// ---------------------------------------------------------------------------
// CMD-04 — Sessions commands
// ---------------------------------------------------------------------------

/// Deletes all rows from the `sessions` table (irreversible bulk clear).
/// Emits `sessions:cleared` so any open stats window can refresh immediately.
#[tauri::command]
pub fn sessions_clear(db: State<'_, DbState>, app: AppHandle) -> Result<(), String> {
    log::info!("[sessions] clearing all session history");
    let conn = db.lock().map_err(|e| e.to_string())?;
    let n = conn.execute("DELETE FROM sessions", []).map_err(|e| {
        log::error!("[sessions] failed to clear history: {e}");
        e.to_string()
    })?;
    log::info!("[sessions] cleared {n} rows");
    app.emit("sessions:cleared", ()).ok();
    Ok(())
}

// CMD-05 — Stats commands
// ---------------------------------------------------------------------------

/// Batched stats for Today + This Week tabs (minimises IPC round-trips).
#[tauri::command]
pub fn stats_get_detailed(db: State<'_, DbState>) -> Result<DetailedStats, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let today = queries::get_daily_stats(&conn).map_err(|e| {
        log::error!("[stats] failed to query daily stats: {e}");
        e.to_string()
    })?;
    let week = queries::get_weekly_stats(&conn).map_err(|e| {
        log::error!("[stats] failed to query weekly stats: {e}");
        e.to_string()
    })?;
    let streak = queries::get_streak(&conn).map_err(|e| {
        log::error!("[stats] failed to query streak: {e}");
        e.to_string()
    })?;
    Ok(DetailedStats { today, week, streak })
}

/// Heatmap data + lifetime totals for the All Time tab.
#[tauri::command]
pub fn stats_get_heatmap(db: State<'_, DbState>) -> Result<HeatmapStats, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let entries = queries::get_heatmap_data(&conn).map_err(|e| {
        log::error!("[stats] failed to query heatmap data: {e}");
        e.to_string()
    })?;
    let raw = queries::get_all_time_stats(&conn).map_err(|e| {
        log::error!("[stats] failed to query all-time stats: {e}");
        e.to_string()
    })?;
    let streak = queries::get_streak(&conn).map_err(|e| {
        log::error!("[stats] failed to query streak for heatmap: {e}");
        e.to_string()
    })?;
    Ok(HeatmapStats {
        entries,
        total_rounds: raw.completed_work_sessions as u32,
        total_hours: (raw.total_work_secs / 3600) as u32,
        longest_streak: streak.longest,
    })
}

// ---------------------------------------------------------------------------
// CMD-06 — Reminder commands（番茄结束强提醒）
// ---------------------------------------------------------------------------

/// 当前提醒状态（前端刷新后据此恢复遮罩）。
#[tauri::command(async)]
pub fn reminder_get_state(app: AppHandle) -> ReminderSnapshot {
    reminder::snapshot(&app)
}

/// 收起提醒遮罩（用户点「稍后」），再提醒定时继续有效。
#[tauri::command(async)]
pub fn reminder_dismiss(app: AppHandle) {
    reminder::dismiss(&app);
}

/// 从提醒里直接开始下一个番茄。
#[tauri::command(async)]
pub fn reminder_start_next_work(app: AppHandle) {
    reminder::start_next_work(&app);
}

// ---------------------------------------------------------------------------
// CMD-07 — Floating ball commands（悬浮球）
// ---------------------------------------------------------------------------

/// 悬浮球点击「打开主窗口」。
#[tauri::command]
pub fn floating_ball_focus_main(app: AppHandle) {
    crate::floating::focus_main(&app);
}

/// 悬浮球右键菜单（原生菜单，可超出小窗口边界）。
#[tauri::command]
pub fn floating_ball_context_menu(
    app: AppHandle,
    start: String,
    pause: String,
    reset: String,
    skip: String,
    open: String,
    settings: String,
    stats: String,
    toggle_aot: String,
    hide: String,
    is_running: bool,
    always_on_top: bool,
) -> Result<(), String> {
    crate::floating::show_context_menu(
        &app,
        crate::floating::MenuLabels {
            start,
            pause,
            reset,
            skip,
            open,
            settings,
            stats,
            toggle_aot,
            hide,
        },
        is_running,
        always_on_top,
    )
    .map_err(|e| e.to_string())
}

// ---------------------------------------------------------------------------
// CMD-08 — 腾讯云 COS 云同步
// ---------------------------------------------------------------------------

/// 读取同步配置。AccessKey Secret 只返回是否已设置，不回传明文。
#[tauri::command]
pub fn sync_get_config(db: State<'_, DbState>) -> Result<serde_json::Value, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let get = |k: &str| -> String {
        conn.query_row("SELECT value FROM settings WHERE key = ?1", [k], |r| r.get(0))
            .unwrap_or_default()
    };
    let secret = get("sync_access_key_secret");
    Ok(serde_json::json!({
        "access_key_id": get("sync_access_key_id"),
        "bucket": get("sync_bucket"),
        "endpoint": get("sync_endpoint"),
        "enabled": get("sync_enabled") == "true",
        "interval_mins": get("sync_interval_mins").parse::<u32>().unwrap_or(10),
        "has_secret": !secret.is_empty(),
    }))
}

/// 保存同步配置。`access_key_secret` 为空字符串时保留原有密钥（便于只改其他项）。
///
/// 保存前做两项静态校验，把「注定失败的配置」提前拦下来：
/// - 腾讯云的 SecretId 必须以 `AKID` 开头（阿里云的 `LTAI` 前缀在这里无效）；
/// - 桶名必须带 `-<APPID>` 后缀（纯名字定位不到桶）。
///
/// 只做**提示性**校验：不阻止保存，因为 COS 也可能通过自定义域名访问。
/// 但错误信息要能直接指向要改的字段，避免用户反复试。
#[tauri::command]
pub fn sync_set_config(
    db: State<'_, DbState>,
    access_key_id: String,
    access_key_secret: String,
    bucket: String,
    endpoint: String,
    enabled: bool,
    interval_mins: u32,
) -> Result<(), String> {
    if let Some(msg) = crate::sync::validate_config(&access_key_id, &bucket) {
        return Err(msg);
    }
    let conn = db.lock().map_err(|e| e.to_string())?;
    settings::save_setting(&conn, "sync_access_key_id", &access_key_id)
        .map_err(|e| e.to_string())?;
    if !access_key_secret.is_empty() {
        settings::save_setting(&conn, "sync_access_key_secret", &access_key_secret)
            .map_err(|e| e.to_string())?;
    }
    settings::save_setting(&conn, "sync_bucket", &bucket).map_err(|e| e.to_string())?;
    settings::save_setting(&conn, "sync_endpoint", &endpoint).map_err(|e| e.to_string())?;
    settings::save_setting(&conn, "sync_enabled", if enabled { "true" } else { "false" })
        .map_err(|e| e.to_string())?;
    settings::save_setting(&conn, "sync_interval_mins", &interval_mins.to_string())
        .map_err(|e| e.to_string())?;
    Ok(())
}

fn load_sync_config(db: &DbState) -> Result<crate::sync::SyncConfig, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let get = |k: &str| -> String {
        conn.query_row("SELECT value FROM settings WHERE key = ?1", [k], |r| r.get(0))
            .unwrap_or_default()
    };
    Ok(crate::sync::SyncConfig {
        access_key_id: get("sync_access_key_id"),
        access_key_secret: get("sync_access_key_secret"),
        bucket: get("sync_bucket"),
        endpoint: get("sync_endpoint"),
        enabled: get("sync_enabled") == "true",
        interval_mins: get("sync_interval_mins").parse().unwrap_or(10),
    })
}

/// 双向同步：拉取远端合并到本地，再把并集推回远端。
#[tauri::command]
pub async fn sync_now(db: State<'_, DbState>) -> Result<crate::sync::SyncResult, String> {
    let cfg = load_sync_config(&db)?;
    crate::sync::sync_now(db.inner().clone(), cfg).await
}

/// 只拉取远端。
#[tauri::command]
pub async fn sync_pull(db: State<'_, DbState>) -> Result<crate::sync::SyncResult, String> {
    let cfg = load_sync_config(&db)?;
    crate::sync::pull_only(db.inner().clone(), cfg).await
}

/// 只推送本地。
#[tauri::command]
pub async fn sync_push(db: State<'_, DbState>) -> Result<crate::sync::SyncResult, String> {
    let cfg = load_sync_config(&db)?;
    crate::sync::push_only(db.inner().clone(), cfg).await
}

/// 数据变更后触发同步（由计时器写入路径调用，失败静默）。
pub fn trigger_sync_after_write(db: DbState) {
    let cfg = match load_sync_config(&db) {
        Ok(c) => c,
        Err(_) => return,
    };
    if !cfg.enabled || !cfg.is_configured() {
        return;
    }
    tauri::async_runtime::spawn(async move {
        // 写入后同步同样先判断是否有变化，避免无谓的流量
        match crate::sync::sync_if_changed(db, cfg).await {
            Ok(Some(r)) => log::debug!("[sync] 写入后同步: {}", r.message),
            Ok(None) => {}
            Err(e) => log::warn!("[sync] 写入后同步失败: {e}"),
        }
    });
}

/// 轮询一次：只在数据有变化时才真正同步。
/// 返回下一次轮询的间隔（分钟）；未启用同步时返回 `None`。
pub async fn sync_poll_once(db: DbState) -> Result<Option<u32>, String> {
    let cfg = load_sync_config(&db)?;
    if !cfg.enabled || !cfg.is_configured() {
        return Ok(None);
    }
    let interval = cfg.interval_mins.max(1);
    match crate::sync::sync_if_changed(db, cfg).await {
        Ok(Some(r)) => log::debug!("[sync] 轮询同步: {}", r.message),
        Ok(None) => log::debug!("[sync] 轮询：无变化，跳过"),
        Err(e) => log::warn!("[sync] 轮询失败: {e}"),
    }
    Ok(Some(interval))
}

// ---------------------------------------------------------------------------
// CMD-09 — 静默时段 / 法定工作日
// ---------------------------------------------------------------------------

/// 查询今天是否法定工作日（带缓存）。
#[tauri::command]
pub async fn workday_today(db: State<'_, DbState>) -> Result<serde_json::Value, String> {
    let date = crate::workday::today_string();
    let info = crate::workday::is_workday(&db, &date).await;
    Ok(serde_json::json!({
        "date": date,
        "is_workday": info.is_workday,
        "from_cache": info.from_cache,
    }))
}

/// 设置临时跳过提醒的截止时间。
///
/// `minutes` 为 0 表示取消跳过；上限 24 小时（1440 分钟）。
///
/// 必须同时更新内存中的 `SettingsState`：强提醒的定时线程与 `is_quiet_now()`
/// 读的是这份缓存，只写数据库会导致「已跳过但 10 分钟后照样弹窗」。
#[tauri::command(async)]
pub fn quiet_snooze(
    db: State<'_, DbState>,
    settings_state: State<'_, crate::settings::SettingsState>,
    minutes: u32,
) -> Result<i64, String> {
    let minutes = minutes.min(1440);
    let until = if minutes == 0 {
        0
    } else {
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0)
            + minutes as i64 * 60
    };
    {
        let conn = db.lock().map_err(|e| e.to_string())?;
        settings::save_setting(&conn, "quiet_snooze_until", &until.to_string())
            .map_err(|e| e.to_string())?;
    }
    // 立刻同步到内存缓存，让正在运行的提醒线程读到新值
    settings_state.lock().map_err(|e| {
        log::error!("[reminder] failed to update snooze cache: {e}");
        e.to_string()
    })?.quiet_snooze_until = until;
    log::info!("[reminder] 临时跳过至 {until}（{minutes} 分钟）");
    Ok(until)
}

/// 读取当前跳过状态。
#[tauri::command]
pub fn quiet_snooze_state(db: State<'_, DbState>) -> Result<serde_json::Value, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let until: i64 = settings::get_setting(&conn, "quiet_snooze_until")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);
    Ok(serde_json::json!({
        "until": until,
        "active": until > now,
        "remaining_secs": (until - now).max(0),
    }))
}

// ---------------------------------------------------------------------------
// CMD-05 — Window commands
// ---------------------------------------------------------------------------

/// Show or hide the main window.
#[tauri::command]
pub fn window_set_visibility(visible: bool, app: AppHandle) -> Result<(), String> {
    log::debug!("[window] set visibility={visible}");
    let window = app
        .get_webview_window("main")
        .ok_or_else(|| "main window not found".to_string())?;
    if visible {
        window.show().map_err(|e| e.to_string())?;
        window.set_focus().map_err(|e| e.to_string())?;
    } else {
        window.hide().map_err(|e| e.to_string())?;
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// CMD-07 — Audio commands
// ---------------------------------------------------------------------------

/// Copy a user-selected audio file into the app config dir for the given cue slot.
///
/// `cue` must be one of: `"work_alert"`, `"short_break_alert"`, `"long_break_alert"`.
/// `src_path` is the full path to the file chosen by the user.
///
/// The file is stored with a fixed stem (e.g. `custom_work_alert.mp3`) so that
/// selecting a new file for the same slot automatically replaces the old one —
/// no orphan files accumulate.
///
/// Returns the original filename for display in the UI.
#[tauri::command]
pub fn audio_set_custom(
    cue: String,
    src_path: String,
    db: State<'_, DbState>,
    app: AppHandle,
) -> Result<String, String> {
    let audio_state = app
        .try_state::<Arc<AudioManager>>()
        .ok_or_else(|| "audio engine is not available".to_string())?;

    let stem = cue_to_stem(&cue)?;

    let audio_dir = crate::resolve_data_dir(&app).join("audio");
    std::fs::create_dir_all(&audio_dir).map_err(|e| e.to_string())?;

    let src = std::path::Path::new(&src_path);
    let ext = src
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("mp3");

    // Remove any existing custom file for this slot (preserves zero orphans).
    if let Ok(entries) = std::fs::read_dir(&audio_dir) {
        for entry in entries.filter_map(|e| e.ok()) {
            let p = entry.path();
            if p.file_stem().and_then(|s| s.to_str()) == Some(stem) {
                let _ = std::fs::remove_file(&p);
            }
        }
    }

    let dest = audio_dir.join(format!("{stem}.{ext}"));
    std::fs::copy(src, &dest).map_err(|e| e.to_string())?;

    // Verify the copied file is decodable before committing. If it fails,
    // clean up the orphan and sync in-memory state to default (the old file
    // was already deleted above).
    if let Err(e) = audio::probe_audio_file(&dest) {
        let _ = std::fs::remove_file(&dest);
        audio_state.clear_custom_path(&cue);
        return Err(e);
    }

    audio_state.set_custom_path(&cue, dest);

    let display_name = src
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("custom")
        .to_string();

    // Persist the original filename so it survives restarts.
    let name_key = cue_to_name_key(&cue)?;
    let conn = db.lock().map_err(|e| e.to_string())?;
    settings::save_setting(&conn, name_key, &display_name).map_err(|e| e.to_string())?;

    log::info!("[audio] custom sound set cue={cue} file={display_name}");
    Ok(display_name)
}

/// Restore the built-in sound for the given cue slot by deleting the custom file.
#[tauri::command]
pub fn audio_clear_custom(
    cue: String,
    db: State<'_, DbState>,
    app: AppHandle,
) -> Result<(), String> {
    let audio_state = app
        .try_state::<Arc<AudioManager>>()
        .ok_or_else(|| "audio engine is not available".to_string())?;

    let stem = cue_to_stem(&cue)?;

    let audio_dir = crate::resolve_data_dir(&app).join("audio");

    if let Ok(entries) = std::fs::read_dir(&audio_dir) {
        for entry in entries.filter_map(|e| e.ok()) {
            let p = entry.path();
            if p.file_stem().and_then(|s| s.to_str()) == Some(stem) {
                std::fs::remove_file(&p).map_err(|e| e.to_string())?;
            }
        }
    }

    audio_state.clear_custom_path(&cue);

    // Remove the persisted display name.
    let name_key = cue_to_name_key(&cue)?;
    let conn = db.lock().map_err(|e| e.to_string())?;
    conn.execute("DELETE FROM settings WHERE key = ?1", rusqlite::params![name_key])
        .map_err(|e| e.to_string())?;

    log::info!("[audio] custom sound cleared cue={cue}");
    Ok(())
}

/// Return the display names of any currently configured custom audio files.
/// Fields are `null` when the built-in sound is in use for that slot.
#[tauri::command]
pub fn audio_get_custom_info(
    db: State<'_, DbState>,
    app: AppHandle,
) -> Result<audio::CustomAudioInfo, String> {
    let audio_state = app
        .try_state::<Arc<AudioManager>>()
        .ok_or_else(|| "audio engine is not available".to_string())?;

    // Start from the AudioManager's paths (determines which slots are active).
    let mut info = audio_state.get_custom_info();

    // Override each active slot's name with the persisted original filename.
    let conn = db.lock().map_err(|e| e.to_string())?;
    let override_name = |stored: &Option<String>, key: &str| -> Option<String> {
        stored.as_ref()?; // slot not active — leave as None
        settings::get_setting(&conn, key).or_else(|| stored.clone())
    };
    info.work_alert = override_name(&info.work_alert, "custom_work_alert_name");
    info.short_break_alert = override_name(&info.short_break_alert, "custom_short_break_alert_name");
    info.long_break_alert = override_name(&info.long_break_alert, "custom_long_break_alert_name");

    Ok(info)
}

// ---------------------------------------------------------------------------
// CMD-08 — Notification command
// ---------------------------------------------------------------------------

/// Show a desktop notification with the given title and body.
///
/// String construction (including translation) is the caller's (frontend's)
/// responsibility. This command is a thin platform-dispatch wrapper.
#[tauri::command]
pub fn notification_show(title: String, body: String, app: AppHandle) {
    notifications::show(&app, &title, &body);
}

// ---------------------------------------------------------------------------
// CMD-09 — Diagnostic log commands
// ---------------------------------------------------------------------------

/// Open the application log directory in the OS file manager.
#[tauri::command]
pub fn open_log_dir(app: AppHandle) {
    match app.path().app_log_dir() {
        Ok(log_dir) => {
            if let Err(e) = tauri_plugin_opener::open_path(&log_dir, None::<&str>) {
                log::warn!("[log] failed to open log dir {}: {e}", log_dir.display());
            }
        }
        Err(e) => log::warn!("[log] failed to resolve log dir: {e}"),
    }
}

/// Return the compile-time build version string.
#[tauri::command]
pub fn app_version() -> &'static str {
    env!("APP_BUILD_VERSION")
}

/// 检测遗留的其他 Pomotroid 安装。
///
/// 用户从旧版本（perMachine 装到 `C:\Program Files\Pomotroid`）升级到新的
/// perUser 安装后，旧目录和被 HKLM 登记的卸载项都还在，桌面快捷方式也可能
/// 仍指向旧 exe —— 表现是「点图标打开的还是旧版本，配置怎么改都不生效」。
///
/// installer 以 `currentUser`（无 UAC）权限运行，删不掉 `C:\Program Files`，
/// 所以这里把检测结果暴露给前端，由用户在需要时点一下「以管理员身份清理」。
///
/// 返回 `None` 表示干净。
#[tauri::command]
pub fn stale_install_path() -> Option<String> {
    #[cfg(target_os = "windows")]
    {
        let current = std::env::current_exe().ok().and_then(|p| {
            p.parent().map(|d| d.to_string_lossy().to_lowercase())
        });

        for var in ["ProgramW6432", "ProgramFiles", "ProgramFiles(x86)"] {
            let Ok(base) = std::env::var(var) else {
                continue;
            };
            let dir = std::path::Path::new(&base).join("Pomotroid");
            if !dir.join("pomotroid.exe").is_file() {
                continue;
            }
            // 自己就装在这里（例如用户手动装到 Program Files）则不算遗留
            let normalized = dir.to_string_lossy().to_lowercase();
            if current.as_deref() == Some(normalized.as_str()) {
                continue;
            }
            return Some(dir.to_string_lossy().to_string());
        }
        None
    }
    #[cfg(not(target_os = "windows"))]
    {
        None
    }
}

/// 以管理员身份清理遗留安装：删除程序目录、桌面快捷方式和 HKLM 卸载项。
///
/// 通过 `powershell Start-Process -Verb RunAs` 触发 UAC。用户拒绝时返回
/// `Ok(())` —— 这不是错误，只是「这次不清理」。
#[tauri::command]
pub fn remove_stale_install(path: String) -> Result<(), String> {
    #[cfg(target_os = "windows")]
    {
        // 只允许删除形如 <ProgramFiles>\Pomotroid 的目录，避免被任意路径利用。
        let lower = path.to_lowercase();
        if !lower.ends_with("\\pomotroid") {
            return Err("路径不像 Pomotroid 安装目录，已拒绝".into());
        }
        let mut allowed = false;
        for var in ["ProgramW6432", "ProgramFiles", "ProgramFiles(x86)"] {
            if let Ok(base) = std::env::var(var) {
                let candidate = std::path::Path::new(&base)
                    .join("Pomotroid")
                    .to_string_lossy()
                    .to_lowercase();
                if candidate == lower {
                    allowed = true;
                    break;
                }
            }
        }
        if !allowed {
            return Err("路径不在 Program Files 下，已拒绝".into());
        }

        let script = format!(
            "Remove-Item -LiteralPath '{}' -Recurse -Force -EA SilentlyContinue; \
             Remove-Item -LiteralPath \"$env:PUBLIC\\\\Desktop\\\\Pomotroid.lnk\" -Force -EA SilentlyContinue; \
             Remove-Item -LiteralPath 'HKLM:\\\\Software\\\\Microsoft\\\\Windows\\\\CurrentVersion\\\\Uninstall\\\\Pomotroid' -Recurse -Force -EA SilentlyContinue",
            path.replace('\'', "''")
        );
        // 把脚本写成临时文件，避免多层引号转义在 PowerShell 5.1 上解析失败。
        let script_path = std::env::temp_dir().join("pomotroid-cleanup.ps1");
        std::fs::write(&script_path, &script)
            .map_err(|e| format!("无法写临时脚本: {e}"))?;

        log::info!("[app] removing stale install at {path}");
        // `-Verb RunAs` 触发 UAC。用户拒绝时 Start-Process 会抛错并返回非 0，
        // 这属于正常取消，不当成失败。
        let status = std::process::Command::new("powershell")
            .args([
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                &format!(
                    "Start-Process -FilePath powershell -Verb RunAs -Wait \
                     -ArgumentList '-NoProfile','-ExecutionPolicy','Bypass','-File','{}'",
                    script_path.display()
                ),
            ])
            .status()
            .map_err(|e| format!("无法启动清理进程: {e}"))?;
        let _ = std::fs::remove_file(&script_path);
        log::info!("[app] cleanup launcher exit: {status}");
        Ok(())
    }
    #[cfg(not(target_os = "windows"))]
    {
        let _ = path;
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// CMD-10 — Platform commands
// ---------------------------------------------------------------------------

/// Returns whether the app has macOS Accessibility permission.
/// On macOS, calls AXIsProcessTrusted() from the ApplicationServices framework.
/// On all other platforms, always returns true.
#[tauri::command]
pub fn accessibility_trusted() -> bool {
    #[cfg(target_os = "macos")]
    {
        #[link(name = "ApplicationServices", kind = "framework")]
        extern "C" {
            fn AXIsProcessTrusted() -> bool;
        }
        unsafe { AXIsProcessTrusted() }
    }
    #[cfg(not(target_os = "macos"))]
    {
        true
    }
}

/// Returns whether the system tray is supported on this platform/install.
/// On Linux, probes for libayatana-appindicator3 / libappindicator3 at runtime.
/// On macOS and Windows, always returns true.
#[tauri::command]
pub fn tray_supported() -> bool {
    #[cfg(target_os = "linux")]
    {
        tray::appindicator_available()
    }
    #[cfg(not(target_os = "linux"))]
    {
        true
    }
}

/// Return the application log directory path as a string.
#[tauri::command]
pub fn get_log_dir(app: AppHandle) -> Result<String, String> {
    app.path()
        .app_log_dir()
        .map(|p| p.to_string_lossy().into_owned())
        .map_err(|e| {
            log::warn!("[log] failed to resolve log dir: {e}");
            e.to_string()
        })
}

// ---------------------------------------------------------------------------
// CMD-11 — Updater commands
// ---------------------------------------------------------------------------

/// Information about an available update returned to the frontend.
#[derive(serde::Serialize)]
pub struct UpdateInfo {
    pub version: String,
    pub body: Option<String>,
    pub date: Option<String>,
}

/// Check whether a newer version is available.
/// Returns `Some(UpdateInfo)` when an update is available, or `None` when
/// the running version is already the latest.
/// Errors (e.g. network failure) are surfaced as a string so the frontend
/// can display a non-blocking message.
#[tauri::command]
pub async fn check_update(app: AppHandle) -> Result<Option<UpdateInfo>, String> {
    use tauri_plugin_updater::UpdaterExt;
    log::info!("[updater] checking for updates");
    let updater = app.updater().map_err(|e| {
        log::error!("[updater] failed to build updater: {e}");
        e.to_string()
    })?;
    match updater.check().await {
        Ok(Some(update)) => {
            log::info!("[updater] update available: v{}", update.version);
            Ok(Some(UpdateInfo {
                version: update.version.clone(),
                body: update.body.clone(),
                date: update.date.map(|d| d.to_string()),
            }))
        }
        Ok(None) => {
            log::info!("[updater] already up to date");
            Ok(None)
        }
        Err(e) => {
            log::warn!("[updater] update check failed: {e}");
            Err(e.to_string())
        }
    }
}

/// Download, verify, and install the pending update, then relaunch immediately.
/// Should only be called after `check_update` has returned `Some(UpdateInfo)`.
#[tauri::command]
pub async fn install_update(app: AppHandle) -> Result<(), String> {
    use tauri_plugin_updater::UpdaterExt;
    log::info!("[updater] install requested — checking for update");
    let updater = app.updater().map_err(|e| {
        log::error!("[updater] failed to build updater: {e}");
        e.to_string()
    })?;
    let update = updater
        .check()
        .await
        .map_err(|e| {
            log::error!("[updater] update check failed during install: {e}");
            e.to_string()
        })?
        .ok_or_else(|| {
            log::warn!("[updater] install_update called but no update is available");
            "No update available".to_string()
        })?;
    log::info!("[updater] downloading and installing v{}", update.version);
    update
        .download_and_install(|_, _| {}, || {})
        .await
        .map_err(|e| {
            log::error!("[updater] download/install failed: {e}");
            e.to_string()
        })?;
    log::info!("[updater] install complete — relaunching");
    app.restart();
}

fn cue_to_stem(cue: &str) -> Result<&'static str, String> {
    match cue {
        "work_alert" => Ok(audio::STEM_WORK),
        "short_break_alert" => Ok(audio::STEM_SHORT),
        "long_break_alert" => Ok(audio::STEM_LONG),
        _ => Err(format!("unknown audio cue: '{cue}'")),
    }
}

fn cue_to_name_key(cue: &str) -> Result<&'static str, String> {
    match cue {
        "work_alert" => Ok("custom_work_alert_name"),
        "short_break_alert" => Ok("custom_short_break_alert_name"),
        "long_break_alert" => Ok("custom_long_break_alert_name"),
        _ => Err(format!("unknown audio cue: '{cue}'")),
    }
}

// ---------------------------------------------------------------------------
// Stats payload types
// ---------------------------------------------------------------------------

/// Batched payload for Today + This Week tabs.
#[derive(serde::Serialize)]
pub struct DetailedStats {
    pub today: queries::DailyStats,
    pub week: Vec<queries::DayStat>,
    pub streak: queries::StreakInfo,
}

/// Payload for the All Time tab.
#[derive(serde::Serialize)]
pub struct HeatmapStats {
    pub entries: Vec<queries::HeatmapEntry>,
    pub total_rounds: u32,
    pub total_hours: u32,
    pub longest_streak: u32,
}

/// 任意日期区间的统计（日/周/月/年视图共用）。
#[tauri::command]
pub fn stats_get_range(
    db: State<'_, DbState>,
    start: String,
    end: String,
) -> Result<queries::RangeStats, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    queries::get_range_stats(&conn, &start, &end).map_err(|e| {
        log::error!("[stats] failed to query range stats {start}..{end}: {e}");
        e.to_string()
    })
}

#[cfg(test)]
mod tests {
    use rusqlite::Connection;
    use crate::db::migrations;

    fn setup() -> Connection {
        let conn = Connection::open_in_memory().unwrap();
        migrations::run(&conn).unwrap();
        conn
    }

    fn seed_sessions(conn: &Connection) {
        conn.execute_batch("
            INSERT INTO sessions (started_at, ended_at, round_type, duration_secs, completed)
            VALUES (1000, 1060, 'work', 60, 1),
                   (2000, 2300, 'short-break', 300, 1);
        ").unwrap();
    }

    #[test]
    fn sessions_clear_removes_all_rows() {
        let conn = setup();
        seed_sessions(&conn);
        let before: i64 = conn.query_row("SELECT COUNT(*) FROM sessions", [], |r| r.get(0)).unwrap();
        assert_eq!(before, 2);

        let n = conn.execute("DELETE FROM sessions", []).unwrap();
        assert_eq!(n, 2);

        let after: i64 = conn.query_row("SELECT COUNT(*) FROM sessions", [], |r| r.get(0)).unwrap();
        assert_eq!(after, 0);
    }

    #[test]
    fn sessions_clear_on_empty_table_returns_zero() {
        let conn = setup();
        let n = conn.execute("DELETE FROM sessions", []).unwrap();
        assert_eq!(n, 0);
    }
}

