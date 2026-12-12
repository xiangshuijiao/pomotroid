//! 悬浮球窗口。
//!
//! 主窗口在后台（隐藏 / 最小化 / 失焦）时，用一个无边框、透明、置顶的小窗口
//! 展示环形进度与剩余时间，并提供开始/暂停、跳过、打开主窗口、打开设置等交互。
//!
//! 窗口本身由 Rust 创建与显隐；内容由前端 `/floating` 路由渲染。

use tauri::menu::{ContextMenu, Menu, MenuItem, PredefinedMenuItem};
use tauri::{AppHandle, Emitter, Manager, WebviewUrl, WebviewWindowBuilder};

use crate::settings::Settings;

mod topmost;
pub use topmost::{repair as repair_topmost, spawn_watchdog as spawn_topmost_watchdog};

pub const LABEL: &str = "floating";

static SYNC_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

/// 右键菜单项 ID。菜单由 Rust 侧创建，事件通过 `floating:menu` 回传前端。
pub const MENU_TOGGLE: &str = "floating-toggle";
pub const MENU_RESET: &str = "floating-reset";
pub const MENU_SKIP: &str = "floating-skip";
pub const MENU_OPEN: &str = "floating-open";
pub const MENU_SETTINGS: &str = "floating-settings";
pub const MENU_STATS: &str = "floating-stats";
pub const MENU_TOGGLE_AOT: &str = "floating-toggle-aot";
pub const MENU_HIDE: &str = "floating-hide";

/// 右键菜单文案（由前端按当前语言传入）。
pub struct MenuLabels {
    pub start: String,
    pub pause: String,
    pub reset: String,
    pub skip: String,
    pub open: String,
    pub settings: String,
    pub stats: String,
    pub toggle_aot: String,
    pub hide: String,
}

/// 在悬浮球上弹出系统原生右键菜单。
///
/// 悬浮球窗口只有 72–240px，HTML 菜单会被窗口边界裁掉，因此改用原生菜单，
/// 它可以绘制到窗口之外。
pub fn show_context_menu(
    app: &AppHandle,
    labels: MenuLabels,
    is_running: bool,
    always_on_top: bool,
) -> tauri::Result<()> {
    let Some(win) = app.get_webview_window(LABEL) else {
        return Ok(());
    };

    // 开始/暂停合并为一项，按当前状态显示对应文案
    let toggle_label = if is_running { &labels.pause } else { &labels.start };
    let toggle = MenuItem::with_id(app, MENU_TOGGLE, toggle_label, true, None::<&str>)?;
    let reset = MenuItem::with_id(app, MENU_RESET, &labels.reset, true, None::<&str>)?;
    let skip = MenuItem::with_id(app, MENU_SKIP, &labels.skip, true, None::<&str>)?;
    let sep1 = PredefinedMenuItem::separator(app)?;
    let open = MenuItem::with_id(app, MENU_OPEN, &labels.open, true, None::<&str>)?;
    let settings = MenuItem::with_id(app, MENU_SETTINGS, &labels.settings, true, None::<&str>)?;
    let stats = MenuItem::with_id(app, MENU_STATS, &labels.stats, true, None::<&str>)?;
    let sep2 = PredefinedMenuItem::separator(app)?;
    let aot = MenuItem::with_id(app, MENU_TOGGLE_AOT, &labels.toggle_aot, true, None::<&str>)?;
    let hide = MenuItem::with_id(app, MENU_HIDE, &labels.hide, true, None::<&str>)?;

    let menu = Menu::with_items(
        app,
        &[&toggle, &reset, &skip, &sep1, &open, &settings, &stats, &sep2, &aot, &hide],
    )?;
    let _ = always_on_top;
    menu.popup(win.as_ref().window())
}

/// 把原生菜单的点击结果转发给悬浮球前端处理。
pub fn handle_menu_event(app: &AppHandle, id: &str) {
    let action = match id {
        MENU_TOGGLE => "toggle",
        MENU_RESET => "reset",
        MENU_SKIP => "skip",
        MENU_OPEN => "open",
        MENU_SETTINGS => "settings",
        MENU_STATS => "stats",
        MENU_TOGGLE_AOT => "toggle-aot",
        MENU_HIDE => "hide",
        _ => return,
    };
    log::debug!("[floating] menu event: {id}");
    if let Some(win) = app.get_webview_window(LABEL) {
        let _ = win.emit("floating:menu", action);
    }
    // 菜单弹出会让悬浮球短暂失去焦点，确认仍在置顶层，以免被其他窗口盖住
    topmost::repair(app, "menu");
}

/// 悬浮球窗口尺寸（逻辑像素）。前端按此尺寸绘制，避免缩放错位。
pub const BALL_SIZE: f64 = 132.0;

fn build_window(app: &AppHandle, settings: &Settings) -> Option<tauri::WebviewWindow> {
    let size = settings.floating_ball_size.clamp(72, 240) as f64;
    let builder = WebviewWindowBuilder::new(app, LABEL, WebviewUrl::App("/floating".into()))
        .title("Pomotroid")
        .inner_size(size, size)
        .min_inner_size(72.0, 72.0)
        .max_inner_size(240.0, 240.0)
        .resizable(false)
        .decorations(false)
        .transparent(true)
        .shadow(false)
        .skip_taskbar(true)
        .always_on_top(settings.floating_ball_always_on_top)
        .visible(false)
        .focused(false);

    match builder.build() {
        Ok(win) => Some(win),
        Err(e) => {
            log::error!("[floating] failed to create window: {e}");
            None
        }
    }
}

