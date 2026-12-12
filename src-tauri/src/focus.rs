use std::sync::Mutex;

use rusqlite::{Connection, OptionalExtension};
use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, State};

use crate::{db::DbState, settings, timer::TimerController};

#[derive(Clone, Serialize)]
pub struct FocusTaskSnapshot {
    pub required: bool,
    pub task: String,
    pub issue: String,
    pub active_task: String,
    pub active_issue: String,
}

pub struct FocusTaskState {
    inner: Mutex<Inner>,
}

struct Inner {
    last_task: String,
    last_issue: String,
    active_task: String,
    active_issue: String,
    pending: Option<bool>,
    submitting: bool,
    started_at: Option<u64>,
}

impl FocusTaskState {
    pub fn load(conn: &Connection) -> rusqlite::Result<Self> {
        let last_task = conn
            .query_row("SELECT value FROM settings WHERE key = 'focus_top1'", [], |row| row.get(0))
            .optional()?
            .unwrap_or_default();
        let last_issue = conn.query_row("SELECT value FROM settings WHERE key = 'focus_jira_issue'", [], |row| row.get(0))
            .optional()?.unwrap_or_default();
        Ok(Self { inner: Mutex::new(Inner {
            last_task, last_issue, active_task: String::new(), active_issue: String::new(),
            pending: None, submitting: false, started_at: None,
        }) })
    }

    fn begin(&self, task: &str, issue: &str) -> Result<(bool, u64, String, String), String> {
        let task = task.trim();
        if task.is_empty() {
            log::warn!("[focus] rejected empty Top1 task");
            return Err("Top1 task is required".into());
        }
        let issue = crate::tempo::validate_issue(issue).map_err(|e| {
            log::warn!("[focus] rejected invalid Jira issue");
            e
        })?;
        let mut inner = self.inner.lock().map_err(|e| e.to_string())?;
        if inner.submitting { return Err("Focus submission is already in progress".into()); }
        let force_work = inner.pending.ok_or("No focus start is pending")?;
        let at = match inner.started_at { Some(at) => at, None => crate::tempo::now()? };
        inner.started_at = Some(at);
        inner.submitting = true;
        Ok((force_work, at, task.into(), issue))
    }

    fn save_draft(&self, db: &DbState, task: &str, issue: &str) -> Result<(), String> {
        let mut conn = db.lock().map_err(|e| e.to_string())?;
        let tx = conn.transaction().map_err(|e| e.to_string())?;
        settings::save_setting(&tx, "focus_top1", task).map_err(|e| e.to_string())?;
        settings::save_setting(&tx, "focus_jira_issue", issue).map_err(|e| e.to_string())?;
        tx.commit().map_err(|e| e.to_string())?;
        let mut inner = self.inner.lock().map_err(|e| e.to_string())?;
        inner.last_task = task.into();
        inner.last_issue = issue.into();
        Ok(())
    }

    fn finish(&self, start: impl FnOnce(bool) -> Result<(), String>) -> Result<bool, String> {
        let mut inner = self.inner.lock().map_err(|e| e.to_string())?;
        let force_work = inner.pending.ok_or("No focus start is pending")?;
        start(force_work)?;
        inner.active_task = inner.last_task.clone();
        inner.active_issue = inner.last_issue.clone();
        inner.pending = None;
        inner.started_at = None;
        Ok(force_work)
    }

    fn snapshot(&self) -> Result<FocusTaskSnapshot, String> {
        let inner = self.inner.lock().map_err(|e| e.to_string())?;
        Ok(FocusTaskSnapshot { required: inner.pending.is_some(), task: inner.last_task.clone(), issue: inner.last_issue.clone(),
            active_task: inner.active_task.clone(), active_issue: inner.active_issue.clone() })
    }

    pub fn clear_idle_journal(&self, db: &DbState) -> Result<(), String> {
        let mut inner = self.inner.lock().map_err(|e| e.to_string())?;
        if inner.submitting { return Err("A focus submission is in progress".into()); }
        log::warn!("[tempo] user cleared submission lock after manual verification");
        crate::tempo::clear_journal(db)?;
        inner.started_at = None;
        Ok(())
    }
}

