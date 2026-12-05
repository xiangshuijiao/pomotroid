//! 番茄结束强提醒。
//!
//! 工作段自然结束后：
//! 1. 立即弹一次提醒（可配置为重提醒=全屏置顶，或轻提醒=仅拉到前台）；
//! 2. 之后每隔 N 分钟把主窗口最大化/全屏置顶再弹一次，直到用户手动开始下一个番茄；
//! 3. 休息可以自动开始，但下一个番茄永远需要手动点击。
//!
//! 窗口状态在第一次弹出前保存，提醒结束时还原（迷你窗尺寸/位置/置顶都要还回去）。

use std::sync::Mutex;
use std::time::{Duration, Instant};

use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, PhysicalPosition, PhysicalSize};

use crate::db::DbState;
use crate::settings::{Settings, SettingsState};

// ---------------------------------------------------------------------------
// 对外事件载荷
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize)]
pub struct ReminderPayload {
    /// true：重提醒（全屏/最大化 + 置顶）；false：轻提醒（仅拉到前台）
    pub strong: bool,
    pub fullscreen: bool,
    /// 本次提醒已弹出次数（含刚结束那一次）
    pub popup_count: u32,
    /// 再弹间隔（秒）
    pub interval_secs: u32,
    /// 距离番茄结束已过秒数
    pub elapsed_secs: u32,
    /// 轻提醒自动收起秒数；None 表示不自动收起
    pub auto_dismiss_secs: Option<u32>,
    /// true：启动时的「督促开始工作」提醒（没有番茄刚结束）；
    /// false：番茄自然结束后的提醒。前端据此切换文案。
    pub idle: bool,
}

/// 供前端刷新后恢复提醒 UI。
#[derive(Debug, Clone, Serialize)]
pub struct ReminderSnapshot {
    pub active: bool,
    pub payload: Option<ReminderPayload>,
}

// ---------------------------------------------------------------------------
// 内部状态
// ---------------------------------------------------------------------------

#[derive(Clone)]
struct SavedWindow {
    fullscreen: bool,
    maximized: bool,
    always_on_top: bool,
    size: PhysicalSize<u32>,
    position: PhysicalPosition<i32>,
}

struct ActiveReminder {
    work_ended_at: Instant,
    popup_count: u32,
    saved_window: Option<SavedWindow>,
    /// 用户点「稍后」后置 false：遮罩收起，但提醒窗口期继续。
    visible: bool,
    /// true：启动时的「督促开始工作」提醒（没有番茄刚结束）。
    idle: bool,
    paused: bool,
}

pub struct ReminderState {
    inner: Mutex<Inner>,
}

struct Inner {
    /// 每次开始/结束提醒都自增，用于让旧的定时线程失效
    generation: u64,
    active: Option<ActiveReminder>,
}

impl Inner {
    fn start_waiting(&mut self, paused: bool) -> Option<u64> {
        if self.active.is_some() {
            return None;
        }
        self.generation += 1;
        self.active = Some(ActiveReminder {
            work_ended_at: Instant::now(),
            popup_count: 0,
            saved_window: None,
            visible: false,
            idle: true,
            paused,
        });
        Some(self.generation)
    }

    fn take_for_resume(&mut self, is_work: bool) -> Option<ActiveReminder> {
        if !self.active.as_ref().is_some_and(|active| is_work || active.paused) {
            return None;
        }
        self.generation += 1;
        self.active.take()
    }
}

impl ReminderState {
    pub fn new() -> Self {
        Self {
            inner: Mutex::new(Inner {
                generation: 0,
                active: None,
            }),
        }
    }
}

impl Default for ReminderState {
    fn default() -> Self {
        Self::new()
    }
}

// ---------------------------------------------------------------------------
// 窗口呈现 / 还原
// ---------------------------------------------------------------------------

fn capture_window(app: &AppHandle) -> Option<SavedWindow> {
    let window = app.get_webview_window("main")?;
    Some(SavedWindow {
        fullscreen: window.is_fullscreen().unwrap_or(false),
        maximized: window.is_maximized().unwrap_or(false),
        always_on_top: window.is_always_on_top().unwrap_or(false),
        size: window.inner_size().ok()?,
        position: window.outer_position().ok()?,
    })
}

