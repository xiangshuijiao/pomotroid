//! 阿里云 OSS 云同步。
//!
//! 公司网络只放行少数域名，GitHub 只能下载不能上传，因此改用阿里云 OSS
//! 作为同步后端：把本机 `sessions` 表导出成 JSON 上传到 Bucket，
//! 拉取时把远端 JSON 与本机数据按 `(started_at, round_type)` 去重合并。
//!
//! 设计取舍：
//! - 合并是幂等的：同一秒同一类型的记录只保留一条，重复同步不会产生重复数据；
//! - 冲突策略是「并集」而不是「覆盖」，多设备各自记录都能保留；
//! - 同步是数据驱动的：本地写入后触发，另有定时轮询拉取其他设备的数据。

use std::collections::HashSet;

use base64::Engine;
use hmac::{Hmac, Mac};
use serde::{Deserialize, Serialize};
use sha1::Sha1;

use crate::db::queries;
use crate::db::DbState;

const OBJECT_KEY: &str = "pomotroid-sync.json";

type HmacSha1 = Hmac<Sha1>;

// ---------------------------------------------------------------------------
// 配置
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncConfig {
    /// AccessKey ID
    pub access_key_id: String,
    /// AccessKey Secret
    pub access_key_secret: String,
    /// Bucket 名
    pub bucket: String,
    /// Endpoint，如 `oss-cn-hangzhou.aliyuncs.com`
    pub endpoint: String,
    /// 是否启用自动同步
    pub enabled: bool,
    /// 轮询拉取间隔（分钟）
    pub interval_mins: u32,
}

impl Default for SyncConfig {
    fn default() -> Self {
        Self {
            access_key_id: String::new(),
            access_key_secret: String::new(),
            bucket: String::new(),
            endpoint: String::new(),
            enabled: false,
            interval_mins: 10,
        }
    }
}

impl SyncConfig {
    pub fn is_configured(&self) -> bool {
        !self.access_key_id.trim().is_empty()
            && !self.access_key_secret.trim().is_empty()
            && !self.bucket.trim().is_empty()
    }

    /// 去掉协议前缀与尾部斜杠，得到纯 host。
    ///
    /// Endpoint 未填写时按 Bucket 所在区域自动推断：OSS 的 Bucket 域名
    /// 形如 `bucket.oss-cn-hangzhou.aliyuncs.com`，因此从 Bucket 名无法推断区域，
    /// 这里退化为默认的杭州区域，用户可在需要时显式填写。
    fn host(&self) -> String {
        let raw = self.endpoint.trim();
        if raw.is_empty() {
            return "oss-cn-hangzhou.aliyuncs.com".to_string();
        }
        raw.trim_start_matches("https://")
            .trim_start_matches("http://")
            .trim_end_matches('/')
            .to_string()
    }

    fn object_url(&self) -> String {
        format!("https://{}.{}/{}", self.bucket.trim(), self.host(), OBJECT_KEY)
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
// OSS 签名（V1，HMAC-SHA1）
// ---------------------------------------------------------------------------

fn now_rfc1123() -> String {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs() as i64;
    format_rfc1123(now)
}

/// 把 Unix 秒格式化为 `Wed, 21 Oct 2015 07:28:00 GMT`。
fn format_rfc1123(unix: i64) -> String {
    const DOW: [&str; 7] = ["Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"];
    const MON: [&str; 12] = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ];
    let days = unix.div_euclid(86_400);
    let secs = unix.rem_euclid(86_400);
    let (h, mi, s) = (secs / 3600, (secs % 3600) / 60, secs % 60);
    let dow = DOW[(days.rem_euclid(7)) as usize];

    // 民用历转换（Howard Hinnant 算法）
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };

    format!(
        "{dow}, {d:02} {} {y:04} {h:02}:{mi:02}:{s:02} GMT",
        MON[(m - 1) as usize]
    )
}