pub fn cancel_request(app: &AppHandle) -> Result<(), String> {
    let state = app.state::<FocusTaskState>();
    {
        let mut inner = state.inner.lock().map_err(|e| e.to_string())?;
        if inner.submitting { return Err("Tempo submission is in progress; wait for the result".into()); }
        inner.pending = None;
        inner.started_at = None;
    }
    app.emit_to("main", "focus:task-required", state.snapshot()?).map_err(|e| e.to_string())
}

pub fn reset_task(app: &AppHandle) -> Result<(), String> {
    let state = app.state::<FocusTaskState>();
    {
        let mut inner = state.inner.lock().map_err(|e| e.to_string())?;
        if inner.submitting { return Err("Tempo submission is in progress".into()); }
        inner.last_task.clear();
        inner.last_issue.clear();
        inner.active_task.clear();
        inner.active_issue.clear();
        inner.pending = None;
        inner.started_at = None;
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
            inner.started_at = None;
        }
        FocusTaskSnapshot { required: true, task: inner.last_task.clone(), issue: inner.last_issue.clone(),
            active_task: inner.active_task.clone(), active_issue: inner.active_issue.clone() }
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

#[derive(Serialize)]
pub struct FocusStartResult {
    warning: Option<String>,
    worklog_id: Option<u64>,
}

struct SubmissionGuard<'a>(&'a FocusTaskState);
impl Drop for SubmissionGuard<'_> {
    fn drop(&mut self) {
        match self.0.inner.lock() {
            Ok(mut inner) => inner.submitting = false,
            Err(e) => log::error!("[focus] failed to release submission guard: {e}"),
        }
    }
}

fn submission_policy(require_success: bool, result: Result<u64, String>)
    -> Result<FocusStartResult, String>
{
    match result {
        Ok(id) => Ok(FocusStartResult { warning: None, worklog_id: Some(id) }),
        Err(error) => {
            log::warn!("[tempo] {error}");
            if require_success { Err(error) }
            else { Ok(FocusStartResult { warning: Some(error), worklog_id: None }) }
        }
    }
}