/// 把主窗口拉到前台。`strong` 为 true 时额外置顶并最大化/全屏。
fn present_window(app: &AppHandle, strong: bool, fullscreen: bool) {
    let Some(window) = app.get_webview_window("main") else {
        return;
    };
    if strong {
        let _ = window.set_always_on_top(true);
    }
    let _ = window.unminimize();
    let _ = window.show();
    if strong {
        if fullscreen {
            let _ = window.set_fullscreen(true);
        } else {
            let _ = window.maximize();
        }
    }
    let _ = window.set_focus();
}

fn restore_window(app: &AppHandle, saved: Option<SavedWindow>) {
    let Some(saved) = saved else { return };
    let Some(window) = app.get_webview_window("main") else {
        return;
    };
    if saved.fullscreen {
        let _ = window.set_fullscreen(true);
    } else {
        let _ = window.set_fullscreen(false);
        if saved.maximized {
            let _ = window.maximize();
        } else {
            let _ = window.unmaximize();
            let _ = window.set_size(saved.size);
            let _ = window.set_position(saved.position);
        }
    }
    let _ = window.set_always_on_top(saved.always_on_top);
}

// ---------------------------------------------------------------------------
// 提醒生命周期
// ---------------------------------------------------------------------------

fn build_payload(active: &ActiveReminder, settings: &Settings, strong: bool) -> ReminderPayload {
    ReminderPayload {
        strong,
        fullscreen: settings.reminder_fullscreen,
        popup_count: active.popup_count,
        interval_secs: settings.reminder_interval_mins.saturating_mul(60),
        elapsed_secs: active.work_ended_at.elapsed().as_secs() as u32,
        auto_dismiss_secs: if strong || !settings.reminder_auto_dismiss {
            None
        } else {
            Some(settings.reminder_auto_dismiss_secs.max(1))
        },
        idle: active.idle,
    }
}

/// 提醒窗口期是否已存在（番茄刚结束，或启动时的空闲督促循环）。
pub fn is_active(app: &AppHandle) -> bool {
    app.try_state::<ReminderState>()
        .map(|s| s.inner.lock().unwrap().active.is_some())
        .unwrap_or(false)
}

fn current_settings(app: &AppHandle) -> Option<Settings> {
    app.try_state::<SettingsState>()
        .map(|s| s.lock().unwrap().clone())
}

/// 当前是否应静默（静默时段内，或处于临时跳过窗口）。
///
/// 法定工作日查询是异步的，这里用同步方式读取缓存；
/// 缓存未命中时按星期几兜底，避免阻塞提醒线程。
fn is_quiet_now(app: &AppHandle, settings: &Settings) -> bool {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0);

    // 临时跳过优先
    if settings.is_snoozed(now) {
        return true;
    }
    if settings.quiet_windows.is_empty() {
        return false;
    }

    let minute = crate::workday::minute_of_day();
    let is_workday = app
        .try_state::<DbState>()
        .map(|db| crate::workday::cached_is_workday(&db, &crate::workday::today_string()))
        .unwrap_or(true);

    settings.is_quiet_now(minute, is_workday)
}

