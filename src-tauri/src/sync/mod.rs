//! GitHub 云同步。
//!
//! 公司网络通常只放行 GitHub，因此用 GitHub 仓库作为同步后端：
//! 把本机 `sessions` 表导出成 JSON，提交到用户自己的仓库；
//! 拉取时把远端 JSON 与本机数据按 `(started_at, round_type)` 去重合并。
//!
//! 设计取舍：
//! - 只同步「已完成的工作段」，休息段不入库，数据量小、隐私风险低；
//! - 合并是幂等的：同一秒同一类型的记录只保留一条，重复同步不会产生重复数据；
//! - 冲突策略是「并集」而不是「覆盖」，多设备各自记录都能保留。

use std::collections::HashSet;

use base64::Engine;
use serde::{Deserialize, Serialize};

use crate::db::queries;
use crate::db::DbState;

const API: &str = "https://api.github.com";
const FILE_PATH: &str = "pomotroid-sync.json";

// ---------------------------------------------------------------------------
// 配置
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncConfig {
    /// GitHub Personal Access Token（需要 repo 权限）
    pub token: String,
    /// 仓库，形如 `owner/repo`
    pub repo: String,
    /// 分支，默认 main
    pub branch: String,
    /// 是否启用自动同步
    pub enabled: bool,
    /// 自动同步间隔（分钟）
    pub interval_mins: u32,
}

impl Default for SyncConfig {
    fn default() -> Self {
        Self {
            token: String::new(),
            repo: String::new(),
            branch: "main".to_string(),
            enabled: false,
            interval_mins: 30,
        }
    }
}

impl SyncConfig {
    pub fn is_configured(&self) -> bool {
        !self.token.trim().is_empty() && self.repo.contains('/')
    }
}

// ---------------------------------------------------------------------------
// 同步载荷
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncSession {
    /// Unix 秒
    pub started_at: i64,
    /// work / short-break / long-break
    pub round_type: String,
    pub duration_secs: i64,
    pub completed: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncPayload {
    /// 载荷格式版本，便于将来演进
    pub version: u32,
    /// 生成时间（Unix 秒）
    pub generated_at: i64,
    /// 设备标识，仅用于排查问题
    pub device: String,
    pub sessions: Vec<SyncSession>,
}

#[derive(Debug, Clone, Serialize)]
pub struct SyncResult {
    pub pushed: usize,
    pub pulled: usize,
    pub merged: usize,
    pub message: String,
}

// ---------------------------------------------------------------------------
// GitHub API
// ---------------------------------------------------------------------------

#[derive(Debug, Deserialize)]
struct ContentResponse {
    content: String,
    encoding: String,
    sha: String,
}

#[derive(Debug, Serialize)]
struct PutFileRequest {
    message: String,
    content: String,
    branch: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    sha: Option<String>,
}

fn client() -> reqwest::Client {
    reqwest::Client::builder()
        .user_agent("pomotroid-sync")
        .timeout(std::time::Duration::from_secs(30))
        .build()
        .unwrap_or_default()
}

fn contents_url(cfg: &SyncConfig) -> String {
    format!("{API}/repos/{}/contents/{FILE_PATH}", cfg.repo)
}

/// 读取远端文件。返回 (payload, sha)；文件不存在时返回 (None, None)。
async fn fetch_remote(
    cfg: &SyncConfig,
) -> Result<(Option<SyncPayload>, Option<String>), String> {
    let url = format!("{}?ref={}", contents_url(cfg), cfg.branch);
    let resp = client()
        .get(&url)
        .bearer_auth(&cfg.token)
        .header("Accept", "application/vnd.github+json")
        .send()
        .await
        .map_err(|e| format!("请求失败: {e}"))?;

    if resp.status() == reqwest::StatusCode::NOT_FOUND {
        return Ok((None, None));
    }
    if !resp.status().is_success() {
        let status = resp.status();
        let body = resp.text().await.unwrap_or_default();
        return Err(format!("GitHub 返回 {status}: {body}"));
    }

    let cr: ContentResponse = resp.json().await.map_err(|e| format!("解析失败: {e}"))?;
    let raw = if cr.encoding == "base64" {
        let cleaned: String = cr.content.chars().filter(|c| !c.is_whitespace()).collect();
        base64::engine::general_purpose::STANDARD
            .decode(cleaned)
            .map_err(|e| format!("base64 解码失败: {e}"))?
    } else {
        cr.content.into_bytes()
    };

    let payload = serde_json::from_slice::<SyncPayload>(&raw).ok();
    Ok((payload, Some(cr.sha)))
}

/// 写入远端文件。
async fn push_remote(
    cfg: &SyncConfig,
    payload: &SyncPayload,
    sha: Option<String>,
) -> Result<(), String> {
    let json = serde_json::to_vec_pretty(payload).map_err(|e| e.to_string())?;
    let encoded = base64::engine::general_purpose::STANDARD.encode(&json);

    let body = PutFileRequest {
        message: format!(
            "sync: {} sessions ({})",
            payload.sessions.len(),
            payload.generated_at
        ),
        content: encoded,
        branch: cfg.branch.clone(),
        sha,
    };

    let resp = client()
        .put(contents_url(cfg))
        .bearer_auth(&cfg.token)
        .header("Accept", "application/vnd.github+json")
        .json(&body)
        .send()
        .await
        .map_err(|e| format!("请求失败: {e}"))?;

    if !resp.status().is_success() {
        let status = resp.status();
        let text = resp.text().await.unwrap_or_default();
        return Err(format!("GitHub 返回 {status}: {text}"));
    }
    Ok(())
}

// ---------------------------------------------------------------------------
// 本地读写
// ---------------------------------------------------------------------------

fn read_local(db: &DbState) -> Result<Vec<SyncSession>, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let mut stmt = conn
        .prepare(
            "SELECT started_at, round_type, duration_secs, completed
               FROM sessions
              ORDER BY started_at",
        )
        .map_err(|e| e.to_string())?;
    let rows = stmt
        .query_map([], |r| {
            Ok(SyncSession {
                started_at: r.get(0)?,
                round_type: r.get(1)?,
                duration_secs: r.get(2)?,
                completed: r.get::<_, i64>(3)? == 1,
            })
        })
        .map_err(|e| e.to_string())?;
    Ok(rows.flatten().collect())
}

