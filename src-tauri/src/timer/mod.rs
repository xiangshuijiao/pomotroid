pub mod engine;
pub mod sequence;

use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager};

use crate::audio::{AudioCue, AudioManager};
use crate::db::{queries, DbState};
use crate::settings::Settings;
use crate::tray::{self, TrayState};
use crate::websocket::{self, WsState};

use engine::{EngineHandle, TimerCommand, TimerEvent};
use sequence::{RoundType, SequenceState};

// ---------------------------------------------------------------------------
// Snapshot �?serialized to JSON for the frontend
// ---------------------------------------------------------------------------

/// Full timer state snapshot. Sent as the payload of Tauri events and
/// returned by the `timer_get_state` IPC command.
#[derive(Debug, Clone, Serialize)]
pub struct TimerSnapshot {
    /// "work" | "short-break" | "long-break"
    pub round_type: String,
    /// Round type that was active before this one. Empty string on the first round of a session.
    pub previous_round_type: String,
    pub elapsed_secs: u32,
    pub total_secs: u32,
    pub is_running: bool,
    /// True if the timer has been started and then paused (elapsed > 0, not running).
    pub is_paused: bool,
    pub work_round_number: u32,
    pub work_rounds_total: u32,
    /// Monotonically-increasing focus round count since last reset. Used as a
    /// session counter when long breaks are disabled.
    pub session_work_count: u32,
    /// 今天真实完成的番茄数（从数据库统计，跳过/重置不计入）�?
    pub completed_today: u32,
}

// ---------------------------------------------------------------------------
// Shared mutable state between the controller and the event-listener thread
// ---------------------------------------------------------------------------

struct TimerShared {
    elapsed_secs: u32,
    is_running: bool,
    /// 引擎是否处于 Paused 阶段。不能用 `elapsed_secs > 0` 推断�?
    /// 开始后立刻暂停�?elapsed 仍为 0，此时必须发 Resume 而不�?Start�?
    /// 否则引擎�?Paused 分支会静默丢�?Start，计时器永久卡死�?
    is_paused: bool,
    /// 用户从强提醒里要求「立刻开始下一个番茄」；跨过休息段后仍要生效�?
    force_work: bool,
    focus_started_at: Option<u64>,
}

// ---------------------------------------------------------------------------
// TimerController �?public API registered as Tauri state
// ---------------------------------------------------------------------------

pub struct TimerController {
    app: AppHandle,
    engine: EngineHandle,
    sequence: Arc<Mutex<SequenceState>>,
    settings: Arc<Mutex<Settings>>,
    shared: Arc<Mutex<TimerShared>>,
    /// 用于读取「今天真实完成的番茄数」，保证计时页与历史统计一致。
    db: DbState,
    /// Kept alive so TrayState is not dropped if lib.rs forgets its copy.
    #[allow(dead_code)]
    tray: Arc<TrayState>,
}

impl TimerController {
    /// Construct and start the background threads.
    /// Call once from `lib.rs` during Tauri `setup`.
    pub fn new(
        app: AppHandle,
        settings: Settings,
        tray: Arc<TrayState>,
        db: DbState,
    ) -> Self {
        let seq = SequenceState::new(settings.long_break_interval);
        let duration = seq.current_duration_secs(&settings);

        let (engine, event_rx) = engine::spawn(duration, Duration::from_secs(1));

        let sequence = Arc::new(Mutex::new(seq));
        let settings_arc = Arc::new(Mutex::new(settings));
        let shared = Arc::new(Mutex::new(TimerShared {
            elapsed_secs: 0,
            is_running: false,
            is_paused: false,
            force_work: false,
            focus_started_at: None,
        }));

        // Clone handles for the event-listener thread.
        let seq_thread = Arc::clone(&sequence);
        let settings_thread = Arc::clone(&settings_arc);
        let shared_thread = Arc::clone(&shared);
        let engine_thread = engine.clone();
        let tray_thread = Arc::clone(&tray);
        let db_thread = db.clone();
        let app_thread = app.clone();

        std::thread::Builder::new()
            .name("timer-events".to_string())
            .spawn(move || {
                listen_events(
                    app_thread,
                    event_rx,
                    ListenContext {
                        sequence: seq_thread,
                        settings: settings_thread,
                        shared: shared_thread,
                        engine: engine_thread,
                        tray: tray_thread,
                        db: db_thread,
                    },
                );
            })
            .expect("failed to spawn timer event listener");

        Self {
            app,
            engine,
            sequence,
            settings: settings_arc,
            shared,
            db,
            tray,
        }
    }