/// 工作段自然结束：立即弹一次，并开始定时再弹。
pub fn on_work_completed(app: &AppHandle, settings: &Settings) {
    if !settings.reminder_enabled {
        return;
    }
    // 静默时段 / 临时跳过：不弹窗，但仍进入提醒窗口期，
    // 这样静默结束后下一次定时会正常弹出。
    if is_quiet_now(app, settings) {
        log::info!("[reminder] 处于静默时段或已临时跳过，本次不弹窗");
        let Some(state) = app.try_state::<ReminderState>() else {
            return;
        };
        let generation = {
            let mut inner = state.inner.lock().unwrap();
            inner.generation += 1;
            let generation = inner.generation;
            inner.active = Some(ActiveReminder {
                work_ended_at: Instant::now(),
                popup_count: 1,
                saved_window: None,
                visible: false,
                idle: false,
                paused: false,
            });
            generation
        };
        schedule_next_popup(app.clone(), generation);
        return;
    }
    let Some(state) = app.try_state::<ReminderState>() else {
        return;
    };

    // Window getters wait for the UI thread; never hold the reminder lock here.
    let saved = capture_window(app);
    let (generation, payload) = {
        let mut inner = state.inner.lock().unwrap();
        inner.generation += 1;
        let generation = inner.generation;

        let active = ActiveReminder {
            work_ended_at: Instant::now(),
            popup_count: 1,
            saved_window: saved,
            visible: true,
            idle: false,
            paused: false,
        };
        let payload = build_payload(&active, settings, settings.reminder_initial_strong);
        inner.active = Some(active);
        (generation, payload)
    };

    present_window(app, payload.strong, payload.fullscreen);
    let _ = app.emit("reminder:show", payload);

    schedule_next_popup(app.clone(), generation);
}

/// 启动时进入「督促开始工作」的提醒循环。
///
/// 用户的核心诉求：**只要没在计时、也不在静默时段，就应该被定期督促**，
/// 而不是必须等一个番茄自然结束才进入提醒循环。否则刚开机/刚启动软件时
/// 永远收不到提醒，用户就一直拖着不开始。
///
/// 与 [`on_work_completed`] 的区别：
/// - 不立即弹窗（刚启动就全屏霸屏太粗暴），只启动定时循环，
///   第一个提醒在 `reminder_interval_mins` 分钟后出现；
/// - 静默时段内循环照常运行但每轮都跳过弹窗，静默一结束就自动恢复提醒
///   （与番茄结束后的行为一致，用户不需要重启软件）。
pub fn start_idle_loop(app: &AppHandle, settings: &Settings) {
    start_waiting_loop(app, settings, false);
}

pub fn on_timer_paused(app: &AppHandle, settings: &Settings) {
    start_waiting_loop(app, settings, true);
}

fn start_waiting_loop(app: &AppHandle, settings: &Settings, paused: bool) {
    if !settings.reminder_enabled {
        return;
    }
    let Some(state) = app.try_state::<ReminderState>() else {
        return;
    };

    let Some(generation) = state.inner.lock().unwrap().start_waiting(paused) else {
        return;
    };
    log::info!("[reminder] waiting loop paused={paused}; first reminder in {} minutes", settings.reminder_interval_mins);
    schedule_next_popup(app.clone(), generation);
}

pub fn on_timer_resumed(app: &AppHandle, is_work: bool) {
    let Some(state) = app.try_state::<ReminderState>() else {
        return;
    };
    let active = state.inner.lock().unwrap().take_for_resume(is_work);
    if let Some(active) = active {
        log::info!("[reminder] resumed timer; ending pause/work reminder loop");
        finish_reminder(app, active.saved_window);
    }
}

/// 计时开始后结束提醒窗口期（用户已经在干活了，不需要再督促）。
pub fn on_work_started(app: &AppHandle) {
    let Some(state) = app.try_state::<ReminderState>() else {
        return;
    };
    let mut inner = state.inner.lock().unwrap();
    if inner.active.is_some() {
        log::info!("[reminder] 用户已开始计时，结束提醒窗口期");
        inner.generation += 1;
        inner.active = None;
    }
}

/// 设置变更后重新评估空闲督促循环。
///
/// - 关掉强提醒 → 结束循环；
/// - 工作计时中 → 不需要督促；休息计时中保留番茄结束后的提醒；
/// - 空闲且未在提醒窗口期 → 启动循环。
pub fn refresh_idle_loop(app: &AppHandle, settings: &Settings) {
    if !settings.reminder_enabled {
        on_work_started(app);
        return;
    }
    let timer = app
        .try_state::<crate::timer::TimerController>()
        .map(|t| t.get_snapshot());
    if let Some(timer) = timer {
        if timer.is_running {
            on_timer_resumed(app, timer.round_type == "work");
            return;
        }
        if timer.is_paused {
            on_timer_paused(app, settings);
            return;
        }
    }
    start_idle_loop(app, settings);
}

