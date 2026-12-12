use std::time::{Duration, SystemTime, UNIX_EPOCH};

use reqwest::{redirect::Policy, Client, Url};
use rusqlite::OptionalExtension;
use serde::{Deserialize, Serialize};
use tauri::{Manager, State};

use crate::{db::DbState, settings};

const API: &str = "https://api.tempo.io/4";
const CONFIG_KEY: &str = "tempo_local_config";
const JOURNAL_KEY: &str = "tempo_submission_journal";

#[derive(Clone, Default, Deserialize, Serialize)]
pub struct TempoConfig {
    pub enabled: bool,
    pub require_success: bool,
    #[serde(default)]
    pub account_id: String,
    pub token: String,
    pub jira_url: String,
    pub jira_email: String,
    pub jira_token: String,
}

#[derive(Serialize)]
pub struct TempoConfigView {
    pub enabled: bool,
    pub require_success: bool,
    pub account_id: String,
    pub jira_url: String,
    pub jira_email: String,
    pub has_token: bool,
    pub has_jira_token: bool,
    pub pending_submission: bool,
}

#[derive(Clone, Deserialize, Serialize)]
struct Journal {
    task: String,
    issue: String,
    started_at: u64,
    worklog_id: Option<u64>,
    account_id: String,
    #[serde(default)]
    duration_secs: u32,
}

#[derive(Deserialize)]
struct IssueResponse {
    id: String,
}

#[derive(Deserialize)]
struct MyselfResponse {
    #[serde(rename = "accountId")]
    account_id: String,
}

#[derive(Serialize)]
pub struct JiraIssue {
    key: String,
    summary: String,
    status: String,
}

#[derive(Serialize)]
pub struct JiraIssuePage {
    issues: Vec<JiraIssue>,
    next_page_token: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct JiraSearchResponse {
    issues: Vec<JiraSearchIssue>,
    next_page_token: Option<String>,
    is_last: Option<bool>,
}

#[derive(Deserialize)]
struct JiraSearchIssue {
    key: String,
    fields: JiraSearchFields,
}

#[derive(Deserialize)]
struct JiraSearchFields {
    summary: String,
    status: JiraSearchStatus,
}

#[derive(Deserialize)]
struct JiraSearchStatus {
    name: String,
}

async fn search_my_issues_to(cfg: &TempoConfig, next_page_token: Option<&str>, jira_api: Option<&str>)
    -> Result<JiraIssuePage, String>
{
    if cfg.jira_email.trim().is_empty() || cfg.jira_token.trim().is_empty() {
        return Err("Configure Jira URL, email and Jira API Token in Jira / Tempo settings to search your tasks".into());
    }
    if next_page_token.is_some_and(|token| token.trim().is_empty()) {
        return Err("Invalid Jira pagination token; search again".into());
    }
    let url = match jira_api {
        Some(base) => format!("{base}/rest/api/3/search/jql"),
        None => jira_base(&cfg.jira_url)?.join("rest/api/3/search/jql")
            .map_err(|_| "Invalid Jira search URL")?.to_string(),
    };
    let client = Client::builder().redirect(Policy::none()).timeout(Duration::from_secs(20))
        .build().map_err(|_| "Cannot initialize Jira connection")?;
    let mut request = client.get(url)
        .basic_auth(cfg.jira_email.trim(), Some(cfg.jira_token.trim()))
        .header("Accept", "application/json")
        .query(&[
            ("jql", "assignee = currentUser() AND statusCategory != Done ORDER BY updated DESC"),
            ("fields", "summary,status"),
            ("maxResults", "50"),
        ]);
    if let Some(token) = next_page_token {
        request = request.query(&[("nextPageToken", token)]);
    }
    let response = request.send().await
        .map_err(|_| "Jira task search failed (network/timeout/TLS); you can still enter a task manually")?;
    if response.status() != reqwest::StatusCode::OK {
        return Err(format!("Jira task search failed (HTTP {}); check credentials and project permissions, or enter a task manually", response.status().as_u16()));
    }
    let result = response.json::<JiraSearchResponse>().await
        .map_err(|_| "Jira returned an invalid task search response")?;
    let next = if result.is_last == Some(true) { None } else { result.next_page_token };
    if (result.is_last == Some(false) && next.is_none())
        || next.as_deref().is_some_and(|token| token.trim().is_empty() || Some(token) == next_page_token)
    {
        return Err("Jira returned invalid pagination; search again".into());
    }
    let issues = result.issues.into_iter().map(|issue| {
        let key = validate_issue(&issue.key).map_err(|_| "Jira returned an invalid task key")?;
        let summary = issue.fields.summary.trim().to_string();
        let status = issue.fields.status.name.trim().to_string();
        if !key.contains('-') || summary.is_empty() || status.is_empty() {
            return Err("Jira returned a task without a readable key, summary or status".into());
        }
        Ok(JiraIssue { key, summary, status })
    }).collect::<Result<Vec<_>, String>>()?;
    Ok(JiraIssuePage { issues, next_page_token: next })
}

async fn resolve_account(client: &Client, cfg: &TempoConfig, jira_api: Option<&str>) -> Result<String, String> {
    if cfg.jira_email.trim().is_empty() || cfg.jira_token.trim().is_empty() {
        return Err("Configure Jira URL, email and Jira API Token to identify your account automatically".into());
    }
    let url = match jira_api {
        Some(base) => format!("{base}/rest/api/3/myself"),
        None => jira_base(&cfg.jira_url)?.join("rest/api/3/myself")
            .map_err(|_| "Invalid Jira identity URL")?.to_string(),
    };
    let response = client.get(url).basic_auth(cfg.jira_email.trim(), Some(cfg.jira_token.trim()))
        .header("Accept", "application/json").send().await
        .map_err(|_| "Jira account lookup failed (network/timeout/TLS); no worklog submitted")?;
    if response.status() != reqwest::StatusCode::OK {
        return Err(format!("Jira account lookup failed (HTTP {}); check Jira credentials", response.status().as_u16()));
    }
    let account = response.json::<MyselfResponse>().await
        .map_err(|_| "Invalid Jira account response")?.account_id;
    if account.trim().is_empty() { return Err("Jira did not return an accountId".into()); }
    Ok(account)
}

#[derive(Deserialize)]
struct WorklogResponse {
    #[serde(rename = "tempoWorklogId")]
    id: u64,
}

fn read_value(db: &DbState, key: &str) -> Result<Option<String>, String> {
    db.lock().map_err(|e| e.to_string())?
        .query_row("SELECT value FROM settings WHERE key = ?1", [key], |r| r.get(0))
        .optional().map_err(|e| e.to_string())
}

fn save_value(db: &DbState, key: &str, value: &str) -> Result<(), String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    settings::save_setting(&conn, key, value)
        .map_err(|e| e.to_string())
}