    // --- Commands ---

    /// Toggle: start a fresh timer if idle, resume if paused, pause if running.
    pub fn toggle(&self) {
        let s = self.shared.lock().unwrap();
        if s.is_running {
            log::info!("[timer] pause");
            self.engine.send(TimerCommand::Pause);
        } else if s.is_paused {
            drop(s);
            if let Err(e) = crate::focus::cancel_request(&self.app) {
                log::error!("[focus] failed to cancel task on resume: {e}");
            }
            // 必须用引擎的 Paused 阶段判断，而不�?elapsed_secs > 0�?
            // 开始后立刻暂停�?elapsed 仍为 0，此时发 Start 会被引擎丢弃�?
            log::info!("[timer] resume");
            self.engine.send(TimerCommand::Resume);
        } else {
            drop(s);
            if self.sequence.lock().unwrap().current_round == RoundType::Work {
                crate::focus::request(&self.app, false);
                return;
            }
            log::info!("[timer] start");
            self.engine.send(TimerCommand::Start);
        }
    }

    pub fn reset(&self) {
        log::info!("[timer] reset");
        if let Err(e) = crate::focus::cancel_request(&self.app) {
            log::error!("[focus] failed to cancel task on reset: {e}");
        }
        self.sequence.lock().unwrap().reset();
        // Send only Reset �?the event listener's Reset handler will follow up
        // with Prime once the engine is confirmed Idle. Sending a duration
        // update here first would race the Reset and can leave the UI stale.
        self.engine.send(TimerCommand::Reset);
    }

    /// Restart only the current round's timer without touching the sequence.
    /// Round type, round number, and position in the work/break cycle are all
    /// preserved �?only the elapsed time is zeroed.
    pub fn restart_round(&self) {
        log::info!("[timer] restart round");
        if let Err(e) = crate::focus::cancel_request(&self.app) {
            log::error!("[focus] failed to cancel task on restart: {e}");
        }
        self.engine.send(TimerCommand::Reset);
    }

    pub fn skip(&self) {
        log::info!("[timer] skip");
        if let Err(e) = crate::focus::cancel_request(&self.app) {
            log::error!("[focus] failed to cancel task on skip: {e}");
        }
        self.engine.send(TimerCommand::Skip);
    }

    pub fn suspend(&self) {
        self.engine.send(TimerCommand::Suspend);
    }

    pub fn wake_resume(&self) {
        self.engine.send(TimerCommand::WakeResume);
    }

    /// Update the duration for the current round when settings change.
    /// Only takes effect after the next Start/Resume (current countdown is not interrupted).
    pub fn reconfigure(&self) {
        let duration = {
            let seq = self.sequence.lock().unwrap();
            let settings = self.settings.lock().unwrap();
            seq.current_duration_secs(&settings)
        };
        self.engine.send(TimerCommand::Reconfigure { duration_secs: duration });
    }

    /// 强提醒里点「开始下一个番茄」：立即开始工作段�?
    ///
    /// 若当前轮次不是工作段（例如还在休息），先跳到工作段并标记 `force_work`�?
    /// 让下一轮不受「必须手动开始」的约束直接启动；若已经在工作段，则直接
    /// Start（引擎处�?Idle 时从 0 开始）�?
    pub fn force_start_work(&self) {
        let start_new = self.settings.lock().unwrap().reminder_paused_start_new_work;
        let paused = self.shared.lock().unwrap().is_paused;
        if paused && !start_new {
            if let Err(e) = crate::focus::cancel_request(&self.app) {
                log::error!("[focus] failed to cancel task on reminder resume: {e}");
            }
            self.engine.send(TimerCommand::Resume);
            let is_break = self.sequence.lock().unwrap().current_round != RoundType::Work;
            if is_break {
                crate::reminder::dismiss(&self.app);
            }
            return;
        }
        crate::focus::request(&self.app, true);
    }

