//! 阿里云 OSS 云同步。
//!
//! 公司网络只放行少数域名，GitHub 只能下载不能上传，因此改用阿里云 OSS
//! 作为同步后端。
//!
//! # 增量同步设计
//!
//! 早期实现是「单文件全量覆盖」：每次同步都上传整张 sessions 表，
//! 数据越多流量越大，成本随使用时间线性增长。
//!
//! 现在改为**每设备独立文件 + 增量追加**：
//!
//! ```text
//! pomotroid/
//!   devices/
//!     <device_id>.json     ← 每台设备只写自己的文件
//!   manifest.json          ← 设备清单（含各设备最后写入时间）
//! ```
//!
//! - 上传时只写自己那个文件，且只包含**上次同步之后新增**的记录；
//! - 拉取时先读 manifest（几百字节），只有某设备的 `updated_at` 变了才去拉它的文件；
//! - 合并仍是按 `(started_at, round_type)` 去重的并集，幂等。
//!
//! 这样单次同步的流量与「新增记录数」成正比，而不是与「历史总量」成正比。

use std::collections::HashSet;

use base64::Engine;
use hmac::{Hmac, Mac};
use serde::{Deserialize, Serialize};
use sha1::Sha1;

use crate::db::queries;
use crate::db::DbState;

/// 设备清单文件。
const MANIFEST_KEY: &str = "pomotroid/manifest.json";
/// 每设备数据文件的前缀。
const DEVICE_PREFIX: &str = "pomotroid/devices/";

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
    /// 去掉所有空白字符（含首尾空格、\r、\n、制表符），避免复制粘贴带上换行后
    /// 混进 HTTP 头导致 `invalid header value` / 签名不匹配。
    fn sanitize(raw: &str) -> String {
        raw.chars()
            .filter(|c| !c.is_whitespace() && !c.is_control())
            .collect()
    }

    fn key_id(&self) -> String {
        Self::sanitize(&self.access_key_id)
    }

    fn key_secret(&self) -> String {
        Self::sanitize(&self.access_key_secret)
    }

    fn bucket_name(&self) -> String {
        Self::sanitize(&self.bucket)
    }

    pub fn is_configured(&self) -> bool {
        !self.key_id().is_empty() && !self.key_secret().is_empty() && !self.bucket_name().is_empty()
    }

    /// 去掉协议前缀与尾部斜杠，得到纯 host。
    ///
    /// Endpoint 未填写时按 Bucket 所在区域自动推断：OSS 的 Bucket 域名
    /// 形如 `bucket.oss-cn-hangzhou.aliyuncs.com`，因此从 Bucket 名无法推断区域，
    /// 这里退化为默认的杭州区域，用户可在需要时显式填写。
    fn host(&self) -> String {
        let raw = Self::sanitize(&self.endpoint);
        if raw.is_empty() {
            return "oss-cn-hangzhou.aliyuncs.com".to_string();
        }
        raw.trim_start_matches("https://")
            .trim_start_matches("http://")
            .trim_end_matches('/')
            .to_string()
    }

    fn object_url(&self) -> String {
        format!("https://{}.{}/{}", self.bucket_name(), self.host(), MANIFEST_KEY)
    }

    /// 指定 key 的完整 URL。
    fn url_for(&self, key: &str) -> String {
        format!("https://{}.{}/{}", self.bucket_name(), self.host(), key)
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

#[derive(Debug, Clone, Serialize)]
pub struct SyncResult {
    pub pushed: usize,
    pub pulled: usize,
    pub merged: usize,
    pub message: String,
}

// ---------------------------------------------------------------------------
// 增量同步：设备清单
// ---------------------------------------------------------------------------

/// 单台设备在云端的元信息。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DeviceEntry {
    /// 设备标识（主机名 + 短哈希，稳定且可读）
    pub id: String,
    /// 该设备最后一次写入的时间（Unix 秒）
    pub updated_at: i64,
    /// 该设备累计记录数，仅用于展示
    pub count: usize,
}

/// 设备清单。体积很小（每设备约 100 字节），每次同步都要读它。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct Manifest {
    pub version: u32,
    pub devices: Vec<DeviceEntry>,
}

impl Manifest {
    fn find(&self, id: &str) -> Option<&DeviceEntry> {
        self.devices.iter().find(|d| d.id == id)
    }

    fn upsert(&mut self, entry: DeviceEntry) {
        match self.devices.iter_mut().find(|d| d.id == entry.id) {
            Some(e) => *e = entry,
            None => self.devices.push(entry),
        }
    }
}

