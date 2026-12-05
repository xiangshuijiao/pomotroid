use std::sync::Mutex;

use rusqlite::{Connection, OptionalExtension};
use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, State};

use crate::{db::DbState, settings, timer::TimerController};

#[derive(Clone, Serialize)]
pub struct FocusTaskSnapshot {
    pub required: bool,
    pub task: String,
}

pub struct FocusTaskState {
    inner: Mutex<Inner>,
}

struct Inner {
    last_task: String,
    pending: Option<bool>,
}

impl FocusTaskState {
    pub fn load(conn: &Connection) -> rusqlite::Result<Self> {
        let last_task = conn
            .query_row("SELECT value FROM settings WHERE key = 'focus_top1'", [], |row| row.get(0))
            .optional()?
            .unwrap_or_default();
        Ok(Self { inner: Mutex::new(Inner { last_task, pending: None }) })
    }

    fn confirm(
        &self,
        task: &str,
        db: &DbState,
        start: impl FnOnce(bool) -> Result<(), String>,
    ) -> Result<bool, String> {
        let task = task.trim();
        if task.is_empty() {
            log::warn!("[focus] rejected empty Top1 task");
            return Err("Top1 task is required".into());
        }
        let mut inner = self.inner.lock().map_err(|e| e.to_string())?;
        let force_work = inner.pending.ok_or("No focus start is pending")?;
        {
            let conn = db.lock().map_err(|e| e.to_string())?;
            settings::save_setting(&conn, "focus_top1", task).map_err(|e| {
                log::error!("[focus] failed to save Top1 task: {e}");
                e.to_string()
            })?;
        }
        inner.last_task = task.to_owned();
        start(force_work)?;
        inner.pending = None;
        Ok(force_work)
    }

    fn snapshot(&self) -> Result<FocusTaskSnapshot, String> {
        let inner = self.inner.lock().map_err(|e| e.to_string())?;
        Ok(FocusTaskSnapshot { required: inner.pending.is_some(), task: inner.last_task.clone() })
    }

    fn pending_mode(&self) -> Result<bool, String> {
        self.inner.lock().map_err(|e| e.to_string())?.pending.ok_or("No focus start is pending".into())
    }
}

pub fn cancel_request(app: &AppHandle) -> Result<(), String> {
    let state = app.state::<FocusTaskState>();
    state.inner.lock().map_err(|e| e.to_string())?.pending = None;
    app.emit_to("main", "focus:task-required", state.snapshot()?).map_err(|e| e.to_string())
}

pub fn reset_task(app: &AppHandle) -> Result<(), String> {
    let state = app.state::<FocusTaskState>();
    {
        let mut inner = state.inner.lock().map_err(|e| e.to_string())?;
        inner.last_task.clear();
        inner.pending = None;
    }
    app.emit_to("main", "focus:task-required", state.snapshot()?).map_err(|e| e.to_string())
}

pub fn request(app: &AppHandle, force_work: bool) {
    let state = app.state::<FocusTaskState>();
    let snapshot = {
        let mut inner = match state.inner.lock() {
            Ok(inner) => inner,
            Err(e) => {
                log::error!("[focus] cannot request task: {e}");
                return;
            }
        };
        if inner.pending.is_none() {
            inner.pending = Some(force_work);
        }
        FocusTaskSnapshot { required: true, task: inner.last_task.clone() }
    };
    if let Err(e) = app.emit_to("main", "focus:task-required", snapshot) {
        log::error!("[focus] failed to show task prompt: {e}");
    }
    crate::floating::focus_main(app);
}

#[tauri::command]
pub fn focus_task_get(state: State<'_, FocusTaskState>) -> Result<FocusTaskSnapshot, String> {
    state.snapshot()
}

#[tauri::command]
pub fn focus_task_cancel(app: AppHandle) -> Result<(), String> {
    cancel_request(&app)
}

#[tauri::command(async)]
pub fn focus_task_confirm(
    task: String,
    app: AppHandle,
    state: State<'_, FocusTaskState>,
    db: State<'_, DbState>,
    timer: State<'_, TimerController>,
) -> Result<(), String> {
    let force_work = state.pending_mode()?;
    let snapshot = timer.get_snapshot();
    if !force_work && (snapshot.round_type != "work" || snapshot.is_running || snapshot.is_paused) {
        log::warn!("[focus] timer changed while task prompt was open");
        return Err("Timer changed; cancel and start focus again".into());
    }
    state.confirm(&task, &db, |force_work| timer.start_confirmed_work(force_work))?;
    app.emit_to("main", "focus:task-required", state.snapshot()?).map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn setup() -> (DbState, FocusTaskState) {
        let conn = Connection::open_in_memory().unwrap();
        crate::db::migrations::run(&conn).unwrap();
        let state = FocusTaskState::load(&conn).unwrap();
        (std::sync::Arc::new(Mutex::new(conn)), state)
    }

    #[test]
    fn empty_task_cannot_confirm_or_consume_start() {
        let (conn, state) = setup();
        state.inner.lock().unwrap().pending = Some(true);
        assert!(state.confirm(" \n\t\u{3000}", &conn, |_| panic!("must not start")).is_err());
        assert!(state.snapshot().unwrap().required);
        assert!(state.snapshot().unwrap().task.is_empty());
    }

    #[test]
    fn confirmed_task_is_trimmed_and_persists_for_next_start() {
        let (conn, state) = setup();
        state.inner.lock().unwrap().pending = Some(true);
        assert!(state.confirm("  Finish report  ", &conn, |_| Ok(())).unwrap());
        assert!(!state.snapshot().unwrap().required);
        let reloaded = FocusTaskState::load(&conn.lock().unwrap()).unwrap();
        assert_eq!(reloaded.snapshot().unwrap().task, "Finish report");
        reloaded.inner.lock().unwrap().pending = Some(false);
        assert!(!reloaded.confirm("Finish report", &conn, |_| Ok(())).unwrap());
    }

    #[test]
    fn confirmation_without_start_request_is_rejected() {
        let (conn, state) = setup();
        assert!(state.confirm("Task", &conn, |_| panic!("must not start")).is_err());
        assert!(state.snapshot().unwrap().task.is_empty());
    }

    #[test]
    fn failed_start_keeps_request_available_for_retry() {
        let (conn, state) = setup();
        state.inner.lock().unwrap().pending = Some(false);
        assert!(state.confirm("Task", &conn, |_| Err("Round changed".into())).is_err());
        assert!(state.snapshot().unwrap().required);
        assert!(!state.confirm("Task", &conn, |_| Ok(())).unwrap());
    }
}
