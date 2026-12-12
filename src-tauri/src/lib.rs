pub mod audio;
pub mod commands;
pub mod db;
pub mod floating;
pub mod focus;
pub mod lifecycle;
pub mod notifications;
pub mod reminder;
pub mod settings;
pub mod shortcuts;
pub mod sync;
pub mod themes;
pub mod workday;
pub mod timer;
pub mod tempo;
pub mod tray;
pub mod websocket;

use std::sync::Arc;

use log::LevelFilter;
use tauri::Manager;
use tauri_plugin_log::{Builder as LogBuilder, RotationStrategy, Target, TargetKind};

use commands::{
    accessibility_trusted,
    tray_supported,
    app_version,
    check_update,
    install_update,
    stale_install_path,
    remove_stale_install,
    audio_clear_custom, audio_get_custom_info, audio_set_custom,
    get_log_dir, open_log_dir,
    notification_show,
    floating_ball_focus_main,
    floating_ball_context_menu,
    reminder_dismiss, reminder_get_state, reminder_start_next_work,
    settings_get, settings_reset_defaults, settings_set,
    shortcuts_reload,
    sessions_clear,
    stats_get_detailed, stats_get_heatmap, stats_get_range,
    sync_get_config, sync_set_config, sync_now, sync_pull, sync_push,
    quiet_snooze, quiet_snooze_state, workday_today,
    themes_list,
    timer_get_state, timer_reset, timer_restart_round, timer_skip, timer_toggle,
    window_set_visibility,
};

/// 解析数据目录。
///
/// 默认用 Tauri 的 `app_data_dir`（`%APPDATA%\com.splode.pomotroid`），
/// 但该目录会被 NSIS 卸载器在「卸载后安装」流程里删除，导致升级丢数据。
///
/// 因此改用**独立目录** `%APPDATA%\Pomotroid`（不含 bundle id），
/// 卸载器只清理 `%APPDATA%\com.splode.pomotroid`，不会碰这里。
/// 首次启动时若旧目录有数据则自动迁移过来。
///
/// 所有需要读写用户数据（数据库、主题、自定义音效）的地方都必须走这里，
/// 否则会「数据库在 A 目录、主题在 B 目录」，卸载重装后主题丢失。
pub fn resolve_data_dir(app: &tauri::AppHandle) -> std::path::PathBuf {
    let legacy = app.path().app_data_dir().ok();

    // 新目录：%APPDATA%\Pomotroid
    let new_dir = legacy
        .as_ref()
        .and_then(|p| p.parent().map(|parent| parent.join("Pomotroid")))
        .unwrap_or_else(|| std::path::PathBuf::from("Pomotroid"));

    if let Err(e) = std::fs::create_dir_all(&new_dir) {
        log::error!("[app] failed to create data dir {}: {e}", new_dir.display());
        // 退回到旧目录，至少能跑起来
        return legacy.unwrap_or(new_dir);
    }

    // 一次性迁移：新目录还没有数据库，但旧目录有 → 复制过来
    if let Some(old) = legacy {
        let new_db = new_dir.join("pomotroid.db");
        let old_db = old.join("pomotroid.db");
        if !new_db.exists() && old_db.exists() {
            log::info!(
                "[app] migrating data from {} to {}",
                old.display(),
                new_dir.display()
            );
            if let Err(e) = copy_dir_contents(&old, &new_dir) {
                log::error!("[app] data migration failed: {e}");
            }
        } else {
            // 早期版本只迁移了数据库，主题和自定义音效仍留在旧目录。
            // 旧目录会被卸载器删除，因此这里补一次子目录迁移。
            // 不覆盖新目录里已有的文件：用户可能已经在新目录里改过。
            for sub in ["themes", "audio"] {
                let src = old.join(sub);
                let dst = new_dir.join(sub);
                if src.is_dir() && !dst.exists() {
                    log::info!("[app] migrating {} to {}", src.display(), dst.display());
                    if let Err(e) = copy_dir_contents(&src, &dst) {
                        log::error!("[app] failed to migrate {sub}: {e}");
                    }
                }
            }
        }
    }

    new_dir
}