pub fn has_journal(db: &DbState) -> Result<bool, String> {
    Ok(read_value(db, JOURNAL_KEY)?.is_some())
}

pub fn load_config(db: &DbState) -> Result<TempoConfig, String> {
    match read_value(db, CONFIG_KEY)? {
        Some(value) => serde_json::from_str(&value).map_err(|_| "Invalid local Tempo configuration".into()),
        None => Ok(TempoConfig::default()),
    }
}

pub fn validate_issue(value: &str) -> Result<String, String> {
    let issue = value.trim().to_ascii_uppercase();
    if issue.parse::<u64>().is_ok_and(|n| n > 0) {
        return Ok(issue);
    }
    if let Some((project, number)) = issue.rsplit_once('-') {
        if project.as_bytes().first().is_some_and(u8::is_ascii_alphabetic)
            && project.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_')
            && !number.is_empty() && number.bytes().all(|c| c.is_ascii_digit())
        {
            return Ok(issue);
        }
    }
    Err("Jira issue is required: use ABC-123 or a positive numeric issueId".into())
}

fn jira_base(value: &str) -> Result<Url, String> {
    let url = Url::parse(value.trim().trim_end_matches('/'))
        .map_err(|_| "Jira URL must be an HTTPS site URL")?;
    if url.scheme() != "https" || url.host_str().is_none() || !url.username().is_empty()
        || url.password().is_some() || url.query().is_some() || url.fragment().is_some()
        || url.path() != "/"
    {
        return Err("Jira URL must be an HTTPS site URL without credentials or a path".into());
    }
    Ok(url)
}

fn payload(task: &str, issue_id: u64, account: &str, date: &str, time: &str, duration_secs: u32) -> serde_json::Value {
    serde_json::json!({
        "issueId": issue_id, "authorAccountId": account, "startDate": date,
        "startTime": time, "timeSpentSeconds": duration_secs, "description": task,
    })
}

