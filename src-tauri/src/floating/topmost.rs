//! 悬浮球置顶自愈（Windows）。
//!
//! tao 的 `set_always_on_top` 只在缓存标志变化时才调用 `SetWindowPos`。窗口的
//! WS_EX_TOPMOST 位仍在、但被系统/其他窗口操作挤出置顶层后（现场：普通窗口
//! 盖在悬浮球上方），再调用 `set_always_on_top(true)` 是空操作，永远恢复不了。
//! 这里直接检查真实 Z 序并调用 `SetWindowPos(HWND_TOPMOST)` 修复。

use std::time::Duration;

use tauri::{AppHandle, Manager};

const WATCHDOG_INTERVAL: Duration = Duration::from_secs(2);

/// 若悬浮球应置顶但已被挤出置顶层，则重新置顶。返回是否执行了修复。
pub fn repair(app: &AppHandle, reason: &str) -> bool {
    let Some(state) = app.try_state::<crate::settings::SettingsState>() else {
        return false;
    };
    let wanted = match state.lock() {
        Ok(s) => s.floating_ball_enabled && s.floating_ball_always_on_top,
        Err(_) => return false,
    };
    if !wanted {
        return false;
    }
    let Some(win) = app.get_webview_window(super::LABEL) else {
        return false;
    };
    repair_window(&win, reason)
}

#[cfg(windows)]
pub(super) fn repair_window(win: &tauri::WebviewWindow, reason: &str) -> bool {
    let Ok(hwnd) = win.hwnd() else {
        return false;
    };
    imp::repair(hwnd.0 as imp::HWND, reason)
}

#[cfg(not(windows))]
pub(super) fn repair_window(_win: &tauri::WebviewWindow, _reason: &str) -> bool {
    false
}

/// 后台周期检查悬浮球是否被挤出置顶层，发现即修复并记录日志。
pub fn spawn_watchdog(app: &AppHandle) {
    if !cfg!(windows) {
        return;
    }
    let app = app.clone();
    let spawned = std::thread::Builder::new()
        .name("floating-topmost".into())
        .spawn(move || loop {
            std::thread::sleep(WATCHDOG_INTERVAL);
            repair(&app, "watchdog");
        });
    if let Err(e) = spawned {
        log::error!("[floating] failed to start topmost watchdog: {e}");
    }
}

#[cfg(windows)]
mod imp {
    use std::sync::Mutex;
    use std::time::{Duration, Instant};

    pub use windows_sys::Win32::Foundation::HWND;
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        GetClassNameW, GetWindow, GetWindowLongW, GetWindowThreadProcessId, IsWindow,
        IsWindowVisible, SetWindowPos, GWL_EXSTYLE, GW_HWNDPREV, HWND_TOPMOST,
        SWP_ASYNCWINDOWPOS, SWP_NOACTIVATE, SWP_NOMOVE, SWP_NOSIZE, WS_EX_TOPMOST,
    };

    const LOG_INTERVAL: Duration = Duration::from_secs(60);
    static LAST_LOG: Mutex<Option<(Instant, u32)>> = Mutex::new(None);

    fn is_topmost(hwnd: HWND) -> bool {
        unsafe { GetWindowLongW(hwnd, GWL_EXSTYLE) as u32 & WS_EX_TOPMOST != 0 }
    }

    /// 置顶层中的窗口上方只可能是置顶窗口；出现可见的非置顶窗口即说明已被降级。
    fn first_normal_window_above(hwnd: HWND) -> Option<HWND> {
        let mut cur = unsafe { GetWindow(hwnd, GW_HWNDPREV) };
        let mut steps = 0;
        while !cur.is_null() && steps < 4096 {
            if unsafe { IsWindowVisible(cur) } != 0 && !is_topmost(cur) {
                return Some(cur);
            }
            cur = unsafe { GetWindow(cur, GW_HWNDPREV) };
            steps += 1;
        }
        None
    }

    fn describe(hwnd: HWND) -> String {
        let mut pid = 0u32;
        let mut buf = [0u16; 128];
        let len = unsafe {
            GetWindowThreadProcessId(hwnd, &mut pid);
            GetClassNameW(hwnd, buf.as_mut_ptr(), buf.len() as i32)
        };
        let class = String::from_utf16_lossy(&buf[..len.max(0) as usize]);
        format!("hwnd={:#x} pid={pid} class={class}", hwnd as usize)
    }

    pub fn repair(hwnd: HWND, reason: &str) -> bool {
        unsafe {
            if hwnd.is_null() || IsWindow(hwnd) == 0 || IsWindowVisible(hwnd) == 0 {
                return false;
            }
        }
        // 两种失效：置顶位被清掉；或置顶位还在但已被挤到普通窗口下方（现场情形）
        let lost_flag = !is_topmost(hwnd);
        let offender = first_normal_window_above(hwnd);
        if !lost_flag && offender.is_none() {
            return false;
        }
        let ok = unsafe {
            SetWindowPos(
                hwnd,
                HWND_TOPMOST,
                0,
                0,
                0,
                0,
                SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_ASYNCWINDOWPOS,
            ) != 0
        };

        // 反复被挤下去时限频记录，避免刷屏
        let mut last = LAST_LOG.lock().unwrap_or_else(|e| e.into_inner());
        let now = Instant::now();
        match *last {
            Some((at, n)) if now.duration_since(at) < LOG_INTERVAL => *last = Some((at, n + 1)),
            prev => {
                let suppressed = prev.map(|(_, n)| n).unwrap_or(0);
                log::warn!(
                    "[floating] ball lost topmost ({reason}); flag_cleared={lost_flag}; above it: {}; re-pinned ok={ok}; suppressed since last log: {suppressed}",
                    offender.map(describe).unwrap_or_else(|| "none".into())
                );
                *last = Some((now, 0));
            }
        }
        true
    }
}