/// 生成 OSS V1 签名。
fn sign(
    secret: &str,
    method: &str,
    content_md5: &str,
    content_type: &str,
    date: &str,
    canonical_resource: &str,
) -> String {
    let to_sign = format!("{method}\n{content_md5}\n{content_type}\n{date}\n{canonical_resource}");
    let mut mac = HmacSha1::new_from_slice(secret.as_bytes()).expect("HMAC 接受任意长度密钥");
    mac.update(to_sign.as_bytes());
    base64::engine::general_purpose::STANDARD.encode(mac.finalize().into_bytes())
}

fn client() -> reqwest::Client {
    reqwest::Client::builder()
        .user_agent("pomotroid-sync")
        .timeout(std::time::Duration::from_secs(30))
        .build()
        .unwrap_or_default()
}

/// 读取远端对象。返回 (payload, etag)；对象不存在时返回 (None, None)。
async fn fetch_remote(cfg: &SyncConfig) -> Result<(Option<SyncPayload>, Option<String>), String> {
    let date = now_rfc1123();
    let resource = format!("/{}/{}", cfg.bucket.trim(), OBJECT_KEY);
    let auth = sign(&cfg.access_key_secret, "GET", "", "", &date, &resource);

    let resp = client()
        .get(cfg.object_url())
        .header("Date", &date)
        .header("Authorization", format!("OSS {}:{}", cfg.access_key_id, auth))
        .send()
        .await
        .map_err(|e| format!("请求失败: {e}"))?;

    if resp.status() == reqwest::StatusCode::NOT_FOUND {
        return Ok((None, None));
    }
    if !resp.status().is_success() {
        let status = resp.status();
        let body = resp.text().await.unwrap_or_default();
        return Err(format!("OSS 返回 {status}: {body}"));
    }

    let etag = resp
        .headers()
        .get("ETag")
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string());
    let raw = resp.bytes().await.map_err(|e| format!("读取失败: {e}"))?;
    let payload = serde_json::from_slice::<SyncPayload>(&raw).ok();
    Ok((payload, etag))
}

/// 只取远端 ETag（HEAD 请求），用于判断云端是否有变化。
///
/// OSS 按流量计费，HEAD 不产生下行流量，因此轮询时先用它做廉价探测。
async fn fetch_remote_etag(cfg: &SyncConfig) -> Result<Option<String>, String> {
    let date = now_rfc1123();
    let resource = format!("/{}/{}", cfg.bucket.trim(), OBJECT_KEY);
    let auth = sign(&cfg.access_key_secret, "HEAD", "", "", &date, &resource);

    let resp = client()
        .head(cfg.object_url())
        .header("Date", &date)
        .header("Authorization", format!("OSS {}:{}", cfg.access_key_id, auth))
        .send()
        .await
        .map_err(|e| format!("请求失败: {e}"))?;

    if resp.status() == reqwest::StatusCode::NOT_FOUND {
        return Ok(None);
    }
    if !resp.status().is_success() {
        return Err(format!("OSS 返回 {}", resp.status()));
    }
    Ok(resp
        .headers()
        .get("ETag")
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string()))
}