// Use the OS local timezone, matching the dates/times displayed by both timer UIs.
fn local_start(started_at: u64) -> Result<(String, String), String> {
    #[cfg(windows)]
    {
        use windows_sys::Win32::Foundation::{FILETIME, SYSTEMTIME};
        use windows_sys::Win32::System::Time::{FileTimeToSystemTime, SystemTimeToTzSpecificLocalTime};
        let ticks = started_at.checked_add(11_644_473_600)
            .and_then(|n| n.checked_mul(10_000_000)).ok_or("Invalid start timestamp")?;
        let file = FILETIME { dwLowDateTime: ticks as u32, dwHighDateTime: (ticks >> 32) as u32 };
        let mut utc: SYSTEMTIME = unsafe { std::mem::zeroed() };
        let mut local: SYSTEMTIME = unsafe { std::mem::zeroed() };
        if unsafe { FileTimeToSystemTime(&file, &mut utc) } == 0
            || unsafe { SystemTimeToTzSpecificLocalTime(std::ptr::null(), &utc, &mut local) } == 0
        {
            return Err("Cannot determine local start time".into());
        }
        Ok((format!("{:04}-{:02}-{:02}", local.wYear, local.wMonth, local.wDay),
            format!("{:02}:{:02}:{:02}", local.wHour, local.wMinute, local.wSecond)))
    }
    #[cfg(not(windows))]
    {
        let _ = started_at;
        Err("Tempo local-time conversion is supported on Windows and Android".into())
    }
}

pub fn now() -> Result<u64, String> {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).map_err(|e| e.to_string())
}

pub async fn submit(db: &DbState, cfg: &TempoConfig, task: &str, issue: &str, started_at: u64, duration_secs: u32)
    -> Result<u64, String>
{
    submit_to(db, cfg, task, issue, started_at, duration_secs, API, None).await
}

async fn submit_to(db: &DbState, cfg: &TempoConfig, task: &str, issue: &str, started_at: u64,
    duration_secs: u32, api: &str, jira_api: Option<&str>)
    -> Result<u64, String>
{
    if cfg.token.trim().is_empty() {
        return Err("Configure your personal Tempo Token in settings".into());
    }
    let client = Client::builder().redirect(Policy::none()).timeout(Duration::from_secs(20))
        .build().map_err(|_| "Cannot initialize Tempo connection")?;
    let account = resolve_account(&client, cfg, jira_api).await?;
    if let Some(raw) = read_value(db, JOURNAL_KEY)? {
        let journal: Journal = serde_json::from_str(&raw)
            .map_err(|_| "Invalid Tempo journal; check Tempo before clearing it in settings")?;
        return receipt(&journal, task, issue, started_at, &account, duration_secs);
    }

    let issue_id = match issue.parse::<u64>() {
        Ok(id) => id,
        Err(_) => {
            if cfg.jira_email.trim().is_empty() || cfg.jira_token.trim().is_empty() {
                return Err("For ABC-123 issues configure Jira URL, email and Jira API Token; alternatively use numeric issueId".into());
            }
            let url = jira_base(&cfg.jira_url)?.join(&format!("rest/api/3/issue/{issue}?fields=id"))
                .map_err(|_| "Invalid Jira issue URL")?;
            let response = client.get(url).basic_auth(cfg.jira_email.trim(), Some(cfg.jira_token.trim()))
                .header("Accept", "application/json").send().await
                .map_err(|_| "Jira connection failed (timeout/network/TLS); no Tempo worklog was submitted")?;
            if response.status() != reqwest::StatusCode::OK {
                return Err(format!("Jira issue lookup failed (HTTP {}); check credentials and issue permissions", response.status().as_u16()));
            }
            response.json::<IssueResponse>().await
                .map_err(|_| "Jira returned an invalid issue response")?.id
                .parse::<u64>().ok().filter(|id| *id > 0).ok_or("Jira returned an invalid numeric issueId")?
        }
    };
    let (date, time) = local_start(started_at)?;
    let mut journal = Journal { task: task.into(), issue: issue.into(), started_at, worklog_id: None,
        account_id: account.clone(), duration_secs };
    save_value(db, JOURNAL_KEY, &serde_json::to_string(&journal).map_err(|e| e.to_string())?)?;
    // The durable lock is written before POST. An ambiguous response must never cause an automatic retry.
    let response = client.post(format!("{api}/worklogs")).bearer_auth(cfg.token.trim())
        .header("Accept", "application/json")
        .json(&payload(task, issue_id, &account, &date, &time, duration_secs)).send().await
        .map_err(|_| "Tempo connection failed; the result is uncertain. Check Tempo before clearing the submission lock")?;
    if !matches!(response.status().as_u16(), 200 | 201) {
        return Err(format!("Tempo submission failed (HTTP {}); check token/permissions/required worklog attributes, then verify Tempo before clearing the submission lock", response.status().as_u16()));
    }
    let id = response.json::<WorklogResponse>().await
        .map_err(|_| "Tempo response is invalid; verify the worklog before clearing the submission lock")?.id;
    if id == 0 { return Err("Tempo returned an invalid worklog ID; verify Tempo before retrying".into()); }
    journal.worklog_id = Some(id);
    save_value(db, JOURNAL_KEY, &serde_json::to_string(&journal).map_err(|e| e.to_string())?)?;
    Ok(id)
}