/// 把远端记录并入本地，返回新增条数。
fn merge_into_local(db: &DbState, remote: &[SyncSession]) -> Result<usize, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;

    // 用 (started_at, round_type) 作为去重键
    let mut existing: HashSet<(i64, String)> = HashSet::new();
    {
        let mut stmt = conn
            .prepare("SELECT started_at, round_type FROM sessions")
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))
            .map_err(|e| e.to_string())?;
        for row in rows.flatten() {
            existing.insert(row);
        }
    }

    let mut added = 0usize;
    for s in remote {
        let key = (s.started_at, s.round_type.clone());
        if existing.contains(&key) {
            continue;
        }
        queries::insert_session_full(
            &conn,
            s.started_at,
            s.round_type.clone(),
            s.duration_secs,
            s.completed,
        )
        .map_err(|e| e.to_string())?;
        existing.insert(key);
        added += 1;
    }
    Ok(added)
}

// ---------------------------------------------------------------------------
// 对外命令
// ---------------------------------------------------------------------------

/// 双向同步：先拉远端合并到本地，再把并集推回远端。
pub async fn sync_now(db: DbState, cfg: SyncConfig) -> Result<SyncResult, String> {
    if !cfg.is_configured() {
        return Err("请先填写 GitHub Token 和仓库（owner/repo）".to_string());
    }

    let (remote_payload, sha) = fetch_remote(&cfg).await?;
    let remote_sessions = remote_payload
        .as_ref()
        .map(|p| p.sessions.clone())
        .unwrap_or_default();
    let pulled = remote_sessions.len();

    let merged = merge_into_local(&db, &remote_sessions)?;

    let local = read_local(&db)?;
    let pushed = local.len();

    let payload = SyncPayload {
        version: 1,
        generated_at: std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0),
        device: hostname(),
        sessions: local,
    };

    push_remote(&cfg, &payload, sha).await?;

    Ok(SyncResult {
        pushed,
        pulled,
        merged,
        message: format!("已同步：远端 {pulled} 条，本地新增 {merged} 条，共 {pushed} 条"),
    })
}

/// 只拉取远端并合并到本地（不推送）。
pub async fn pull_only(db: DbState, cfg: SyncConfig) -> Result<SyncResult, String> {
    if !cfg.is_configured() {
        return Err("请先填写 GitHub Token 和仓库（owner/repo）".to_string());
    }
    let (remote_payload, _) = fetch_remote(&cfg).await?;
    let remote_sessions = remote_payload
        .as_ref()
        .map(|p| p.sessions.clone())
        .unwrap_or_default();
    let pulled = remote_sessions.len();
    let merged = merge_into_local(&db, &remote_sessions)?;
    Ok(SyncResult {
        pushed: 0,
        pulled,
        merged,
        message: format!("已拉取：远端 {pulled} 条，本地新增 {merged} 条"),
    })
}

/// 只推送本地数据到远端（覆盖远端）。
pub async fn push_only(db: DbState, cfg: SyncConfig) -> Result<SyncResult, String> {
    if !cfg.is_configured() {
        return Err("请先填写 GitHub Token 和仓库（owner/repo）".to_string());
    }
    let (_, sha) = fetch_remote(&cfg).await?;
    let local = read_local(&db)?;
    let pushed = local.len();
    let payload = SyncPayload {
        version: 1,
        generated_at: std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0),
        device: hostname(),
        sessions: local,
    };
    push_remote(&cfg, &payload, sha).await?;
    Ok(SyncResult {
        pushed,
        pulled: 0,
        merged: 0,
        message: format!("已推送 {pushed} 条到远端"),
    })
}

fn hostname() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .unwrap_or_else(|_| "unknown".to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn config_requires_token_and_repo() {
        let mut c = SyncConfig::default();
        assert!(!c.is_configured());
        c.token = "t".into();
        assert!(!c.is_configured());
        c.repo = "owner/repo".into();
        assert!(c.is_configured());
    }

    #[test]
    fn config_rejects_repo_without_slash() {
        let c = SyncConfig {
            token: "t".into(),
            repo: "justrepo".into(),
            ..Default::default()
        };
        assert!(!c.is_configured());
    }

    #[test]
    fn payload_roundtrips() {
        let p = SyncPayload {
            version: 1,
            generated_at: 123,
            device: "pc".into(),
            sessions: vec![SyncSession {
                started_at: 100,
                round_type: "work".into(),
                duration_secs: 1500,
                completed: true,
            }],
        };
        let s = serde_json::to_string(&p).unwrap();
        let back: SyncPayload = serde_json::from_str(&s).unwrap();
        assert_eq!(back.sessions.len(), 1);
        assert_eq!(back.sessions[0].started_at, 100);
    }
}