    pub(crate) fn start_confirmed_work(&self, force_work: bool, started_at: u64) -> Result<(), String> {
        let elapsed_secs = crate::tempo::now()?.saturating_sub(started_at).min(u32::MAX as u64) as u32;
        if elapsed_secs >= self.settings.lock().unwrap().time_work_secs {
            return Err("Confirmed start is older than the focus duration; cancel and verify Tempo before starting again".into());
        }
        if !force_work {
            let seq = self.sequence.lock().unwrap();
            let shared = self.shared.lock().unwrap();
            if seq.current_round == RoundType::Work && !shared.is_running && !shared.is_paused {
                self.engine.send(TimerCommand::StartFrom { elapsed_secs });
            } else {
                log::warn!("[focus] timer changed before confirmed start");
                return Err("Timer changed before task confirmation".into());
            }
            return Ok(());
        }
        let is_work = {
            let seq = self.sequence.lock().unwrap();
            seq.current_round == RoundType::Work
        };
        if !is_work {
            log::info!("[timer] force start work: skipping current break");
            {
                let mut shared = self.shared.lock().unwrap();
                shared.force_work = true;
                shared.focus_started_at = Some(started_at);
            }
            self.engine.send(TimerCommand::Skip);
            return Ok(());
        }
        log::info!("[timer] force start work");
        let shared = self.shared.lock().unwrap();
        if shared.is_paused || shared.is_running {
            self.engine.send(TimerCommand::Reset);
        }
        self.engine.send(TimerCommand::StartFrom { elapsed_secs });
        Ok(())
    }

    // --- Query ---

    pub fn get_snapshot(&self) -> TimerSnapshot {
        let seq = self.sequence.lock().unwrap();
        let settings = self.settings.lock().unwrap();
        let shared = self.shared.lock().unwrap();

        TimerSnapshot {
            round_type: seq.current_round.as_str().to_string(),
            previous_round_type: seq.previous_round.map(|r| r.as_str().to_string()).unwrap_or_default(),
            elapsed_secs: shared.elapsed_secs,
            total_secs: seq.current_duration_secs(&settings),
            is_running: shared.is_running,
            is_paused: shared.is_paused,
            work_round_number: seq.work_round_number,
            work_rounds_total: seq.work_rounds_total,
            session_work_count: seq.session_work_count,
            completed_today: completed_today(&self.db),
        }
    }

    /// Apply new settings values. Updates the in-memory copy and, if the
    /// timer is idle (not running and no elapsed progress), reconfigures the
    /// engine so the next Start uses the new duration.
    ///
    /// When the timer is running or paused, the current countdown is left
    /// untouched; the new duration takes effect at the start of the next
    /// round or after a manual reset.  Sending Reconfigure to a running
    /// engine transitions it to Idle, which would freeze the timer.
    pub fn apply_settings(&self, new: Settings) {
        // Sync work_rounds_total so the round counter and advance() logic both
        // reflect the new long_break_interval immediately.
        self.sequence.lock().unwrap().work_rounds_total = new.long_break_interval;
        *self.settings.lock().unwrap() = new;
        let s = self.shared.lock().unwrap();
        let is_idle = !s.is_running && !s.is_paused && s.elapsed_secs == 0;
        drop(s);
        if is_idle {
            self.reconfigure();
        }
    }
}

// ---------------------------------------------------------------------------
// Background event listener thread
// ---------------------------------------------------------------------------

struct ListenContext {
    sequence: Arc<Mutex<SequenceState>>,
    settings: Arc<Mutex<Settings>>,
    shared: Arc<Mutex<TimerShared>>,
    engine: EngineHandle,
    tray: Arc<TrayState>,
    db: DbState,
}

fn record_started_session(db: &DbState, round_type: &str, total_secs: u32, elapsed_secs: u32)
    -> rusqlite::Result<i64>
{
    let conn = db.lock().unwrap();
    let started_at = queries::unix_now().saturating_sub(i64::from(elapsed_secs));
    queries::insert_session_at(&conn, round_type, total_secs, started_at)
}