/// 定时再弹：每隔 `reminder_interval_mins` 分钟把窗口拉回前台。
///
/// 每一轮都会重新判断静默状态：处于静默时段或临时跳过窗口内时**不弹窗**，
/// 但循环继续，等静默结束后下一次定时会正常弹出。
fn schedule_next_popup(app: AppHandle, generation: u64) {
    if let Err(e) = std::thread::Builder::new()
        .name("reminder-timer".to_string())
        .spawn(move || loop {
            let interval = {
                let Some(state) = app.try_state::<ReminderState>() else {
                    return;
                };
                let inner = state.inner.lock().unwrap();
                if inner.generation != generation || inner.active.is_none() {
                    return;
                }
                let Some(s) = current_settings(&app) else {
                    return;
                };
                Duration::from_secs(s.reminder_interval_mins.max(1) as u64 * 60)
            };

            std::thread::sleep(interval);

            let payload = {
                let Some(state) = app.try_state::<ReminderState>() else {
                    return;
                };
                let mut inner = state.inner.lock().unwrap();
                if inner.generation != generation {
                    return;
                }
                let Some(s) = current_settings(&app) else {
                    return;
                };
                let Some(active) = inner.active.as_mut() else {
                    return;
                };
                active.popup_count += 1;

                // 每轮都必须重新判断静默：静默时段/临时跳过期间绝不打扰用户。
                // 用当前时刻实时判断，因此用户在设置页新配的静默时段、
                // 或在提醒界面点的「临时静默」都会立刻生效。
                if is_quiet_now(&app, &s) {
                    log::info!("[reminder] 第 {} 次定时处于静默，跳过本次弹窗", active.popup_count);
                    continue;
                }

                active.visible = true;
                build_payload(active, &s, true)
            };

            log::info!(
                "[reminder] presenting popup={} generation={generation} idle={} fullscreen={}",
                payload.popup_count, payload.idle, payload.fullscreen
            );
            present_window(&app, true, payload.fullscreen);
            let _ = app.emit("reminder:show", payload);
        })
    {
        log::error!("[reminder] failed to spawn reminder timer: {e}");
    }
}

/// 提醒处理完之后收起所有 App 界面，只保留悬浮球。
///
/// 用户的核心诉求：在弹窗界面点一次「开始工作」/「稍后」/「临时静默」之后，
/// 马上就能专注到自己的事情上，不需要再手动去关掉设置页、统计页、主窗口。
///
/// 悬浮球没启用时不能直接隐藏主窗口（否则用户找不到入口），但也不能让
/// 全屏置顶的窗口继续霸屏 —— 退化成最小化，用户从任务栏就能恢复。
fn hide_all_gui(app: &AppHandle) {
    let Some(settings) = current_settings(app) else {
        return;
    };

    if !settings.floating_ball_enabled {
        log::info!("[reminder] 悬浮球未启用，改为最小化主窗口");
        if let Some(win) = app.get_webview_window("main") {
            let _ = win.set_fullscreen(false);
            let _ = win.set_always_on_top(false);
            let _ = win.minimize();
        }
        return;
    }

    for label in ["main", "settings", "stats"] {
        if let Some(win) = app.get_webview_window(label) {
            if label == "main" {
                // 先退出提醒态（全屏/置顶），否则下次 show 出来还是全屏
                let _ = win.set_fullscreen(false);
                let _ = win.set_always_on_top(false);
            }
            let _ = win.hide();
            log::debug!("[reminder] 收起窗口 {label}");
        }
    }

    // 主窗口进入后台 -> 悬浮球应当显示
    crate::floating::sync(app, &settings, true);
}