/// 递归复制目录内容（不删除源目录，便于回滚）。
fn copy_dir_contents(
    from: &std::path::Path,
    to: &std::path::Path,
) -> std::io::Result<()> {
    for entry in std::fs::read_dir(from)? {
        let entry = entry?;
        let src = entry.path();
        let dst = to.join(entry.file_name());
        if src.is_dir() {
            std::fs::create_dir_all(&dst)?;
            copy_dir_contents(&src, &dst)?;
        } else {
            std::fs::copy(&src, &dst)?;
        }
    }
    Ok(())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(
            LogBuilder::new()
                .targets([Target::new(TargetKind::LogDir { file_name: None })])
                .max_file_size(5 * 1024 * 1024)
                .rotation_strategy(RotationStrategy::KeepOne)
                .level(LevelFilter::Debug)
                .build(),
        )
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_global_shortcut::Builder::new().build())
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        .setup(|app| {
            // Capture Rust panics to the log file before the process terminates.
            std::panic::set_hook(Box::new(|info| {
                log::error!("PANIC: {info}\n{}", std::backtrace::Backtrace::force_capture());
                log::logger().flush();
            }));

            let app_data_dir = resolve_data_dir(app.handle());

            std::fs::create_dir_all(&app_data_dir)
                .expect("failed to create app data directory");

            // --- Database ---
            let db = match db::open(&app_data_dir) {
                Ok(d) => {
                    log::info!(
                        "[app] version={} sha={}",
                        env!("APP_BUILD_VERSION"),
                        env!("APP_BUILD_SHA")
                    );
                    log::info!(
                        "Pomotroid v{} — data dir: {}",
                        env!("CARGO_PKG_VERSION"),
                        app_data_dir.display()
                    );
                    log::info!("Database opened successfully");
                    let launch = lifecycle::launch_info();
                    log::info!(
                        "[app] pid={} parent={:?} kill_on_close_job={} relaunched={}",
                        std::process::id(),
                        launch.parent,
                        launch.kill_on_close_job,
                        launch.relaunched
                    );
                    if let Some(previous) = lifecycle::begin_run(&app_data_dir) {
                        log::warn!(
                            "[app] previous run did not exit cleanly ({previous}); \
                             it was killed externally, crashed natively, or the system shut down"
                        );
                    }
                    d
                }
                Err(e) => {
                    log::error!("Failed to open database: {e}");
                    panic!("failed to open database: {e}");
                }
            };
            {
                let conn = db.lock().unwrap();
                settings::seed_defaults(&conn).expect("failed to seed default settings");
            }
            app.manage(db.clone());
            app.manage({
                let conn = db.lock().unwrap();
                focus::FocusTaskState::load(&conn)?
            });

            // --- Tray state (always created; icon populated only when min_to_tray is on) ---
            let tray_state = tray::TrayState::new();
            app.manage(Arc::clone(&tray_state));

            // --- Load settings once (used by Timer, Audio, etc.) ---
            let initial_settings = {
                let conn = db.lock().unwrap();
                settings::load(&conn).expect("failed to load settings")
            };
            // 共享设置句柄：Timer / Reminder / 命令层共用同一份内存副本
            let settings_state: settings::SettingsState =
                Arc::new(std::sync::Mutex::new(initial_settings.clone()));
            app.manage(Arc::clone(&settings_state));

            // Apply the persisted log level before any further setup.
            if initial_settings.verbose_logging {
                log::set_max_level(LevelFilter::Debug);
                log::info!("Verbose logging enabled — log level set to DEBUG");
            } else {
                log::set_max_level(LevelFilter::Info);
            }

            // Sync tray state from saved settings.
            *tray_state.countdown_mode.lock().unwrap() = initial_settings.dial_countdown;
            let tray_theme_name = match initial_settings.theme_mode.as_str() {
                "dark" => &initial_settings.theme_dark,
                _ => &initial_settings.theme_light,
            };
            if let Some(theme) = themes::find(&app_data_dir, tray_theme_name) {
                *tray_state.colors.lock().unwrap() = tray::TrayColors::from_colors_map(&theme.colors);
            }

            // --- Audio engine (optional — graceful if no audio device) ---
            if let Some(audio) = audio::AudioManager::new(&initial_settings) {
                // Restore any previously saved custom audio files.
                let audio_dir = app_data_dir.join("audio");
                if audio_dir.exists() {
                    let custom = audio::find_custom_files(&audio_dir);
                    *audio.custom_paths.lock().unwrap() = custom;
                }
                app.manage(audio);
            }

            // --- Timer controller (needs settings + AppHandle + TrayState + DB) ---
            // 强提醒状态需先于计时线程注册，避免首个事件读不到
            app.manage(reminder::ReminderState::new());

            let timer = timer::TimerController::new(
                app.handle().clone(),
                initial_settings.clone(),
                Arc::clone(&tray_state),
                db.clone(),
            );
            app.manage(timer);

            // Create initial tray icon if tray_icon_enabled is on, or if an
            // existing user has min_to_tray enabled (backwards compatibility).
            //
            // On Linux, TrayIconBuilder::build() can block the main thread
            // indefinitely on KDE Plasma 6 / Wayland while waiting for the
            // StatusNotifierWatcher D-Bus service to respond.  Spawning on a
            // background thread lets setup() return so the event loop starts
            // and the window can appear while the tray registers asynchronously.
            if initial_settings.tray_icon_enabled || initial_settings.min_to_tray {
                #[cfg(target_os = "linux")]
                {
                    let app_handle = app.handle().clone();
                    let ts = Arc::clone(&tray_state);
                    std::thread::spawn(move || {
                        tray::create_tray(&app_handle, &ts);
                    });
                }
                #[cfg(not(target_os = "linux"))]
                tray::create_tray(app.handle(), &tray_state);
            }

            // --- Theme hot-reload watcher ---
            // The watcher must stay alive for the duration of the app.
            // Wrap in a Mutex so it satisfies Send + Sync for Tauri manage.
            if let Some(watcher) = themes::watcher::spawn_watcher(
                app_data_dir.clone(),
                app.handle().clone(),
            ) {
                app.manage(std::sync::Mutex::new(watcher));
            }

            // --- Global shortcuts ---
            shortcuts::register_all(app.handle(), &initial_settings);

            // --- WebSocket server (opt-in) ---
            let ws_state = websocket::WsState::new();
            app.manage(Arc::clone(&ws_state));

            if initial_settings.websocket_enabled {
                let port = initial_settings.websocket_port;
                let app_clone = app.handle().clone();
                tauri::async_runtime::spawn(async move {
                    websocket::start(port, app_clone, &ws_state).await;
                });
            }

            // --- 法定工作日预取：填充缓存，供提醒线程同步读取 ---
            {
                let app_handle = app.handle().clone();
                tauri::async_runtime::spawn(async move {
                    let state = app_handle.state::<crate::db::DbState>();
                    let db = state.inner().clone();
                    let today = crate::workday::today_string();
                    let info = crate::workday::is_workday(&db, &today).await;
                    log::info!(
                        "[workday] {today} 法定工作日={} (缓存={})",
                        info.is_workday,
                        info.from_cache
                    );
                    crate::workday::prune_cache(&db);
                });
            }

            // --- 空闲督促：启动即进入提醒循环 ---
            //
            // 用户诉求：只要没在计时、也不在静默时段，就应该被定期督促开始工作，
            // 而不是必须等一个番茄自然结束才进入循环。否则刚启动软件时永远
            // 收不到提醒，用户就一直拖着不开始。
            //
            // 延迟几秒再启动，让工作日缓存先填好（静默时段判断依赖它）。
            {
                let app_handle = app.handle().clone();
                let settings = initial_settings.clone();
                std::thread::spawn(move || {
                    std::thread::sleep(std::time::Duration::from_secs(5));
                    crate::reminder::refresh_idle_loop(&app_handle, &settings);
                });
            }

            // --- 云同步：启动时同步一次 + 定时轮询拉取其他设备的数据 ---
            {
                let app_handle = app.handle().clone();
                tauri::async_runtime::spawn(async move {
                    // 启动后稍等，避免和窗口初始化抢资源
                    tokio::time::sleep(std::time::Duration::from_secs(3)).await;
                    loop {
                        let interval = {
                            let state = app_handle.state::<crate::db::DbState>();
                            match commands::sync_poll_once(state.inner().clone()).await {
                                Ok(Some(mins)) => mins,
                                Ok(None) => 10,
                                Err(e) => {
                                    log::debug!("[sync] 轮询跳过: {e}");
                                    10
                                }
                            }
                        };
                        tokio::time::sleep(std::time::Duration::from_secs(
                            (interval.max(1) as u64) * 60,
                        ))
                        .await;
                    }
                });
            }

            // --- Window event handlers ---
            let main_window = app
                .get_webview_window("main")
                .expect("main window not found");

            // The config sets decorations:true so macOS renders the window correctly
            // (decorations:false prevents event processing on macOS). On every other
            // platform, restore the decorations-free window immediately; the window is
            // still hidden at this point so there is no visible flash.
            #[cfg(not(target_os = "macos"))]
            let _ = main_window.set_decorations(false);

            // Enable macOS window tiling/arrangement.
            //
            // Two things are required for the full native experience:
            //
            // 1. NSWindowCollectionBehaviorManaged on the NSWindow — enables the
            //    tiling popup on the green traffic-light button AND tells macOS
            //    this window participates in Spaces / tiling.
            //
            // 2. NSApplication.setWindowsMenu: — registers the "Window" menu from
            //    the menu bar as the official windows menu. macOS then dynamically
            //    injects the standard window-management items (Fill, Center,
            //    Move & Resize with Halves/Quarters/Arrange, Full Screen Tile,
            //    Bring All to Front, etc.) when the menu is opened. Tauri may or
            //    may not wire this up, so we do it explicitly here.
            #[cfg(target_os = "macos")]
            {
                use objc2::msg_send;
                use objc2::runtime::{AnyClass, AnyObject};
                use raw_window_handle::{HasWindowHandle, RawWindowHandle};

                if let Ok(handle) = main_window.window_handle() {
                    if let RawWindowHandle::AppKit(h) = handle.as_raw() {
                        let ns_view = h.ns_view.as_ptr() as *mut AnyObject;
                        // SAFETY: ns_view is a valid NSView* supplied by Tauri/WRY.
                        let ns_window: *mut AnyObject =
                            unsafe { msg_send![ns_view, window] };

                        // NSWindowCollectionBehaviorManaged        = 1 << 2  (tiling)
                        // NSWindowCollectionBehaviorFullScreenPrimary = 1 << 10 (full-screen)
                        let behavior: u64 = (1 << 2) | (1 << 10);
                        unsafe {
                            let _: () = msg_send![ns_window, setCollectionBehavior: behavior];
                        }

                        // Walk the main menu bar looking for the "Window" menu and
                        // register it with NSApplication. This causes macOS to
                        // auto-populate it with all standard window-management items.
                        unsafe {
                            let ns_app_class = AnyClass::get(
                                std::ffi::CStr::from_bytes_with_nul_unchecked(b"NSApplication\0"),
                            );
                            if let Some(cls) = ns_app_class {
                                let ns_app: *mut AnyObject =
                                    msg_send![cls, sharedApplication];
                                let main_menu: *mut AnyObject =
                                    msg_send![ns_app, mainMenu];
                                if !main_menu.is_null() {
                                    let count: isize =
                                        msg_send![main_menu, numberOfItems];
                                    for i in 0..count {
                                        let item: *mut AnyObject =
                                            msg_send![main_menu, itemAtIndex: i];
                                        let submenu: *mut AnyObject =
                                            msg_send![item, submenu];
                                        if submenu.is_null() {
                                            continue;
                                        }
                                        let title: *mut AnyObject =
                                            msg_send![item, title];
                                        let utf8: *const std::ffi::c_char =
                                            msg_send![title, UTF8String];
                                        if utf8.is_null() {
                                            continue;
                                        }
                                        let s = std::ffi::CStr::from_ptr(utf8)
                                            .to_str()
                                            .unwrap_or("");
                                        if s == "Window" {
                                            let _: () = msg_send![
                                                ns_app,
                                                setWindowsMenu: submenu
                                            ];
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Apply always-on-top from saved settings on startup.
            if initial_settings.always_on_top {
                let _ = main_window.set_always_on_top(true);
            }

            // Restore saved window position/size if all four values are present and
            // the saved rectangle still intersects at least one connected monitor.
            if let (Some(wx), Some(wy), Some(ww), Some(wh)) = (
                initial_settings.window_x,
                initial_settings.window_y,
                initial_settings.window_width,
                initial_settings.window_height,
            ) {
                let on_screen = app
                    .available_monitors()
                    .unwrap_or_default()
                    .into_iter()
                    .any(|m| {
                        let mp = m.position();
                        let ms = m.size();
                        let mx0 = mp.x as i64;
                        let my0 = mp.y as i64;
                        let mx1 = mx0 + ms.width as i64;
                        let my1 = my0 + ms.height as i64;
                        let wx0 = wx as i64;
                        let wy0 = wy as i64;
                        let wx1 = wx0 + ww as i64;
                        let wy1 = wy0 + wh as i64;
                        wx0 < mx1 && wx1 > mx0 && wy0 < my1 && wy1 > my0
                    });
                if on_screen {
                    let _ = main_window.set_position(tauri::PhysicalPosition::new(wx, wy));
                    let _ = main_window.set_size(tauri::PhysicalSize::new(ww, wh));
                }
            }

            // Persist window position/size on move and resize, and close child windows
            // when the main window is truly closed (not hidden to tray).
            let settings_for_close = Arc::clone(&settings_state);
            let win_for_close = main_window.clone();
            let app_for_close = app.handle().clone();
            let db_for_pos = db.clone();
            let win_for_pos = main_window.clone();
            main_window.on_window_event(move |event| {
                match event {
                    tauri::WindowEvent::CloseRequested { api, .. } => {
                        let hide = match settings_for_close.lock() {
                            Ok(settings) => settings.min_to_tray_on_close,
                            Err(e) => {
                                api.prevent_close();
                                log::error!("[window] cannot read close policy; close prevented: {e}");
                                return;
                            }
                        };
                        log::info!("[window] main close requested: hide_to_tray={hide}");
                        if hide {
                            api.prevent_close();
                            let _ = win_for_close.hide();
                            // 主窗口隐藏到托盘：按「已在后台」同步悬浮球（若启用）
                            crate::floating::sync_from_state(&app_for_close, Some(true));
                        } else {
                            // Main window is truly closing — close child windows if open.
                            for label in ["settings", "stats", "floating"] {
                                if let Some(win) = app_for_close.get_webview_window(label) {
                                    let _ = win.close();
                                }
                            }
                        }
                    }
                    tauri::WindowEvent::Destroyed => {
                        log::warn!("[window] main destroyed");
                        log::logger().flush();
                    }
                    tauri::WindowEvent::Moved(pos) => {
                        if let Ok(conn) = db_for_pos.lock() {
                            let _ = settings::save_setting(&conn, "window_x", &pos.x.to_string());
                            let _ = settings::save_setting(&conn, "window_y", &pos.y.to_string());
                        }
                    }
                    tauri::WindowEvent::Focused(focused) => {
                        // 主窗口失焦/聚焦时同步悬浮球显隐（"background" 模式）。
                        // 仅在主窗口可见时处理：启动阶段窗口尚未 show，
                        // 或已隐藏到托盘（由 CloseRequested 分支处理）时不重复处理。
                        if win_for_close.is_visible().unwrap_or(false) {
                            crate::floating::sync_from_state(&app_for_close, None);
                        }
                        let _ = focused;
                    }
                    tauri::WindowEvent::Resized(size) => {
                        if let Ok(conn) = db_for_pos.lock() {
                            let _ = settings::save_setting(&conn, "window_width", &size.width.to_string());
                            let _ = settings::save_setting(&conn, "window_height", &size.height.to_string());
                            // Also capture position, since some window managers shift the
                            // window origin when resizing.
                            if let Ok(pos) = win_for_pos.outer_position() {
                                let _ = settings::save_setting(&conn, "window_x", &pos.x.to_string());
                                let _ = settings::save_setting(&conn, "window_y", &pos.y.to_string());
                            }
                        }
                    }
                    _ => {}
                }
            });

            // 悬浮球：启动时按设置初始化窗口。「始终显示」模式立即出现，
            // 「仅后台显示」模式先建好窗口并隐藏，等主窗口失焦后由事件拉起。
            if initial_settings.floating_ball_enabled {
                crate::floating::sync(app.handle(), &initial_settings, false);
            }
            crate::floating::spawn_topmost_watchdog(app.handle());

            Ok(())
        })
        .on_menu_event(|app, event| {
            crate::floating::handle_menu_event(app, event.id().as_ref());
        })
        .invoke_handler(tauri::generate_handler![
            // Timer
            timer_toggle,
            timer_reset,
            timer_restart_round,
            timer_skip,
            timer_get_state,
            focus::focus_task_get,
            focus::focus_task_confirm,
            focus::focus_task_cancel,
            tempo::tempo_get_config,
            tempo::tempo_set_config,
            tempo::tempo_clear_submission,
            tempo::jira_search_my_issues,
            // Settings
            settings_get,
            settings_set,
            settings_reset_defaults,
            // Themes
            themes_list,
            // Sessions
            sessions_clear,
            // Stats
            stats_get_detailed,
            stats_get_heatmap,
            stats_get_range,
            // GitHub sync
            sync_get_config,
            sync_set_config,
            sync_now,
            sync_pull,
            sync_push,
            // 静默时段 / 法定工作日
            workday_today,
            quiet_snooze,
            quiet_snooze_state,
            // Window
            window_set_visibility,
            // Shortcuts
            shortcuts_reload,
            // Audio
            audio_set_custom,
            audio_clear_custom,
            audio_get_custom_info,
            // Notifications
            notification_show,
            // Reminder
            reminder_get_state,
            reminder_dismiss,
            reminder_start_next_work,
            // Floating ball
            floating_ball_focus_main,
            floating_ball_context_menu,
            // Diagnostics
            open_log_dir,
            get_log_dir,
            accessibility_trusted,
            tray_supported,
            app_version,
            // Updater
            check_update,
            install_update,
            // 遗留安装检测与清理
            stale_install_path,
            remove_stale_install,
        ])
        .build(tauri::generate_context!())
        .expect("error while building tauri application")
        .run(|_, event| match event {
            tauri::RunEvent::ExitRequested { code, .. } => {
                log::info!("[app] exit requested: code={code:?}");
                log::logger().flush();
            }
            tauri::RunEvent::Exit => {
                log::info!("[app] event loop exited");
                lifecycle::end_run();
                log::logger().flush();
            }
            _ => {}
        });
}