fn listen_events(
    app: AppHandle,
    event_rx: std::sync::mpsc::Receiver<TimerEvent>,
    ctx: ListenContext,
) {
    let ListenContext { sequence, settings, shared, engine, tray, db } = ctx;
    // Track last tray progress to throttle redraws to �?1% delta.
    let mut last_tray_progress: f32 = -1.0;
    // Active session row ID for recording (None = not started yet).
    let mut current_session_id: Option<i64> = None;

    while let Ok(event) = event_rx.recv() {
        match event {
            TimerEvent::Started { total_secs, elapsed_secs } => {
                log::info!("[timer] started total={total_secs}s elapsed={elapsed_secs}s");
                {
                    let mut s = shared.lock().unwrap();
                    s.is_running = true;
                    s.is_paused = false;
                    s.elapsed_secs = elapsed_secs;
                }
                let rt = sequence.lock().unwrap().current_round.as_str().to_string();
                current_session_id = None;
                match record_started_session(&db, &rt, total_secs, elapsed_secs) {
                    Ok(id) => current_session_id = Some(id),
                    Err(e) => log::error!("[timer] failed to record started session: {e}"),
                }
                // 只有真正开始下一个番茄才结束提醒窗口期�?
                // 休息自动开始时也走这个事件，若在这里无条件结束提醒�?
                // 「结束后�?N 分钟强提醒」会在休息开始那一刻就被取消�?
                let starting_work = {
                    let seq = sequence.lock().unwrap();
                    seq.current_round == RoundType::Work
                };
                if starting_work {
                    crate::reminder::end(&app);
                }
                let _ = app.emit("timer:started", serde_json::json!({ "total_secs": total_secs }));
                if let Some(ws) = app.try_state::<Arc<WsState>>() {
                    websocket::broadcast_started(&ws, total_secs);
                }
                tray::update_menu_items(&tray, true, false);
            }

            TimerEvent::Tick { elapsed_secs, total_secs } => {
                {
                    let mut s = shared.lock().unwrap();
                    s.elapsed_secs = elapsed_secs;
                    s.is_running = true;
                    s.is_paused = false;
                }
                let _ = app.emit(
                    "timer:tick",
                    serde_json::json!({ "elapsed_secs": elapsed_secs, "total_secs": total_secs }),
                );

                // --- Tick sound ---
                let rt = sequence.lock().unwrap().current_round.as_str().to_string();
                if let Some(audio) = app.try_state::<Arc<AudioManager>>() {
                    if audio.tick_enabled_for(&rt) {
                        audio.play_cue(AudioCue::Tick);
                    }
                }

                // Update tray arc �?throttle to 1% visual change.
                let progress = if total_secs > 0 {
                    elapsed_secs as f32 / total_secs as f32
                } else {
                    0.0
                };
                if (progress - last_tray_progress).abs() >= 0.01 {
                    tray::update_icon(&tray, &rt, false, progress);
                    last_tray_progress = progress;
                }
            }

            TimerEvent::Complete { skipped: was_skipped } => {
                let completed_round = sequence.lock().unwrap().current_round.as_str().to_string();
                log::info!(
                    "[timer] round complete type={completed_round} skipped={was_skipped}"
                );

                // --- Session recording: mark the completed round ---
                if let Some(session_id) = current_session_id.take() {
                    if let Ok(conn) = db.lock() {
                        if let Err(e) = queries::complete_session(&conn, session_id, !was_skipped) {
                            log::error!("[timer] failed to complete session {session_id}: {e}");
                        }
                    }
                    // 一轮结束意味着数据有更新，触发云同步（未启用时内部直接返回�?
                    if let Some(state) = app.try_state::<DbState>() {
                        crate::commands::trigger_sync_after_write(state.inner().clone());
                    }
                }

                // Advance sequence.
                let (next_round, next_duration, auto_start_work, auto_start_break) = {
                    let mut seq = sequence.lock().unwrap();
                    let s = settings.lock().unwrap();
                    let (rt, dur) = seq.advance(&s);
                    (rt, dur, s.auto_start_work, s.auto_start_break)
                };

                // Reset shared state for the new round.
                {
                    let mut s = shared.lock().unwrap();
                    s.elapsed_secs = 0;
                    s.is_running = false;
                    s.is_paused = false;
                }

                // Arm the next round's duration without risking a late
                // reconfigure that kicks a freshly-started timer back to Idle.
                engine.send(TimerCommand::Prime {
                    duration_secs: next_duration,
                });

                // Emit round-change with the new snapshot.
                let snapshot = build_snapshot(&sequence, &settings, &shared, &db);
                let _ = app.emit("timer:round-change", snapshot);

                // Desktop notifications are dispatched by the frontend via the
                // notification_show command after receiving the timer:round-change
                // event, so translated strings can be used.

                // Audio alert for the new round.
                if let Some(audio) = app.try_state::<Arc<AudioManager>>() {
                    let cue = match next_round {
                        RoundType::Work => AudioCue::WorkAlert,
                        RoundType::ShortBreak => AudioCue::ShortBreakAlert,
                        RoundType::LongBreak => AudioCue::LongBreakAlert,
                    };
                    audio.play_cue(cue);
                }

                // Lower-priority-during-breaks: when always_on_top is on and
                // break_always_on_top is enabled, disable always-on-top for
                // breaks and restore it when work resumes.
                let (always_on_top, break_always_on_top) = {
                    let s = settings.lock().unwrap();
                    (s.always_on_top, s.break_always_on_top)
                };
                if always_on_top {
                    if let Some(window) = app.get_webview_window("main") {
                        let is_break = next_round != RoundType::Work;
                        let _ = window.set_always_on_top(!(break_always_on_top && is_break));
                    }
                }

                // Update tray to reflect new round type and reset progress.
                // Use -1.0 (same as initialisation and Reset) so the very
                // first tick of the new round always passes the �?% threshold,
                // regardless of how long the round is.  Using 0.0 here caused
                // a �?5-second blank period before the arc started animating.
                let rt = sequence.lock().unwrap().current_round.as_str().to_string();
                tray::update_icon(&tray, &rt, false, 0.0);
                last_tray_progress = -1.0;

                // Broadcast round-change to any connected WebSocket clients.
                if let Some(ws) = app.try_state::<Arc<WsState>>() {
                    let snap = build_snapshot(&sequence, &settings, &shared, &db);
                    websocket::broadcast_round_change(&ws, snap);
                }

                // Auto-start if configured.
                // 强提醒开启时，下一个番茄必须手动开始（建立「该工作了」的行为关联）�?
                let require_manual_work = {
                    let s = settings.lock().unwrap();
                    s.reminder_enabled && s.reminder_require_manual_work
                };
                // 用户已从强提醒里明确要求立即开始：跳过休息时也照办�?
                let forced_work = {
                    let mut s = shared.lock().unwrap();
                    let forced = s.force_work && next_round == RoundType::Work;
                    if forced {
                        s.force_work = false;
                    }
                    forced
                };
                let should_auto = forced_work
                    || match next_round {
                        RoundType::Work => auto_start_work && !require_manual_work,
                        _ => auto_start_break,
                    };
                if should_auto {
                    log::debug!("[timer] auto-starting {}", next_round.as_str());
                    if next_round == RoundType::Work && !forced_work {
                        crate::focus::request(&app, false);
                    } else if forced_work {
                        let at = shared.lock().unwrap().focus_started_at.take();
                        let elapsed_secs = match (at, crate::tempo::now()) {
                            (Some(at), Ok(now)) => now.saturating_sub(at).min(u32::MAX as u64) as u32,
                            (_, Err(e)) => {
                                log::error!("[tempo] cannot determine start offset: {e}");
                                0
                            }
                            (None, _) => {
                                log::error!("[tempo] missing confirmed focus start timestamp");
                                0
                            }
                        };
                        engine.send(TimerCommand::StartFrom { elapsed_secs });
                    } else {
                        engine.send(TimerCommand::Start);
                    }
                } else {
                    // Timer is idle waiting for the user to start the new round.
                    // Reset the tray menu to "Start" so it doesn't keep showing
                    // "Pause" from the round that just completed.
                    tray::update_menu_items(&tray, false, false);
                }

                // 工作段自然结束（非手动跳过）：触发结束强提醒�?
                if completed_round == RoundType::Work.as_str() && !was_skipped {
                    let s = settings.lock().unwrap().clone();
                    crate::reminder::on_work_completed(&app, &s);
                }
            }

            TimerEvent::Paused { elapsed_secs } => {
                log::info!("[timer] paused elapsed={elapsed_secs}s");
                {
                    let mut s = shared.lock().unwrap();
                    s.is_running = false;
                    s.is_paused = true;
                    s.elapsed_secs = elapsed_secs;
                }
                let _ = app.emit("timer:paused", serde_json::json!({ "elapsed_secs": elapsed_secs }));
                if let Some(ws) = app.try_state::<Arc<WsState>>() {
                    websocket::broadcast_paused(&ws, elapsed_secs);
                }

                // Show pause bars in tray.
                let rt = sequence.lock().unwrap().current_round.as_str().to_string();
                let total = {
                    let seq = sequence.lock().unwrap();
                    let s = settings.lock().unwrap();
                    seq.current_duration_secs(&s)
                };
                let progress = if total > 0 { elapsed_secs as f32 / total as f32 } else { 0.0 };
                tray::update_icon(&tray, &rt, true, progress);
                tray::update_menu_items(&tray, false, true);
                let reminder_settings = settings.lock().unwrap().clone();
                crate::reminder::on_timer_paused(&app, &reminder_settings);
            }

            TimerEvent::Resumed { elapsed_secs } => {
                log::info!("[timer] resumed elapsed={elapsed_secs}s");
                {
                    let mut s = shared.lock().unwrap();
                    s.is_running = true;
                    s.is_paused = false;
                }
                let is_work = sequence.lock().unwrap().current_round == RoundType::Work;
                crate::reminder::on_timer_resumed(&app, is_work);
                let _ = app.emit("timer:resumed", serde_json::json!({ "elapsed_secs": elapsed_secs }));
                if let Some(ws) = app.try_state::<Arc<WsState>>() {
                    websocket::broadcast_resumed(&ws, elapsed_secs);
                }

                // Restore arc in tray.
                let rt = sequence.lock().unwrap().current_round.as_str().to_string();
                let total = {
                    let seq = sequence.lock().unwrap();
                    let s = settings.lock().unwrap();
                    seq.current_duration_secs(&s)
                };
                let progress = if total > 0 { elapsed_secs as f32 / total as f32 } else { 0.0 };
                tray::update_icon(&tray, &rt, false, progress);
                last_tray_progress = progress;
                tray::update_menu_items(&tray, true, false);
            }

            TimerEvent::Reset => {
                log::debug!("[timer] idle");
                // Abandon the active session (leave DB row as-is).
                current_session_id = None;
                // 用户主动重置：结束强提醒窗口�?
                crate::reminder::end(&app);

                {
                    let mut s = shared.lock().unwrap();
                    s.elapsed_secs = 0;
                    s.is_running = false;
                    s.is_paused = false;
                    s.force_work = false;
                }
                let reminder_settings = settings.lock().unwrap().clone();
                crate::reminder::start_idle_loop(&app, &reminder_settings);
                let snapshot = build_snapshot(&sequence, &settings, &shared, &db);
                let _ = app.emit("timer:reset", snapshot);
                if let Some(ws) = app.try_state::<Arc<WsState>>() {
                    websocket::broadcast_reset(&ws);
                }

                // Prime the engine with the current round's duration so the
                // next Start uses the correct (possibly settings-updated)
                // total. Using the lighter-weight command here avoids a race
                // where a fast user click on Start is immediately clobbered by
                // a late follow-up duration update.
                let duration = {
                    let seq = sequence.lock().unwrap();
                    let s = settings.lock().unwrap();
                    seq.current_duration_secs(&s)
                };
                engine.send(TimerCommand::Prime { duration_secs: duration });

                // Reset tray to idle (empty arc).
                let rt = sequence.lock().unwrap().current_round.as_str().to_string();
                tray::update_icon(&tray, &rt, false, 0.0);
                last_tray_progress = -1.0;
                tray::update_menu_items(&tray, false, false);
            }

            TimerEvent::Suspended { elapsed_secs } => {
                log::info!("[timer] suspended by system elapsed={elapsed_secs}s");
                {
                    let mut s = shared.lock().unwrap();
                    s.is_running = false;
                    s.is_paused = true;
                    s.elapsed_secs = elapsed_secs;
                }
                let _ = app.emit(
                    "timer:suspended",
                    serde_json::json!({ "elapsed_secs": elapsed_secs }),
                );

                // Show pause bars while suspended.
                let rt = sequence.lock().unwrap().current_round.as_str().to_string();
                let total = {
                    let seq = sequence.lock().unwrap();
                    let s = settings.lock().unwrap();
                    seq.current_duration_secs(&s)
                };
                let progress = if total > 0 { elapsed_secs as f32 / total as f32 } else { 0.0 };
                tray::update_icon(&tray, &rt, true, progress);
            }
        }
    }
}