/// 用户点「稍后」：收起遮罩并还原窗口，但提醒窗口期继续，下一次定时仍会弹出。
///
/// 注意：这里只 `clone` 保存的窗口状态，不能 `take` —— 否则后续 `end()`
/// 拿不到快照，主窗口会一直停留在全屏/置顶状态。
pub fn dismiss(app: &AppHandle) {
    let Some(state) = app.try_state::<ReminderState>() else {
        return;
    };
    let saved = {
        let mut inner = state.inner.lock().unwrap();
        let Some(active) = inner.active.as_mut() else {
            return;
        };
        log::info!(
            "[reminder] dismiss popup={} idle={} (repeat loop retained)",
            active.popup_count, active.idle
        );
        active.visible = false;
        active.saved_window.clone()
    };
    restore_window(app, saved);
    let _ = app.emit("reminder:hide", ());
    // 收起全部界面，只留悬浮球（避免用户还要手动关一堆窗口才能干活）
    hide_all_gui(app);
    log::info!("[reminder] dismiss finished; GUI hidden, process remains running");
}

/// 结束整个提醒窗口期（用户真正开始/重置下一轮时）。
pub fn end(app: &AppHandle) {
    let Some(state) = app.try_state::<ReminderState>() else {
        return;
    };
    let saved = {
        let mut inner = state.inner.lock().unwrap();
        inner.generation += 1;
        inner.active.take().and_then(|a| a.saved_window)
    };
    finish_reminder(app, saved);
}

fn finish_reminder(app: &AppHandle, saved: Option<SavedWindow>) {
    restore_window(app, saved);
    let _ = app.emit("reminder:hide", ());
    // 已经点「开始下一个番茄」了，界面全部收起让用户立刻进入状态
    hide_all_gui(app);
}

#[cfg(test)]
mod tests {
    use super::*;

    fn inner() -> Inner {
        Inner { generation: 0, active: None }
    }

    #[test]
    fn pause_starts_waiting_loop_without_resetting_an_existing_deadline() {
        let mut state = inner();
        let generation = state.start_waiting(true).unwrap();
        let started = state.active.as_ref().unwrap().work_ended_at;
        assert!(state.active.as_ref().unwrap().paused);
        assert!(!state.active.as_ref().unwrap().visible);
        assert!(state.start_waiting(true).is_none());
        assert_eq!(state.generation, generation);
        assert_eq!(state.active.as_ref().unwrap().work_ended_at, started);
    }

    #[test]
    fn resuming_either_round_invalidates_pause_reminders_and_allows_next_pause() {
        for is_work in [false, true] {
            let mut state = inner();
            let generation = state.start_waiting(true).unwrap();
            assert!(state.take_for_resume(is_work).is_some());
            assert!(state.active.is_none());
            assert!(state.generation > generation);
            assert!(state.start_waiting(true).is_some());
        }
    }

    #[test]
    fn break_resume_keeps_work_completion_reminder_and_original_deadline() {
        let mut state = inner();
        state.start_waiting(false);
        let active = state.active.as_mut().unwrap();
        active.idle = false;
        active.popup_count = 1;
        let started = active.work_ended_at;
        let generation = state.generation;
        assert!(state.start_waiting(true).is_none());
        assert!(state.take_for_resume(false).is_none());
        assert_eq!(state.generation, generation);
        assert_eq!(state.active.as_ref().unwrap().work_ended_at, started);
        assert!(state.take_for_resume(true).is_some());
    }
}

/// 用户从提醒里直接开始下一个番茄：结束提醒窗口期并立即开始工作段。
pub fn start_next_work(app: &AppHandle) {
    if let Some(timer) = app.try_state::<crate::timer::TimerController>() {
        timer.force_start_work();
    }
}

/// 供前端刷新后恢复提醒 UI（仅在遮罩当前可见时带 payload）。
pub fn snapshot(app: &AppHandle) -> ReminderSnapshot {
    let empty = ReminderSnapshot {
        active: false,
        payload: None,
    };
    let Some(state) = app.try_state::<ReminderState>() else {
        return empty;
    };
    let inner = state.inner.lock().unwrap();
    let Some(active) = inner.active.as_ref() else {
        return empty;
    };
    let Some(s) = current_settings(app) else {
        return empty;
    };
    ReminderSnapshot {
        active: true,
        payload: active
            .visible
            .then(|| build_payload(active, &s, s.reminder_initial_strong)),
    }
}