/// 写入远端对象。
async fn push_remote(cfg: &SyncConfig, payload: &SyncPayload) -> Result<(), String> {
    let json = serde_json::to_vec_pretty(payload).map_err(|e| e.to_string())?;
    let date = now_rfc1123();
    let resource = format!("/{}/{}", cfg.bucket.trim(), OBJECT_KEY);
    let content_type = "application/json";
    let auth = sign(
        &cfg.access_key_secret,
        "PUT",
        "",
        content_type,
        &date,
        &resource,
    );

    let resp = client()
        .put(cfg.object_url())
        .header("Date", &date)
        .header("Authorization", format!("OSS {}:{}", cfg.access_key_id, auth))
        .header("Content-Type", content_type)
        .body(json)
        .send()
        .await
        .map_err(|e| format!("请求失败: {e}"))?;

    if !resp.status().is_success() {
        let status = resp.status();
        let text = resp.text().await.unwrap_or_default();
        return Err(format!("OSS 返回 {status}: {text}"));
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

fn build_payload(sessions: Vec<SyncSession>) -> SyncPayload {
    SyncPayload {
        version: 1,
        generated_at: std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs() as i64)
            .unwrap_or(0),
        device: hostname(),
        sessions,
    }
}

// ---------------------------------------------------------------------------
// 对外命令
// ---------------------------------------------------------------------------

/// 双向同步：先拉远端合并到本地，再把并集推回远端。
pub async fn sync_now(db: DbState, cfg: SyncConfig) -> Result<SyncResult, String> {
    if !cfg.is_configured() {
        return Err("请先填写 AccessKey、Bucket 和 Endpoint".to_string());
    }

    let (remote_payload, _) = fetch_remote(&cfg).await?;
    let remote_sessions = remote_payload
        .as_ref()
        .map(|p| p.sessions.clone())
        .unwrap_or_default();
    let pulled = remote_sessions.len();

    let merged = merge_into_local(&db, &remote_sessions)?;

    let local = read_local(&db)?;
    let pushed = local.len();
    push_remote(&cfg, &build_payload(local)).await?;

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
        return Err("请先填写 AccessKey、Bucket 和 Endpoint".to_string());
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
        return Err("请先填写 AccessKey、Bucket 和 Endpoint".to_string());
    }
    let local = read_local(&db)?;
    let pushed = local.len();
    push_remote(&cfg, &build_payload(local)).await?;
    Ok(SyncResult {
        pushed,
        pulled: 0,
        merged: 0,
        message: format!("已推送 {pushed} 条到远端"),
    })
}

/// 数据变更触发的同步：先合并远端（拿到其他设备的新数据），再推回并集。
///
/// 失败时只记日志不报错——它由后台自动触发，网络抖动不应该打扰用户。
pub async fn sync_after_write(db: DbState, cfg: SyncConfig) {
    if !cfg.is_configured() || !cfg.enabled {
        return;
    }
    match sync_now(db, cfg).await {
        Ok(r) => log::debug!("[sync] 写入后同步完成: {}", r.message),
        Err(e) => log::warn!("[sync] 写入后同步失败: {e}"),
    }
}

/// 轮询同步：只在「云端有变化」或「本地有变化」时才真正传输数据。
///
/// OSS 按流量计费，因此先用 HEAD 拿 ETag（不产生下行流量）判断云端是否变化；
/// 本地则用记录条数 + 最新时间戳做指纹。两边都没变就直接返回，零流量。
pub async fn sync_if_changed(db: DbState, cfg: SyncConfig) -> Result<Option<SyncResult>, String> {
    if !cfg.is_configured() || !cfg.enabled {
        return Ok(None);
    }

    let remote_etag = fetch_remote_etag(&cfg).await?;
    let local_fp = local_fingerprint(&db)?;
    let last_etag = read_last_etag(&db)?;
    let last_fp = read_last_fingerprint(&db)?;

    let remote_changed = remote_etag != last_etag;
    let local_changed = local_fp != last_fp;

    if !remote_changed && !local_changed {
        log::debug!("[sync] 云端与本地均无变化，跳过同步");
        return Ok(None);
    }

    // 只有云端变了、本地没变 → 只拉取，省一次上传
    if remote_changed && !local_changed {
        let (remote_payload, etag) = fetch_remote(&cfg).await?;
        let remote_sessions = remote_payload
            .as_ref()
            .map(|p| p.sessions.clone())
            .unwrap_or_default();
        let pulled = remote_sessions.len();
        let merged = merge_into_local(&db, &remote_sessions)?;
        save_sync_state(&db, etag.as_deref(), &local_fingerprint(&db)?)?;
        return Ok(Some(SyncResult {
            pushed: 0,
            pulled,
            merged,
            message: format!("已拉取：远端 {pulled} 条，本地新增 {merged} 条"),
        }));
    }

    // 本地变了（或两边都变）→ 完整双向同步
    let result = sync_now(db.clone(), cfg.clone()).await?;
    let etag = fetch_remote_etag(&cfg).await?;
    save_sync_state(&db, etag.as_deref(), &local_fingerprint(&db)?)?;
    Ok(Some(result))
}