fn build_snapshot(
    sequence: &Arc<Mutex<SequenceState>>,
    settings: &Arc<Mutex<Settings>>,
    shared: &Arc<Mutex<TimerShared>>,
    db: &DbState,
) -> TimerSnapshot {
    let seq = sequence.lock().unwrap();
    let s = settings.lock().unwrap();
    let sh = shared.lock().unwrap();

    TimerSnapshot {
        round_type: seq.current_round.as_str().to_string(),
        previous_round_type: seq.previous_round.map(|r| r.as_str().to_string()).unwrap_or_default(),
        elapsed_secs: sh.elapsed_secs,
        total_secs: seq.current_duration_secs(&s),
        is_running: sh.is_running,
        is_paused: sh.is_paused,
        work_round_number: seq.work_round_number,
        work_rounds_total: seq.work_rounds_total,
        session_work_count: seq.session_work_count,
        completed_today: completed_today(db),
    }
}

/// 今天真实完成的番茄数（跳�?重置不计入）�?
///
/// 计时页显示的番茄数必须与历史统计一致，因此统一从数据库读，
/// 而不是用内存里的轮次计数（轮次在跳过时也会递增）�?
fn completed_today(db: &DbState) -> u32 {
    let Ok(conn) = db.lock() else {
        return 0;
    };
    queries::get_daily_stats(&conn)
        .map(|s| s.rounds)
        .unwrap_or(0)
}