/// 按当前设置同步悬浮球：创建/销毁、尺寸、置顶、显隐。
///
/// `main_in_background` 由调用方根据主窗口状态传入。
pub fn sync(app: &AppHandle, settings: &Settings, main_in_background: bool) {
    // Serialize creation with settings updates and focus-event workers.
    let _guard = match SYNC_LOCK.lock() {
        Ok(guard) => guard,
        Err(e) => {
            log::error!("[floating] synchronization lock poisoned: {e}");
            return;
        }
    };
    // A queued focus worker may carry settings from before the user disabled the ball.
    let settings = match app.try_state::<crate::settings::SettingsState>() {
        Some(state) => match state.lock() {
            Ok(settings) => settings.clone(),
            Err(e) => {
                log::error!("[floating] settings lock poisoned: {e}");
                return;
            }
        },
        None => settings.clone(),
    };
    let existing = app.get_webview_window(LABEL);

    if !settings.floating_ball_enabled {
        if let Some(win) = existing {
            let _ = win.close();
        }
        return;
    }

    let win = match existing {
        Some(w) => w,
        None => match build_window(app, &settings) {
            Some(w) => {
                // 首次创建：放到屏幕右下角，避免出现在屏幕外或遮挡内容
                place_default(&w);
                w
            }
            None => return,
        },
    };

    let size = settings.floating_ball_size.clamp(72, 240) as f64;
    let _ = win.set_size(tauri::LogicalSize::new(size, size));
    let _ = win.set_always_on_top(settings.floating_ball_always_on_top);

        if should_show(&settings.floating_ball_show_mode, main_in_background) {
            let _ = win.show();
            if settings.floating_ball_always_on_top {
                // tao 缓存了置顶标志，被挤出置顶层后 set_always_on_top 是空操作
                topmost::repair_window(&win, "sync");
            }
        } else {
            let _ = win.hide();
        }
    }

    /// 悬浮球是否应显示：`always` 模式恒显示，其余模式只在主窗口处于后台时显示。
    pub fn should_show(show_mode: &str, main_in_background: bool) -> bool {
        match show_mode {
            "always" => true,
            _ => main_in_background,
        }
    }

/// 主窗口是否处于「后台」：隐藏、最小化或未聚焦。
pub fn main_in_background(app: &AppHandle) -> bool {
    let Some(main) = app.get_webview_window("main") else {
        return false;
    };
    let visible = main.is_visible().unwrap_or(true);
    let minimized = main.is_minimized().unwrap_or(false);
    let focused = main.is_focused().unwrap_or(false);
    !visible || minimized || !focused
}

/// 读取共享设置并同步悬浮球（托盘、命令层等无设置快照处使用）。
///
/// `force_background` 为 `None` 时按主窗口实际状态判断；`Some(true)` 强制按
/// 「主窗口在后台」处理（例如刚隐藏到托盘时）。
pub fn sync_from_state(app: &AppHandle, force_background: Option<bool>) {
    // WebView2 creation must not block a native window/tray event handler.
    let app = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let Some(state) = app.try_state::<crate::settings::SettingsState>() else {
            return;
        };
        let settings = match state.lock() {
            Ok(settings) => settings.clone(),
            Err(e) => {
                log::error!("[floating] settings lock poisoned: {e}");
                return;
            }
        };
        let in_background = force_background.unwrap_or_else(|| main_in_background(&app));
        sync(&app, &settings, in_background);
    });
}

/// 把悬浮球放到屏幕右下角（首次显示时调用，避免出现在屏幕外）。
pub fn place_default(win: &tauri::WebviewWindow) {
    let monitor = win
        .current_monitor()
        .ok()
        .flatten()
        .or_else(|| win.primary_monitor().ok().flatten());
    let Some(monitor) = monitor else {
        return;
    };
    let scale = monitor.scale_factor();
    let screen = monitor.size().to_logical::<f64>(scale);
    let pos = monitor.position().to_logical::<f64>(scale);
    let size = win
        .outer_size()
        .map(|s| s.to_logical::<f64>(scale))
        .unwrap_or(tauri::LogicalSize::new(BALL_SIZE, BALL_SIZE));
    let margin = 24.0;
    let x = pos.x + screen.width - size.width - margin;
    let y = pos.y + screen.height - size.height - margin - 48.0;
    let _ = win.set_position(tauri::LogicalPosition::new(x, y));
}

/// 显示主窗口并聚焦（悬浮球点击「打开」时使用）。
pub fn focus_main(app: &AppHandle) {
    let Some(main) = app.get_webview_window("main") else {
        log::warn!("[floating] focus_main: main window not found");
        return;
    };
    if let Err(e) = main.show() {
        log::warn!("[floating] focus_main: show failed: {e}");
    }
    if let Err(e) = main.unminimize() {
        log::warn!("[floating] focus_main: unminimize failed: {e}");
    }
    if let Err(e) = main.set_focus() {
        log::warn!("[floating] focus_main: set_focus failed: {e}");
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn always_mode_shows_regardless_of_main_window_state() {
        assert!(should_show("always", false));
        assert!(should_show("always", true));
    }

    #[test]
    fn background_mode_follows_main_window_state() {
        assert!(!should_show("background", false));
        assert!(should_show("background", true));
    }

    #[test]
    fn unknown_mode_falls_back_to_background_behaviour() {
        assert!(!should_show("", false));
        assert!(should_show("", true));
        assert!(!should_show("bogus", false));
        assert!(should_show("bogus", true));
    }
}