/// 单台设备的数据文件。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DevicePayload {
    pub version: u32,
    pub device: String,
    pub updated_at: i64,
    pub sessions: Vec<SyncSession>,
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

/// 读取远端对象。返回 (bytes, etag)；对象不存在时返回 (None, None)。
async fn get_object(cfg: &SyncConfig, key: &str) -> Result<(Option<Vec<u8>>, Option<String>), String> {
    let date = now_rfc1123();
    let resource = format!("/{}/{}", cfg.bucket_name(), key);
    let auth = sign(&cfg.key_secret(), "GET", "", "", &date, &resource);

    let resp = client()
        .get(cfg.url_for(key))
        .header("Date", &date)
        .header("Authorization", format!("OSS {}:{}", cfg.key_id(), auth))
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
    Ok((Some(raw.to_vec()), etag))
}

/// 只取远端 ETag（HEAD 请求），不产生下行流量。
async fn head_etag(cfg: &SyncConfig, key: &str) -> Result<Option<String>, String> {
    let date = now_rfc1123();
    let resource = format!("/{}/{}", cfg.bucket_name(), key);
    let auth = sign(&cfg.key_secret(), "HEAD", "", "", &date, &resource);

    let resp = client()
        .head(cfg.url_for(key))
        .header("Date", &date)
        .header("Authorization", format!("OSS {}:{}", cfg.key_id(), auth))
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
async fn put_object(cfg: &SyncConfig, key: &str, body: Vec<u8>) -> Result<(), String> {
    let date = now_rfc1123();
    let resource = format!("/{}/{}", cfg.bucket_name(), key);
    let content_type = "application/json";
    let auth = sign(&cfg.key_secret(), "PUT", "", content_type, &date, &resource);

    let resp = client()
        .put(cfg.url_for(key))
        .header("Date", &date)
        .header("Authorization", format!("OSS {}:{}", cfg.key_id(), auth))
        .header("Content-Type", content_type)
        .body(body)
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

/// 读取设备清单；不存在时返回空清单。
async fn fetch_manifest(cfg: &SyncConfig) -> Result<Manifest, String> {
    let (raw, _) = get_object(cfg, MANIFEST_KEY).await?;
    Ok(raw
        .and_then(|b| serde_json::from_slice::<Manifest>(&b).ok())
        .unwrap_or_default())
}

async fn push_manifest(cfg: &SyncConfig, manifest: &Manifest) -> Result<(), String> {
    let body = serde_json::to_vec_pretty(manifest).map_err(|e| e.to_string())?;
    put_object(cfg, MANIFEST_KEY, body).await
}

fn device_key(id: &str) -> String {
    format!("{DEVICE_PREFIX}{id}.json")
}

/// 读取某台设备的数据文件。
async fn fetch_device(cfg: &SyncConfig, id: &str) -> Result<Option<DevicePayload>, String> {
    let (raw, _) = get_object(cfg, &device_key(id)).await?;
    Ok(raw.and_then(|b| serde_json::from_slice::<DevicePayload>(&b).ok()))
}

async fn push_device(cfg: &SyncConfig, payload: &DevicePayload) -> Result<(), String> {
    let body = serde_json::to_vec_pretty(payload).map_err(|e| e.to_string())?;
    put_object(cfg, &device_key(&payload.device), body).await
}

// ---------------------------------------------------------------------------
// 本地读写
// ---------------------------------------------------------------------------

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

/// 本机设备 ID：主机名 + 短哈希，稳定且可读。
fn device_id() -> String {
    let host = hostname();
    let mut mac = HmacSha1::new_from_slice(b"pomotroid-device").expect("固定密钥");
    mac.update(host.as_bytes());
    let digest = mac.finalize().into_bytes();
    let short = base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(&digest[..6]);
    format!("{host}-{short}")
}

/// 双向增量同步。
///
/// 1. 读 manifest（几百字节），找出哪些设备的数据比本地记录的新；
/// 2. 只拉取这些设备的文件并合并；
/// 3. 只把**本地新增**的记录写进自己的设备文件。
pub async fn sync_now(db: DbState, cfg: SyncConfig) -> Result<SyncResult, String> {
    if !cfg.is_configured() {
        return Err("请先填写 AccessKey 和 Bucket".to_string());
    }

    let me = device_id();
    let mut manifest = fetch_manifest(&cfg).await?;

    // --- 拉取：只拉「比上次见到的更新」的设备 ---
    let mut pulled = 0usize;
    let mut merged = 0usize;
    let seen = read_seen_devices(&db)?;

    for entry in manifest.devices.clone() {
        if entry.id == me {
            continue;
        }
        // 上次已经同步过这个版本就跳过，省一次下载
        if seen.get(&entry.id) == Some(&entry.updated_at) {
            continue;
        }
        if let Some(payload) = fetch_device(&cfg, &entry.id).await? {
            pulled += payload.sessions.len();
            merged += merge_into_local(&db, &payload.sessions)?;
            remember_seen_device(&db, &entry.id, entry.updated_at)?;
        }
    }

    // --- 推送：只上传本地新增的记录 ---
    let last_pushed = read_last_pushed_ts(&db)?;
    let new_sessions = read_local_since(&db, last_pushed)?;
    let pushed = new_sessions.len();

    if pushed > 0 || manifest.find(&me).is_none() {
        let now = now_unix();
        let total = count_local(&db)?;
        let payload = DevicePayload {
            version: 2,
            device: me.clone(),
            updated_at: now,
            sessions: new_sessions,
        };
        push_device(&cfg, &payload).await?;

        manifest.upsert(DeviceEntry {
            id: me.clone(),
            updated_at: now,
            count: total,
        });
        push_manifest(&cfg, &manifest).await?;

        write_setting(&db, "sync_last_pushed_ts", &now.to_string())?;
    }

    Ok(SyncResult {
        pushed,
        pulled,
        merged,
        message: format!("已同步：上传 {pushed} 条新增，拉取 {pulled} 条，本地新增 {merged} 条"),
    })
}

/// 只拉取（不推送）。
pub async fn pull_only(db: DbState, cfg: SyncConfig) -> Result<SyncResult, String> {
    if !cfg.is_configured() {
        return Err("请先填写 AccessKey 和 Bucket".to_string());
    }
    let me = device_id();
    let manifest = fetch_manifest(&cfg).await?;
    let seen = read_seen_devices(&db)?;

    let mut pulled = 0usize;
    let mut merged = 0usize;
    for entry in manifest.devices {
        if entry.id == me || seen.get(&entry.id) == Some(&entry.updated_at) {
            continue;
        }
        if let Some(payload) = fetch_device(&cfg, &entry.id).await? {
            pulled += payload.sessions.len();
            merged += merge_into_local(&db, &payload.sessions)?;
            remember_seen_device(&db, &entry.id, entry.updated_at)?;
        }
    }

    Ok(SyncResult {
        pushed: 0,
        pulled,
        merged,
        message: format!("已拉取：{pulled} 条，本地新增 {merged} 条"),
    })
}

/// 只推送本地新增（不拉取）。
pub async fn push_only(db: DbState, cfg: SyncConfig) -> Result<SyncResult, String> {
    if !cfg.is_configured() {
        return Err("请先填写 AccessKey 和 Bucket".to_string());
    }
    let me = device_id();
    let mut manifest = fetch_manifest(&cfg).await?;

    let last_pushed = read_last_pushed_ts(&db)?;
    let new_sessions = read_local_since(&db, last_pushed)?;
    let pushed = new_sessions.len();

    if pushed > 0 || manifest.find(&me).is_none() {
        let now = now_unix();
        let total = count_local(&db)?;
        push_device(
            &cfg,
            &DevicePayload {
                version: 2,
                device: me.clone(),
                updated_at: now,
                sessions: new_sessions,
            },
        )
        .await?;
        manifest.upsert(DeviceEntry {
            id: me,
            updated_at: now,
            count: total,
        });
        push_manifest(&cfg, &manifest).await?;
        write_setting(&db, "sync_last_pushed_ts", &now.to_string())?;
    }

    Ok(SyncResult {
        pushed,
        pulled: 0,
        merged: 0,
        message: format!("已推送 {pushed} 条新增"),
    })
}

/// 轮询同步：只在数据有变化时才真正传输。
///
/// 先 HEAD manifest（零下行流量）比对 ETag，没变就直接返回。
pub async fn sync_if_changed(db: DbState, cfg: SyncConfig) -> Result<Option<SyncResult>, String> {
    if !cfg.is_configured() || !cfg.enabled {
        return Ok(None);
    }

    let remote_etag = head_etag(&cfg, MANIFEST_KEY).await?;
    let last_etag = read_last_etag(&db)?;
    let local_fp = local_fingerprint(&db)?;
    let last_fp = read_last_fingerprint(&db)?;

    let remote_changed = remote_etag != last_etag;
    let local_changed = local_fp != last_fp;

    if !remote_changed && !local_changed {
        log::debug!("[sync] 云端与本地均无变化，跳过同步");
        return Ok(None);
    }

    let result = sync_now(db.clone(), cfg.clone()).await?;
    let etag = head_etag(&cfg, MANIFEST_KEY).await?;
    save_sync_state(&db, etag.as_deref(), &local_fingerprint(&db)?)?;
    Ok(Some(result))
}

/// 数据变更触发的同步（失败静默）。
pub async fn sync_after_write(db: DbState, cfg: SyncConfig) {
    if !cfg.is_configured() || !cfg.enabled {
        return;
    }
    match sync_now(db, cfg).await {
        Ok(r) => log::debug!("[sync] 写入后同步完成: {}", r.message),
        Err(e) => log::warn!("[sync] 写入后同步失败: {e}"),
    }
}

// ---------------------------------------------------------------------------
// 本地辅助
// ---------------------------------------------------------------------------

fn now_unix() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// 读取 `started_at > since` 的本地记录（增量上传用）。
fn read_local_since(db: &DbState, since: i64) -> Result<Vec<SyncSession>, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let mut stmt = conn
        .prepare(
            "SELECT started_at, round_type, duration_secs, completed
               FROM sessions
              WHERE started_at > ?1
              ORDER BY started_at",
        )
        .map_err(|e| e.to_string())?;
    let rows = stmt
        .query_map([since], |r| {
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

fn count_local(db: &DbState) -> Result<usize, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let n: i64 = conn
        .query_row("SELECT COUNT(*) FROM sessions", [], |r| r.get(0))
        .map_err(|e| e.to_string())?;
    Ok(n as usize)
}

/// 本地数据指纹：记录条数 + 最新 started_at。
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

fn read_last_pushed_ts(db: &DbState) -> Result<i64, String> {
    Ok(read_setting(db, "sync_last_pushed_ts")?
        .parse()
        .unwrap_or(0))
}

/// 已同步过的设备版本：`id -> updated_at`，存成一行 JSON。
fn read_seen_devices(db: &DbState) -> Result<std::collections::HashMap<String, i64>, String> {
    let raw = read_setting(db, "sync_seen_devices")?;
    Ok(serde_json::from_str(&raw).unwrap_or_default())
}

fn remember_seen_device(db: &DbState, id: &str, updated_at: i64) -> Result<(), String> {
    let mut seen = read_seen_devices(db)?;
    seen.insert(id.to_string(), updated_at);
    let raw = serde_json::to_string(&seen).map_err(|e| e.to_string())?;
    write_setting(db, "sync_seen_devices", &raw)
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
            "https://mybucket.oss-cn-hangzhou.aliyuncs.com/pomotroid/manifest.json"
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
            "https://mybucket.oss-cn-hangzhou.aliyuncs.com/pomotroid/manifest.json"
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
    fn device_payload_roundtrips() {
        let p = DevicePayload {
            version: 2,
            device: "pc-abc".into(),
            updated_at: 123,
            sessions: vec![SyncSession {
                started_at: 100,
                round_type: "work".into(),
                duration_secs: 1500,
                completed: true,
            }],
        };
        let s = serde_json::to_string(&p).unwrap();
        let back: DevicePayload = serde_json::from_str(&s).unwrap();
        assert_eq!(back.sessions.len(), 1);
        assert_eq!(back.sessions[0].started_at, 100);
        assert_eq!(back.device, "pc-abc");
    }

    #[test]
    fn manifest_upsert_replaces_existing() {
        let mut m = Manifest::default();
        m.upsert(DeviceEntry {
            id: "a".into(),
            updated_at: 1,
            count: 5,
        });
        m.upsert(DeviceEntry {
            id: "a".into(),
            updated_at: 2,
            count: 9,
        });
        assert_eq!(m.devices.len(), 1);
        assert_eq!(m.find("a").unwrap().updated_at, 2);
        assert_eq!(m.find("a").unwrap().count, 9);
    }

    #[test]
    fn device_key_is_namespaced() {
        assert_eq!(device_key("pc-abc"), "pomotroid/devices/pc-abc.json");
    }

    #[test]
    fn device_id_is_stable_and_readable() {
        let a = device_id();
        let b = device_id();
        assert_eq!(a, b, "同一台机器必须得到相同 ID");
        assert!(a.contains('-'), "ID 应包含主机名与哈希分隔符");
    }
}