#[cfg(test)]
mod recording_tests {
    use super::*;

    fn database() -> DbState {
        let conn = rusqlite::Connection::open_in_memory().unwrap();
        crate::db::migrations::run(&conn).unwrap();
        Arc::new(Mutex::new(conn))
    }

    #[test]
    fn delayed_focus_starts_record_each_round_without_a_first_second_tick() {
        let db = database();
        let (handle, rx) = engine::spawn(5, Duration::from_millis(5));
        for initial in [0, 1, 3, 4] {
            handle.send(TimerCommand::StartFrom { elapsed_secs: initial });
            let mut id = None;
            loop {
                match rx.recv_timeout(Duration::from_secs(2)).unwrap() {
                    TimerEvent::Started { total_secs, elapsed_secs } => {
                        id = Some(record_started_session(&db, "work", total_secs, elapsed_secs).unwrap());
                        let start: i64 = db.lock().unwrap().query_row(
                            "SELECT started_at FROM sessions WHERE id=?1", [id.unwrap()], |r| r.get(0),
                        ).unwrap();
                        assert!((queries::unix_now() - start - i64::from(initial)).abs() <= 1);
                    }
                    TimerEvent::Complete { skipped } => {
                        queries::complete_session(&db.lock().unwrap(), id.unwrap(), !skipped).unwrap();
                        break;
                    }
                    _ => {}
                }
            }
        }
        handle.send(TimerCommand::Shutdown);
        assert_eq!(completed_today(&db), 4);
        let conn = db.lock().unwrap();
        assert_eq!(queries::get_all_time_stats(&conn).unwrap().total_work_sessions, 4);
        assert_eq!(queries::get_daily_stats(&conn).unwrap().by_hour.iter().sum::<u32>(), 4);
    }