#[tauri::command]
pub async fn focus_task_confirm(
    task: String,
    issue: String,
    app: AppHandle,
    state: State<'_, FocusTaskState>,
    db: State<'_, DbState>,
    timer: State<'_, TimerController>,
) -> Result<FocusStartResult, String> {
    let (force_work, previous_at, task, issue) = state.begin(&task, &issue)?;
    let _guard = SubmissionGuard(&state);
    let started_at = if crate::tempo::has_journal(&db)? { previous_at } else { crate::tempo::now()? };
    state.inner.lock().map_err(|e| e.to_string())?.started_at = Some(started_at);
    let snapshot = timer.get_snapshot();
    if !force_work && (snapshot.round_type != "work" || snapshot.is_running || snapshot.is_paused) {
        log::warn!("[focus] timer changed while task prompt was open");
        return Err("Timer changed; cancel and start focus again".into());
    }
    state.save_draft(&db, &task, &issue)?;
    let cfg = crate::tempo::load_config(&db)?;
    let mut warning = None;
    let mut worklog_id = None;
    if cfg.enabled || cfg.require_success {
        let duration_secs = {
            let settings = app.state::<crate::settings::SettingsState>();
            let settings = settings.lock().map_err(|e| e.to_string())?;
            settings.time_work_secs.checked_add(settings.time_short_break_secs)
                .ok_or("Worklog duration exceeds supported range")?
        };
        let result = crate::tempo::submit(&db, &cfg, &task, &issue, started_at, duration_secs).await;
        if result.is_err() && !crate::tempo::has_journal(&db)? {
            state.inner.lock().map_err(|e| e.to_string())?.started_at = None;
        }
        let result = submission_policy(cfg.require_success, result)?;
        worklog_id = result.worklog_id;
        warning = result.warning;
    }
    // The prompt can span a network request; validate again before starting.
    let snapshot = timer.get_snapshot();
    if !force_work && (snapshot.round_type != "work" || snapshot.is_running || snapshot.is_paused) {
        return Err("Timer changed; verify any submitted Tempo worklog before restarting".into());
    }
    state.finish(|force| timer.start_confirmed_work(force, started_at))?;
    if worklog_id.is_some() {
        if let Err(e) = crate::tempo::clear_journal(&db) {
            log::error!("[tempo] failed to release confirmed journal: {e}");
            warning = Some("Worklog submitted and timer started, but journal cleanup failed; verify Tempo before next submission".into());
        }
    }
    if let Err(e) = app.emit_to("main", "focus:task-required", state.snapshot()?) {
        log::error!("[focus] timer started but prompt event failed: {e}");
    }
    Ok(FocusStartResult { warning, worklog_id })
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
        let (_, state) = setup();
        state.inner.lock().unwrap().pending = Some(true);
        assert!(state.begin(" \n\t\u{3000}", "ABC-123").is_err());
        assert!(state.begin("Task", "").is_err());
        assert!(state.snapshot().unwrap().required);
        assert!(state.snapshot().unwrap().task.is_empty());
    }

    #[test]
    fn confirmed_task_is_trimmed_and_persists_for_next_start() {
        let (conn, state) = setup();
        state.inner.lock().unwrap().pending = Some(true);
        let (_, _, task, issue) = state.begin("  Finish report  ", " abc-123 ").unwrap();
        state.save_draft(&conn, &task, &issue).unwrap();
        assert!(state.finish(|_| Ok(())).unwrap());
        drop(SubmissionGuard(&state));
        assert!(!state.snapshot().unwrap().required);
        let reloaded = FocusTaskState::load(&conn.lock().unwrap()).unwrap();
        assert_eq!(reloaded.snapshot().unwrap().task, "Finish report");
        assert_eq!(reloaded.snapshot().unwrap().issue, "ABC-123");
        assert_eq!(state.snapshot().unwrap().active_task, "Finish report");
        assert_eq!(state.snapshot().unwrap().active_issue, "ABC-123");
        reloaded.inner.lock().unwrap().pending = Some(false);
        reloaded.begin("Finish report", "ABC-123").unwrap();
        assert!(!reloaded.finish(|_| Ok(())).unwrap());
    }

    #[test]
    fn confirmation_without_start_request_is_rejected() {
        let (_, state) = setup();
        assert!(state.begin("Task", "ABC-123").is_err());
        assert!(state.snapshot().unwrap().task.is_empty());
    }

    #[test]
    fn failed_start_keeps_request_available_for_retry() {
        let (_, state) = setup();
        state.inner.lock().unwrap().pending = Some(false);
        state.begin("Task", "ABC-123").unwrap();
        assert!(state.begin("Task", "ABC-123").is_err());
        assert!(state.finish(|_| Err("Round changed".into())).is_err());
        assert!(state.snapshot().unwrap().required);
        drop(SubmissionGuard(&state));
        state.begin("Task", "ABC-123").unwrap();
        assert!(!state.finish(|_| Ok(())).unwrap());
    }

    #[test]
    fn tempo_failure_warns_by_default_but_strict_mode_requires_success() {
        let result = submission_policy(false, Err("Network failed".into())).unwrap();
        assert_eq!(result.warning.as_deref(), Some("Network failed"));
        assert!(result.worklog_id.is_none());
        assert!(submission_policy(true, Err("Network failed".into())).is_err());
        let result = submission_policy(true, Ok(42)).unwrap();
        assert_eq!(result.worklog_id, Some(42));
        assert!(result.warning.is_none());
    }

    #[test]
    fn failed_new_task_does_not_replace_active_focus() {
        let (db, state) = setup();
        state.inner.lock().unwrap().pending = Some(true);
        state.begin("Original", "ABC-1").unwrap();
        state.save_draft(&db, "Original", "ABC-1").unwrap();
        state.finish(|_| Ok(())).unwrap();
        drop(SubmissionGuard(&state));
        state.inner.lock().unwrap().pending = Some(true);
        state.begin("Draft", "ABC-2").unwrap();
        state.save_draft(&db, "Draft", "ABC-2").unwrap();
        assert!(state.finish(|_| Err("Cannot start".into())).is_err());
        let snapshot = state.snapshot().unwrap();
        assert_eq!(snapshot.task, "Draft");
        assert_eq!(snapshot.active_task, "Original");
        assert_eq!(snapshot.active_issue, "ABC-1");
    }
}
