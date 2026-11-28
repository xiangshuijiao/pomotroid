//! 悬浮球窗口。
//!
//! 主窗口在后台（隐藏 / 最小化 / 失焦）时，用一个无边框、透明、置顶的小窗口
//! 展示环形进度与剩余时间，并提供开始/暂停、跳过、打开主窗口、打开设置等交互。
//!
//! 窗口本身由 Rust 创建与显隐；内容由前端 `/floating` 路由渲染。

use tauri::{AppHandle, Manager, WebviewUrl, WebviewWindowBuilder};

use crate::settings::Settings;

pub const LABEL: &str = "floating";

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
    let existing = app.get_webview_window(LABEL);

    if !settings.floating_ball_enabled {
        if let Some(win) = existing {
            let _ = win.close();
        }
        return;
    }

    let win = match existing {
        Some(w) => w,
        None => match build_window(app, settings) {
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
    let Some(settings) = app
        .try_state::<crate::settings::SettingsState>()
        .map(|s| s.lock().unwrap().clone())
    else {
        return;
    };
    let in_background = force_background.unwrap_or_else(|| main_in_background(app));
    sync(app, &settings, in_background);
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
    if let Some(main) = app.get_webview_window("main") {
        let _ = main.show();
        let _ = main.unminimize();
        let _ = main.set_focus();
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