    #[test]
    fn immediate_pause_resume_keeps_one_session_and_skip_reset_do_not_count() {
        let db = database();
        let (handle, rx) = engine::spawn(20, Duration::from_millis(50));
        handle.send(TimerCommand::StartFrom { elapsed_secs: 3 });
        let TimerEvent::Started { total_secs, elapsed_secs } = rx.recv_timeout(Duration::from_secs(2)).unwrap()
            else { panic!("expected start"); };
        let id = record_started_session(&db, "work", total_secs, elapsed_secs).unwrap();
        handle.send(TimerCommand::Pause);
        while !matches!(rx.recv_timeout(Duration::from_secs(2)).unwrap(), TimerEvent::Paused { .. }) {}
        handle.send(TimerCommand::Resume);
        assert!(matches!(rx.recv_timeout(Duration::from_secs(2)).unwrap(), TimerEvent::Resumed { .. }));
        handle.send(TimerCommand::Skip);
        while !matches!(rx.recv_timeout(Duration::from_secs(2)).unwrap(), TimerEvent::Complete { skipped: true }) {}
        queries::complete_session(&db.lock().unwrap(), id, false).unwrap();
        handle.send(TimerCommand::Start);
        let TimerEvent::Started { total_secs, elapsed_secs } = rx.recv_timeout(Duration::from_secs(2)).unwrap()
            else { panic!("expected new start"); };
        record_started_session(&db, "work", total_secs, elapsed_secs).unwrap();
        handle.send(TimerCommand::Reset);
        while !matches!(rx.recv_timeout(Duration::from_secs(2)).unwrap(), TimerEvent::Reset) {}
        handle.send(TimerCommand::Shutdown);
        assert_eq!(completed_today(&db), 0);
        assert_eq!(queries::get_all_time_stats(&db.lock().unwrap()).unwrap().total_work_sessions, 2);
    }
}