fn receipt(journal: &Journal, task: &str, issue: &str, started_at: u64, account: &str, duration: u32)
    -> Result<u64, String>
{
    if journal.task == task && journal.issue == issue && journal.started_at == started_at
        && journal.account_id == account && journal.duration_secs == duration
    {
        if let Some(id) = journal.worklog_id { return Ok(id); }
    }
    Err("A previous Tempo submission needs verification. Check Tempo, then clear the submission lock in settings; no duplicate POST was sent".into())
}

pub fn clear_journal(db: &DbState) -> Result<(), String> {
    db.lock().map_err(|e| e.to_string())?
        .execute("DELETE FROM settings WHERE key = ?1", [JOURNAL_KEY]).map_err(|e| e.to_string())?;
    Ok(())
}

#[tauri::command]
pub async fn jira_search_my_issues(db: State<'_, DbState>, next_page_token: Option<String>) -> Result<JiraIssuePage, String> {
    let cfg = load_config(&db)?;
    search_my_issues_to(&cfg, next_page_token.as_deref(), None).await
}

#[tauri::command]
pub fn tempo_get_config(db: State<'_, DbState>) -> Result<TempoConfigView, String> {
    let cfg = load_config(&db)?;
    Ok(TempoConfigView {
        enabled: cfg.enabled, require_success: cfg.require_success, account_id: cfg.account_id,
        jira_url: cfg.jira_url, jira_email: cfg.jira_email, has_token: !cfg.token.is_empty(),
        has_jira_token: !cfg.jira_token.is_empty(), pending_submission: read_value(&db, JOURNAL_KEY)?.is_some(),
    })
}

#[tauri::command]
pub fn tempo_set_config(mut config: TempoConfig, db: State<'_, DbState>) -> Result<(), String> {
    config.account_id.clear();
    let previous = load_config(&db)?;
    if config.token.is_empty() { config.token = previous.token; }
    if config.jira_token.is_empty() { config.jira_token = previous.jira_token; }
    if !config.jira_url.trim().is_empty() { jira_base(&config.jira_url)?; }
    save_value(&db, CONFIG_KEY, &serde_json::to_string(&config).map_err(|e| e.to_string())?)
}