/// 本地数据指纹：记录条数 + 最新 started_at，足以判断是否有新增。
fn local_fingerprint(db: &DbState) -> Result<String, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let (count, max_ts): (i64, i64) = conn
        .query_row(
            "SELECT COUNT(*), COALESCE(MAX(started_at), 0) FROM sessions",
            [],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .map_err(|e| e.to_string())?;
    Ok(format!("{count}:{max_ts}"))
}

fn read_setting(db: &DbState, key: &str) -> Result<String, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    Ok(conn
        .query_row("SELECT value FROM settings WHERE key = ?1", [key], |r| r.get(0))
        .unwrap_or_default())
}

fn write_setting(db: &DbState, key: &str, value: &str) -> Result<(), String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    conn.execute(
        "INSERT INTO settings (key, value) VALUES (?1, ?2)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        [key, value],
    )
    .map_err(|e| e.to_string())?;
    Ok(())
}

fn read_last_etag(db: &DbState) -> Result<Option<String>, String> {
    let v = read_setting(db, "sync_last_etag")?;
    Ok(if v.is_empty() { None } else { Some(v) })
}

fn read_last_fingerprint(db: &DbState) -> Result<String, String> {
    read_setting(db, "sync_last_fingerprint")
}

fn save_sync_state(db: &DbState, etag: Option<&str>, fingerprint: &str) -> Result<(), String> {
    if let Some(e) = etag {
        write_setting(db, "sync_last_etag", e)?;
    }
    write_setting(db, "sync_last_fingerprint", fingerprint)?;
    Ok(())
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
    fn config_requires_key_and_bucket() {
        let mut c = SyncConfig::default();
        assert!(!c.is_configured());
        c.access_key_id = "id".into();
        assert!(!c.is_configured());
        c.access_key_secret = "secret".into();
        assert!(!c.is_configured());
        c.bucket = "b".into();
        // Endpoint 可省略，自动推断
        assert!(c.is_configured());
    }

    #[test]
    fn endpoint_defaults_when_empty() {
        let c = SyncConfig {
            bucket: "mybucket".into(),
            endpoint: String::new(),
            ..Default::default()
        };
        assert_eq!(c.host(), "oss-cn-hangzhou.aliyuncs.com");
        assert_eq!(
            c.object_url(),
            "https://mybucket.oss-cn-hangzhou.aliyuncs.com/pomotroid-sync.json"
        );
    }

    #[test]
    fn endpoint_normalizes_scheme_and_slash() {
        let c = SyncConfig {
            bucket: "mybucket".into(),
            endpoint: "https://oss-cn-hangzhou.aliyuncs.com/".into(),
            ..Default::default()
        };
        assert_eq!(c.host(), "oss-cn-hangzhou.aliyuncs.com");
        assert_eq!(
            c.object_url(),
            "https://mybucket.oss-cn-hangzhou.aliyuncs.com/pomotroid-sync.json"
        );
    }

    #[test]
    fn rfc1123_matches_known_timestamp() {
        // 2015-10-21T07:28:00Z 是 OSS 文档里的示例时间
        assert_eq!(
            format_rfc1123(1_445_412_480),
            "Wed, 21 Oct 2015 07:28:00 GMT"
        );
    }

    #[test]
    fn signature_is_stable() {
        let s = sign(
            "secret",
            "GET",
            "",
            "",
            "Wed, 21 Oct 2015 07:28:00 GMT",
            "/bucket/object",
        );
        assert_eq!(
            s,
            sign(
                "secret",
                "GET",
                "",
                "",
                "Wed, 21 Oct 2015 07:28:00 GMT",
                "/bucket/object"
            )
        );
        assert_ne!(
            s,
            sign(
                "other",
                "GET",
                "",
                "",
                "Wed, 21 Oct 2015 07:28:00 GMT",
                "/bucket/object"
            )
        );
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