#[tauri::command]
pub fn tempo_clear_submission(app: tauri::AppHandle, db: State<'_, DbState>) -> Result<(), String> {
    app.state::<crate::focus::FocusTaskState>().clear_idle_journal(&db)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn search_uses_current_user_unfinished_filter_and_returns_readable_paginated_tasks() {
        use axum::{extract::Query, routing::get, Json, Router};
        use std::collections::HashMap;
        let app = Router::new().route("/rest/api/3/search/jql", get(
            |headers: axum::http::HeaderMap, Query(query): Query<HashMap<String, String>>| async move {
                assert_eq!(headers["authorization"], "Basic dXNlcjpqaXJh");
                assert_eq!(query["jql"], "assignee = currentUser() AND statusCategory != Done ORDER BY updated DESC");
                assert_eq!(query["fields"], "summary,status");
                assert_eq!(query["maxResults"], "50");
                if let Some(token) = query.get("nextPageToken") {
                    assert_eq!(token, "page +/=?&");
                    Json(serde_json::json!({"issues":[]}))
                } else {
                    Json(serde_json::json!({
                        "issues":[{"key":"ABC-123","fields":{"summary":"修复任务选择功能","status":{"name":"In Progress"}}}],
                        "isLast":false, "nextPageToken":"page +/=?&"
                    }))
                }
            }
        ));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let api = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap(); });
        let cfg = TempoConfig { jira_email: "user".into(), jira_token: "jira".into(), ..Default::default() };
        let first = search_my_issues_to(&cfg, None, Some(&api)).await.unwrap();
        assert_eq!(first.issues[0].key, "ABC-123");
        assert_eq!(first.issues[0].summary, "修复任务选择功能");
        assert_eq!(first.issues[0].status, "In Progress");
        assert_eq!(first.next_page_token.as_deref(), Some("page +/=?&"));
        let last = search_my_issues_to(&cfg, first.next_page_token.as_deref(), Some(&api)).await.unwrap();
        assert!(last.issues.is_empty());
        assert!(last.next_page_token.is_none());
        server.abort();
    }

    #[tokio::test]
    async fn search_reports_auth_redirect_invalid_response_and_pagination_without_leaking_body() {
        use axum::{extract::Query, routing::get, Json, Router};
        use std::{collections::HashMap, sync::{Arc, atomic::{AtomicUsize, Ordering}}};
        let count = Arc::new(AtomicUsize::new(0));
        let requests = count.clone();
        let app = Router::new().route("/rest/api/3/search/jql", get(
            move |Query(query): Query<HashMap<String, String>>| {
                requests.fetch_add(1, Ordering::SeqCst);
                async move {
                    let (status, body) = match query["nextPageToken"].as_str() {
                        "denied" => (401, serde_json::json!({"error":"SECRET_BODY"})),
                        "redirect" => (302, serde_json::json!({})),
                        "invalid" => (200, serde_json::json!({"issues":"SECRET_BODY"})),
                        "repeat" => (200, serde_json::json!({"issues":[],"isLast":false,"nextPageToken":"repeat"})),
                        "missing" => (200, serde_json::json!({"issues":[],"isLast":false})),
                        _ => (200, serde_json::json!({"issues":[{"key":"ABC-1","fields":{"summary":" ","status":{"name":"Open"}}}]})),
                    };
                    (axum::http::StatusCode::from_u16(status).unwrap(),
                        [("location", "/rest/api/3/search/jql?nextPageToken=denied")], Json(body))
                }
            }
        ));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let api = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap(); });
        let cfg = TempoConfig { jira_email: "user".into(), jira_token: "jira".into(), ..Default::default() };
        for (token, expected) in [
            ("denied", "HTTP 401"), ("redirect", "HTTP 302"), ("invalid", "invalid task search"),
            ("repeat", "pagination"), ("missing", "pagination"), ("unreadable", "readable"),
        ] {
            let error = search_my_issues_to(&cfg, Some(token), Some(&api)).await.err().unwrap();
            assert!(error.contains(expected), "{error}");
            assert!(!error.contains("SECRET_BODY"));
        }
        assert!(search_my_issues_to(&TempoConfig::default(), None, Some(&api)).await.is_err());
        assert!(search_my_issues_to(&cfg, Some(""), Some(&api)).await.is_err());
        assert_eq!(count.load(Ordering::SeqCst), 6);
        server.abort();
    }

    #[test]
    fn issue_is_required_and_accepts_key_or_positive_id() {
        assert_eq!(validate_issue(" ab_1-123 ").unwrap(), "AB_1-123");
        assert_eq!(validate_issue("123456").unwrap(), "123456");
        for invalid in ["", "0", "-1", "ABC", "ABC-1/evil", "1AB-2"] {
            assert!(validate_issue(invalid).is_err(), "{invalid}");
        }
    }

    #[test]
    fn payload_uses_configured_duration_and_keeps_start_across_midnight() {
        let body = payload("Finish report", 123, "user", "2026-12-12", "23:50:00", 2700);
        assert_eq!(body["timeSpentSeconds"], 2700);
        assert_eq!(body["startDate"], "2026-12-12");
        assert_eq!(body["startTime"], "23:50:00");
        assert_eq!(body["issueId"], 123);
        assert_eq!(body["description"], "Finish report");
    }

    #[test]
    fn jira_credentials_cannot_be_sent_to_redirects_or_embedded_urls() {
        assert!(jira_base("https://example.atlassian.net").is_ok());
        for url in ["http://example.com", "https://user:secret@example.com", "https://example.com/path", "https://example.com?x=1"] {
            assert!(jira_base(url).is_err());
        }
    }

    #[tokio::test]
    async fn durable_journal_blocks_duplicate_and_reuses_confirmed_receipt() {
        let conn = rusqlite::Connection::open_in_memory().unwrap();
        crate::db::migrations::run(&conn).unwrap();
        let db = std::sync::Arc::new(std::sync::Mutex::new(conn));
        let mut journal = Journal { task: "Task".into(), issue: "123".into(), started_at: 1,
            worklog_id: None, account_id: "test".into(), duration_secs: 2100 };
        save_value(&db, JOURNAL_KEY, &serde_json::to_string(&journal).unwrap()).unwrap();
        assert!(receipt(&journal, "Task", "123", 1, "test", 2100).unwrap_err().contains("verification"));
        journal.worklog_id = Some(42);
        save_value(&db, JOURNAL_KEY, &serde_json::to_string(&journal).unwrap()).unwrap();
        let restored: Journal = serde_json::from_str(&read_value(&db, JOURNAL_KEY).unwrap().unwrap()).unwrap();
        assert_eq!(receipt(&restored, "Task", "123", 1, "test", 2100).unwrap(), 42);
        assert!(receipt(&restored, "Other", "123", 2, "test", 2100).is_err());
        assert!(receipt(&restored, "Task", "123", 1, "other", 2100).is_err());
        assert!(receipt(&restored, "Task", "123", 1, "test", 2700).is_err());
    }

    #[tokio::test]
    async fn http_submission_uses_bearer_payload_and_never_reposts_success_or_uncertain_result() {
        use axum::{routing::{post, get}, Json, Router};
        use std::sync::{Arc, Mutex, atomic::{AtomicUsize, Ordering}};
        let count = Arc::new(AtomicUsize::new(0));
        let requests = count.clone();
        let app = Router::new().route("/worklogs", post(move |headers: axum::http::HeaderMap, Json(body): Json<serde_json::Value>| {
            let count = requests.clone();
            async move {
                let index = count.fetch_add(1, Ordering::SeqCst);
                assert_eq!(headers["authorization"], "Bearer test");
                assert_eq!(body["issueId"], 123);
                assert_eq!(body["authorAccountId"], "account");
                assert_eq!(body["timeSpentSeconds"], 2700);
                assert_eq!(body["description"], "Task");
                assert_eq!(body["startDate"].as_str().unwrap().len(), 10);
                assert_eq!(body["startTime"].as_str().unwrap().len(), 8);
                if index == 0 { Json(serde_json::json!({"tempoWorklogId":42})) }
                else { Json(serde_json::json!({"invalid":"response"})) }
            }
        })).route("/rest/api/3/myself", get(|headers: axum::http::HeaderMap| async move {
            assert_eq!(headers["authorization"], "Basic dXNlcjpqaXJh");
            Json(serde_json::json!({"accountId":"account"}))
        }));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let api = format!("http://{}", listener.local_addr().unwrap());
        let server = tokio::spawn(async move { axum::serve(listener, app).await.unwrap(); });
        let conn = rusqlite::Connection::open_in_memory().unwrap();
        crate::db::migrations::run(&conn).unwrap();
        let db = Arc::new(Mutex::new(conn));
        let cfg = TempoConfig { token: "test".into(), account_id: "wrong-manual-id".into(),
            jira_email: "user".into(), jira_token: "jira".into(), ..Default::default() };
        let at = now().unwrap();
        assert_eq!(submit_to(&db, &cfg, "Task", "123", at, 2700, &api, Some(&api)).await.unwrap(), 42);
        assert_eq!(submit_to(&db, &cfg, "Task", "123", at, 2700, &api, Some(&api)).await.unwrap(), 42);
        assert_eq!(count.load(Ordering::SeqCst), 1);
        clear_journal(&db).unwrap();
        assert!(submit_to(&db, &cfg, "Task", "123", at + 1, 2700, &api, Some(&api)).await.is_err());
        assert!(submit_to(&db, &cfg, "Task", "123", at + 1, 2700, &api, Some(&api)).await.is_err());
        assert_eq!(count.load(Ordering::SeqCst), 2);
        server.abort();
    }
}
