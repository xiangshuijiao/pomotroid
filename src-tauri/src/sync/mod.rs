//! 腾讯云 COS 云同步。
//!
//! 公司网络只放行少数域名，GitHub 只能下载不能上传，因此改用对象存储
//! 作为同步后端。当前支持腾讯云 COS（公司可用），签名算法为
//! `q-sign-algorithm=sha1`（COS 的 XML API 标准签名）。
//!
//! # 增量同步设计
//!
//! 早期实现是「单文件全量覆盖」：每次同步都上传整张 sessions 表，
//! 数据越多流量越大，成本随使用时间线性增长。
//!
//! 现在改为**每设备独立分片 + 追加写入**：
//!
//! ```text
//! pomotroid/
//!   devices/
//!     <device_id>/
//!       0.json             ← 第 0 批（分片）
//!       1.json             ← 第 1 批
//!       ...
//!   manifest.json          ← 设备清单（含各设备的分片序号列表）
//! ```
//!
//! - 上传时只写**新分片**，内容只含待同步（`synced = 0`）的记录；
//! - 拉取时先读 manifest（几百字节），只下载 `seq > 已见序号` 的分片；
//! - 合并按 `(started_at, round_type)` 去重，幂等。
//!
//! 关键点：**绝不能覆盖**设备文件。若每次推送都覆盖成「仅本批」，
//! 对端离线期间错过的中间批次就永久丢失（手机整夜待机、电脑白天连续
//! 完成多个番茄，醒来只看到最后一批）。追加式分片保证任何一批都不会丢。
//!
//! 分片数超过 [`MAX_SHARDS`] 时做一次压缩：把该设备所有分片合并成一个
//! 新分片（序号取 `next_seq`，仍是最大值），旧分片成为孤儿对象——
//! 只占存储、不产生流量，对端按 `seq > seen` 规则会直接下载压缩后的分片。

use std::collections::HashMap;

use base64::Engine;
use hmac::{Hmac, Mac};
use rusqlite::params;
use serde::{Deserialize, Serialize};
use sha1::Sha1;

use crate::db::queries;
use crate::db::DbState;

/// 设备清单文件。
const MANIFEST_KEY: &str = "pomotroid/manifest.json";
/// 每设备数据分片的前缀。
const DEVICE_PREFIX: &str = "pomotroid/devices/";
/// 单设备分片数上限，超过则压缩成一个分片。
const MAX_SHARDS: usize = 50;

type HmacSha1 = Hmac<Sha1>;

// ---------------------------------------------------------------------------
// 配置
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SyncConfig {
    /// SecretId
    pub access_key_id: String,
    /// SecretKey
    pub access_key_secret: String,
    /// Bucket 名，形如 `pomotroid-1250000000`（含 APPID 后缀）
    pub bucket: String,
    /// 地域，如 `ap-guangzhou`。留空时按 `ap-guangzhou` 处理。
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
        let raw = Self::sanitize(&self.bucket);
        // 允许用户直接粘贴完整域名（`my-pomotroid-1305415837.cos.ap-shanghai.myqcloud.com`），
        // 自动抽出桶名部分，省得用户自己拆。
        if let Some((name, _)) = raw.split_once(".cos.") {
            return name.to_string();
        }
        raw
    }

    pub fn is_configured(&self) -> bool {
        !self.key_id().is_empty() && !self.key_secret().is_empty() && !self.bucket_name().is_empty()
    }

    /// 地域（region），如 `ap-guangzhou`。
    ///
    /// 依次从 `endpoint` 和 `bucket` 两个字段里找：
    /// - `endpoint` 填 `ap-shanghai` 或完整域名；
    /// - `bucket` 填完整域名（`xxx.cos.ap-shanghai.myqcloud.com`）。
    ///
    /// 都找不到时返回 `None`，由 [`detect_region`] 自动探测。
    fn region(&self) -> Option<String> {
        for raw in [Self::sanitize(&self.endpoint), Self::sanitize(&self.bucket)] {
            if raw.is_empty() {
                continue;
            }
            let host = raw
                .trim_start_matches("https://")
                .trim_start_matches("http://")
                .trim_end_matches('/');
            // 形如 <bucket>.cos.<region>.myqcloud.com
            if let Some(rest) = host.split_once(".cos.").map(|(_, r)| r) {
                if let Some((region, _)) = rest.split_once(".myqcloud.com") {
                    return Some(region.to_string());
                }
            }
            // endpoint 字段直接填了 region（bucket 字段不会走到这里，
            // 因为纯桶名不含 `.cos.`，但也不该被当成 region）
            if raw == Self::sanitize(&self.endpoint) && !host.contains('.') {
                return Some(host.to_string());
            }
        }
        None
    }

    /// 指定地域下的 COS 访问域名：`<bucket>.cos.<region>.myqcloud.com`。
    fn host_in(&self, region: &str) -> String {
        format!("{}.cos.{}.myqcloud.com", self.bucket_name(), region)
    }

    /// 指定地域下某个 key 的完整 URL。
    fn url_in(&self, region: &str, key: &str) -> String {
        format!("https://{}/{}", self.host_in(region), key)
    }
}

/// 探测地域时依次尝试的候选列表。
///
/// 按国内常用度排序，命中即停，因此绝大多数用户第一次就成功。
/// 桶名在全球 COS 内不唯一，必须配合地域才能定位，所以不能写死默认值。
const CANDIDATE_REGIONS: &[&str] = &[
    "ap-shanghai",
    "ap-guangzhou",
    "ap-beijing",
    "ap-chengdu",
    "ap-chongqing",
    "ap-nanjing",
    "ap-shenzhen-fsi",
    "ap-hongkong",
    "ap-singapore",
    "ap-tokyo",
    "ap-seoul",
    "ap-bangkok",
    "ap-mumbai",
    "na-siliconvalley",
    "na-ashburn",
    "na-toronto",
    "eu-frankfurt",
    "eu-london",
    "sa-saopaulo",
];

/// 探测桶所在地域。
///
/// COS 的桶名不是全局唯一的，必须配合地域才能定位。用户只填桶名时，
/// 逐个候选地域发一次 HEAD（零下行流量）：
/// - 桶在该地域存在且有权限 → 200
/// - 桶在该地域存在但无权限 → 403
/// - 桶不在该地域 → 404 `NoSuchBucket`
///
/// 因此「状态码不是 404」即可判定命中。但密钥完全无效时所有地域都会返回
/// 403，无法区分，所以优先返回 200 的地域；只有全部是 403 时才退回第一个
/// 403 的地域（此时桶大概率在那里，只是权限不足，报错信息更有指导性）。
async fn detect_region(cfg: &SyncConfig) -> Result<String, String> {
    let mut forbidden: Option<String> = None;
    let mut last_err = String::new();

    for region in CANDIDATE_REGIONS {
        match head_bucket(cfg, region).await {
            Ok(HeadBucket::Found) => {
                log::info!("[sync] 探测到桶 {} 位于 {region}", cfg.bucket_name());
                return Ok((*region).to_string());
            }
            Ok(HeadBucket::Forbidden) => {
                if forbidden.is_none() {
                    forbidden = Some((*region).to_string());
                }
            }
            Ok(HeadBucket::Missing) => continue,
            Err(e) => last_err = e,
        }
    }

    if let Some(region) = forbidden {
        log::warn!("[sync] 桶 {} 在 {region} 存在但无权限", cfg.bucket_name());
        return Ok(region);
    }

    Err(format!(
        "在常见地域都找不到桶 {}。请确认桶名包含 APPID 后缀（如 my-pomotroid-1305415837），\
         或在设置里手动填写地域。{last_err}",
        cfg.bucket_name()
    ))
}

/// HEAD 桶根路径的结果。
enum HeadBucket {
    /// 200：桶存在且有权限
    Found,
    /// 403：桶存在但无权限
    Forbidden,
    /// 404：该地域没有这个桶
    Missing,
}

/// 判断桶是否存在于指定地域（HEAD 桶根路径，零下行流量）。
async fn head_bucket(cfg: &SyncConfig, region: &str) -> Result<HeadBucket, String> {
    let host = cfg.host_in(region);
    let auth = cos_authorization(
        &cfg.key_id(),
        &cfg.key_secret(),
        "head",
        "/",
        "",
        &[("host", &host)],
    );
    let resp = client()
        .head(format!("https://{host}/"))
        .header("Authorization", auth)
        .send()
        .await
        .map_err(|e| format!("请求失败: {e}"))?;

    Ok(match resp.status() {
        reqwest::StatusCode::NOT_FOUND => HeadBucket::Missing,
        reqwest::StatusCode::FORBIDDEN => HeadBucket::Forbidden,
        s if s.is_success() => HeadBucket::Found,
        // 其他状态（如 400 桶名非法）也视为「不在这个地域」
        _ => HeadBucket::Missing,
    })
}

    /// 解析出可用地域：优先用配置里的，否则自动探测。
    ///
    /// 探测结果会缓存到 settings（`sync_region_cache`），避免每次同步都
    /// 重新扫一遍候选地域（19 次 HEAD 请求）。桶名变化时缓存自动失效。
    async fn resolve_region(db: &DbState, cfg: &SyncConfig) -> Result<String, String> {
        if let Some(r) = cfg.region() {
            return Ok(r);
        }
        let cache_key = format!("{}|{}", cfg.bucket_name(), cfg.key_id());
        let cached = read_setting(db, "sync_region_cache")?;
        if let Some((k, region)) = cached.split_once('|') {
            if k == cache_key && !region.is_empty() {
                return Ok(region.to_string());
            }
        }
        let region = detect_region(cfg).await?;
        write_setting(db, "sync_region_cache", &format!("{cache_key}|{region}"))?;
        Ok(region)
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
    #[serde(default)]
    pub count: usize,
    /// 已写入的分片序号（升序）。对端只需下载 `seq > 自己已见的最大 seq`。
    #[serde(default)]
    pub shards: Vec<u32>,
    /// 下一个可用分片序号
    #[serde(default)]
    pub next_seq: u32,
}

impl DeviceEntry {
    fn new(id: String) -> Self {
        Self {
            id,
            updated_at: 0,
            count: 0,
            shards: Vec::new(),
            next_seq: 0,
        }
    }

    /// 对端已见 `seen_seq` 时，还需要下载哪些分片。
    fn shards_after(&self, seen_seq: Option<u32>) -> Vec<u32> {
        match seen_seq {
            None => self.shards.clone(),
            Some(s) => self.shards.iter().copied().filter(|&q| q > s).collect(),
        }
    }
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

/// 单台设备的一个数据分片。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DevicePayload {
    pub version: u32,
    pub device: String,
    pub updated_at: i64,
    pub sessions: Vec<SyncSession>,
}

// ---------------------------------------------------------------------------
// 腾讯云 COS 签名（q-sign-algorithm=sha1）
// ---------------------------------------------------------------------------

fn now_unix_secs() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs() as i64
}

fn hmac_sha1_hex(key: &[u8], data: &[u8]) -> String {
    let mut mac = HmacSha1::new_from_slice(key).expect("HMAC 接受任意长度密钥");
    mac.update(data);
    mac.finalize()
        .into_bytes()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

fn sha1_hex(data: &[u8]) -> String {
    use sha1::Digest;
    let mut hasher = Sha1::new();
    hasher.update(data);
    hasher
        .finalize()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

/// RFC 3986 百分号编码（COS 要求大写十六进制，仅保留 `A-Za-z0-9-_.~`）。
fn uri_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// 把 `(name, value)` 头列表编码成 COS 的 `HttpHeaders` 形式。
///
/// COS 要求：头名转小写、头名与头值都做 URL 编码、按头名排序、用 `&` 连接成
/// `key1=value1&key2=value2`（**不是** HTTP 的 `key: value` 形式）。
/// 头值**不**转小写（与官方 Go/Java SDK 一致，服务端按实际收到的值校验）。
/// 同时返回 `q-header-list` 用的分号分隔头名列表。
fn cos_headers(pairs: &[(&str, &str)]) -> (String, String) {
    let mut items: Vec<(String, String)> = pairs
        .iter()
        .map(|(k, v)| (k.to_ascii_lowercase(), uri_encode(v)))
        .collect();
    items.sort_by(|a, b| a.0.cmp(&b.0));
    let header_list = items
        .iter()
        .map(|(k, _)| k.clone())
        .collect::<Vec<_>>()
        .join(";");
    let http_headers = items
        .iter()
        .map(|(k, v)| format!("{k}={v}"))
        .collect::<Vec<_>>()
        .join("&");
    (http_headers, header_list)
}

/// 生成 COS 请求签名。
///
/// 参考 COS XML API「请求签名」文档：
/// ```text
/// SignKey     = HMAC-SHA1(SecretKey, KeyTime)
/// HttpString  = method\nuri_path\nquery_string\nhttp_headers\n
/// StringToSign= sha1\nKeyTime\nsha1(HttpString)\n
/// Signature   = HMAC-SHA1(SignKey, StringToSign)
/// ```
/// 返回完整的 `Authorization` 头值。
fn cos_authorization(
    secret_id: &str,
    secret_key: &str,
    method: &str,
    uri_path: &str,
    query: &str,
    header_pairs: &[(&str, &str)],
) -> String {
    let now = now_unix_secs();
    // 签名有效期：现在 - 60s 到 现在 + 3600s，容忍设备时钟轻微偏差
    let key_time = format!("{};{}", now - 60, now + 3600);
    cos_authorization_at(
        secret_id,
        secret_key,
        method,
        uri_path,
        query,
        header_pairs,
        &key_time,
    )
}

/// 与 [`cos_authorization`] 相同，但显式传入 `KeyTime`，便于用固定向量做测试。
fn cos_authorization_at(
    secret_id: &str,
    secret_key: &str,
    method: &str,
    uri_path: &str,
    query: &str,
    header_pairs: &[(&str, &str)],
    key_time: &str,
) -> String {
    let (http_headers, header_list) = cos_headers(header_pairs);
    let sign_key = hmac_sha1_hex(secret_key.as_bytes(), key_time.as_bytes());
    let http_string = format!(
        "{}\n{uri_path}\n{query}\n{http_headers}\n",
        method.to_ascii_lowercase()
    );
    let string_to_sign = format!(
        "sha1\n{key_time}\n{}\n",
        sha1_hex(http_string.as_bytes())
    );
    let signature = hmac_sha1_hex(sign_key.as_bytes(), string_to_sign.as_bytes());

    format!(
        "q-sign-algorithm=sha1&q-ak={secret_id}&q-sign-time={key_time}\
         &q-key-time={key_time}&q-header-list={header_list}&q-url-param-list={param_list}\
         &q-signature={signature}",
        param_list = query_names(query),
    )
}

/// 从 `k=v&k2=v2` 形式的查询串里抽出参数名（分号分隔、已排序）。
fn query_names(query: &str) -> String {
    if query.is_empty() {
        return String::new();
    }
    let mut names: Vec<&str> = query
        .split('&')
        .filter_map(|p| p.split_once('=').map(|(k, _)| k))
        .collect();
    names.sort_unstable();
    names.join(";")
}

fn client() -> reqwest::Client {
    reqwest::Client::builder()
        .user_agent("pomotroid-sync")
        .timeout(std::time::Duration::from_secs(30))
        .build()
        .unwrap_or_default()
}

/// 把 COS 的原始错误翻译成用户能直接照做的中文提示。
///
/// COS 的错误体是英文 + 错误码，用户看不出「我该改哪里」。这里按错误码
/// 给出具体动作，避免用户在「是不是权限问题/是不是网络问题」之间瞎猜。
///
/// 保持 `pub(crate)` 以便单测直接覆盖。
fn explain_cos_error(status: reqwest::StatusCode, body: &str) -> String {
    let code = cos_error_code(body).unwrap_or_default();
    let hint = match code.as_str() {
        "InvalidAccessKeyId" => Some(
            "SecretId 无效。腾讯云的 SecretId 必须以 `AKID` 开头；\
             以 `LTAI` 开头的是阿里云 AccessKey，在这里用不了。\
             请到腾讯云控制台「访问管理 → API 密钥管理」重新复制 SecretId 与 SecretKey。",
        ),
        "SignatureDoesNotMatch" => Some(
            "SecretKey 不正确（签名校验失败）。请重新复制完整的 SecretKey，\
             注意不要漏掉结尾字符。",
        ),
        "NoSuchBucket" => Some(
            "桶不存在。腾讯云桶名必须带 APPID 后缀，形如 `my-pomotroid-1305415837`；\
             只填 `my-pomotroid` 会找不到桶。",
        ),
        "AccessDenied" => Some(
            "没有权限。请确认该密钥所属账号/子账号被授予了这个桶的读写权限\
             （需要 GetObject、PutObject、HeadObject、GetBucket）。",
        ),
        "RequestTimeTooSkewed" => Some("本机系统时间偏差过大，请校准系统时间后重试。"),
        _ => None,
    };

    let mut msg = match hint {
        Some(h) => format!("COS 同步失败：{h}"),
        None => format!("COS 返回 {status}"),
    };
    if !code.is_empty() {
        msg.push_str(&format!("（错误码 {code}）"));
    }
    if hint.is_none() {
        // 只对未知错误附带原始响应体，已知错误不必再刷一屏 XML。
        msg.push_str(&format!(": {body}"));
    }
    msg
}

/// 从 COS 的 XML 错误体里抽出 `<Code>` 内容。
fn cos_error_code(body: &str) -> Option<String> {
    let start = body.find("<Code>")? + "<Code>".len();
    let end = body[start..].find("</Code>")? + start;
    Some(body[start..end].trim().to_string())
}

/// 保存配置前的静态校验，返回第一条要用户改的问题。
///
/// 这两条错误占了 COS 同步失败的绝大多数，而且都不会自愈 —— 与其让用户
/// 等到第一次同步失败、再去猜「是权限还是网络」，不如在保存时直接指出字段。
pub fn validate_config(access_key_id: &str, bucket: &str) -> Option<String> {
    let id = SyncConfig::sanitize(access_key_id);
    if !id.is_empty() && !id.starts_with("AKID") {
        let hint = if id.starts_with("LTAI") {
            "以 `LTAI` 开头的是阿里云 AccessKey，在腾讯云 COS 上用不了；\
             腾讯云的 SecretId 以 `AKID` 开头。"
        } else {
            "腾讯云的 SecretId 以 `AKID` 开头。"
        };
        return Some(format!(
            "SecretId 格式不对：{hint}\
             请到腾讯云控制台「访问管理 → API 密钥管理」重新复制。"
        ));
    }

    let name = SyncConfig {
        bucket: bucket.to_string(),
        ..Default::default()
    }
    .bucket_name();
    if !name.is_empty() && !looks_like_cos_bucket(&name) {
        return Some(format!(
            "桶名 `{name}` 缺少 APPID 后缀。腾讯云 COS 的桶名形如 \
             `my-pomotroid-1305415837`（末尾是数字 APPID），请到控制台复制完整桶名。"
        ));
    }
    None
}

/// 桶名末尾是否带 `-<数字>` 的 APPID 后缀。
fn looks_like_cos_bucket(name: &str) -> bool {
    match name.rsplit_once('-') {
        Some((prefix, appid)) => {
            !prefix.is_empty()
                && appid.len() >= 5
                && appid.chars().all(|c| c.is_ascii_digit())
        }
        None => false,
    }
}

/// 统一的错误响应处理：把 `COX 返回 xxx: <Error>...` 收敛成可读提示。
fn cos_failure(status: reqwest::StatusCode, body: &str) -> String {
    explain_cos_error(status, body)
}

/// 读取远端对象。返回 (bytes, etag)；对象不存在时返回 (None, None)。
async fn get_object(
    cfg: &SyncConfig,
    region: &str,
    key: &str,
) -> Result<(Option<Vec<u8>>, Option<String>), String> {
    let uri_path = format!("/{key}");
    let host = cfg.host_in(region);
    let auth = cos_authorization(
        &cfg.key_id(),
        &cfg.key_secret(),
        "get",
        &uri_path,
        "",
        &[("host", &host)],
    );

    let resp = client()
        .get(cfg.url_in(region, key))
        .header("Authorization", auth)
        .send()
        .await
        .map_err(|e| format!("请求失败: {e}"))?;

    if resp.status() == reqwest::StatusCode::NOT_FOUND {
        return Ok((None, None));
    }
    if !resp.status().is_success() {
        let status = resp.status();
        let body = resp.text().await.unwrap_or_default();
        return Err(cos_failure(status, &body));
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
async fn head_etag(cfg: &SyncConfig, region: &str, key: &str) -> Result<Option<String>, String> {
    let uri_path = format!("/{key}");
    let host = cfg.host_in(region);
    let auth = cos_authorization(
        &cfg.key_id(),
        &cfg.key_secret(),
        "head",
        &uri_path,
        "",
        &[("host", &host)],
    );

    let resp = client()
        .head(cfg.url_in(region, key))
        .header("Authorization", auth)
        .send()
        .await
        .map_err(|e| format!("请求失败: {e}"))?;

    if resp.status() == reqwest::StatusCode::NOT_FOUND {
        return Ok(None);
    }
    if !resp.status().is_success() {
        let status = resp.status();
        let body = resp.text().await.unwrap_or_default();
        return Err(cos_failure(status, &body));
    }
    Ok(resp
        .headers()
        .get("ETag")
        .and_then(|v| v.to_str().ok())
        .map(|s| s.to_string()))
}

/// 写入远端对象。
async fn put_object(
    cfg: &SyncConfig,
    region: &str,
    key: &str,
    body: Vec<u8>,
) -> Result<(), String> {
    let uri_path = format!("/{key}");
    let host = cfg.host_in(region);
    let content_type = "application/json";
    let auth = cos_authorization(
        &cfg.key_id(),
        &cfg.key_secret(),
        "put",
        &uri_path,
        "",
        &[("content-type", content_type), ("host", &host)],
    );

    let resp = client()
        .put(cfg.url_in(region, key))
        .header("Authorization", auth)
        .header("Content-Type", content_type)
        .body(body)
        .send()
        .await
        .map_err(|e| format!("请求失败: {e}"))?;

    if !resp.status().is_success() {
        let status = resp.status();
        let text = resp.text().await.unwrap_or_default();
        return Err(cos_failure(status, &text));
    }
    Ok(())
}

/// 读取设备清单；不存在时返回空清单。
async fn fetch_manifest(cfg: &SyncConfig, region: &str) -> Result<Manifest, String> {
    let (raw, _) = get_object(cfg, region, MANIFEST_KEY).await?;
    Ok(raw
        .and_then(|b| serde_json::from_slice::<Manifest>(&b).ok())
        .unwrap_or_default())
}

async fn push_manifest(cfg: &SyncConfig, region: &str, manifest: &Manifest) -> Result<(), String> {
    let body = serde_json::to_vec_pretty(manifest).map_err(|e| e.to_string())?;
    put_object(cfg, region, MANIFEST_KEY, body).await
}

/// 某设备某个分片的对象 key。
fn shard_key(id: &str, seq: u32) -> String {
    format!("{DEVICE_PREFIX}{id}/{seq}.json")
}

/// 旧版（单文件全量）设备文件的 key，仅用于升级时回退读取。
fn legacy_device_key(id: &str) -> String {
    format!("{DEVICE_PREFIX}{id}.json")
}

/// 读取某设备的一个分片。
async fn fetch_shard(
    cfg: &SyncConfig,
    region: &str,
    id: &str,
    seq: u32,
) -> Result<Option<DevicePayload>, String> {
    let (raw, _) = get_object(cfg, region, &shard_key(id, seq)).await?;
    Ok(raw.and_then(|b| serde_json::from_slice::<DevicePayload>(&b).ok()))
}

/// 读取旧版单文件设备数据（升级兼容）。
async fn fetch_legacy_device(
    cfg: &SyncConfig,
    region: &str,
    id: &str,
) -> Result<Option<DevicePayload>, String> {
    let (raw, _) = get_object(cfg, region, &legacy_device_key(id)).await?;
    Ok(raw.and_then(|b| serde_json::from_slice::<DevicePayload>(&b).ok()))
}

/// 写入某设备的一个分片。
async fn push_shard(
    cfg: &SyncConfig,
    region: &str,
    id: &str,
    seq: u32,
    payload: &DevicePayload,
) -> Result<(), String> {
    let body = serde_json::to_vec(payload).map_err(|e| e.to_string())?;
    put_object(cfg, region, &shard_key(id, seq), body).await
}

// ---------------------------------------------------------------------------
// 本地读写
// ---------------------------------------------------------------------------

/// 把远端记录并入本地，返回新增条数。
///
/// 去重键是 `(started_at, round_type)`，但**不能**只跳过已存在的键：
/// 番茄开始时先插入 `completed = 0` 并推送，结束时只把本地改成 `completed = 1`。
/// 若对端只收到过 `completed = 0` 的版本，它本地已有该键，简单跳过就会让
/// 「完成」永远同步不过去，两端统计各算各的。因此已存在时要按需升级状态。
fn merge_into_local(db: &DbState, remote: &[SyncSession]) -> Result<usize, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;

    // 用 (started_at, round_type) 作为去重键，同时记下本地 completed 状态
    let mut existing: HashMap<(i64, String), bool> = HashMap::new();
    {
        let mut stmt = conn
            .prepare("SELECT started_at, round_type, completed FROM sessions")
            .map_err(|e| e.to_string())?;
        let rows = stmt
            .query_map([], |r| {
                Ok((
                    (r.get::<_, i64>(0)?, r.get::<_, String>(1)?),
                    r.get::<_, i64>(2)? == 1,
                ))
            })
            .map_err(|e| e.to_string())?;
        for row in rows.flatten() {
            existing.insert(row.0, row.1);
        }
    }

    let mut added = 0usize;
    for s in remote {
        let key = (s.started_at, s.round_type.clone());
        if let Some(&local_completed) = existing.get(&key) {
            // 本地是未完成、远端已完成 → 升级为已完成（不重复计数）
            if s.completed && !local_completed {
                conn.execute(
                    "UPDATE sessions SET completed = 1, ended_at = ?1, synced = 1
                      WHERE started_at = ?2 AND round_type = ?3",
                    params![s.started_at + s.duration_secs, s.started_at, s.round_type],
                )
                .map_err(|e| e.to_string())?;
                existing.insert(key, true);
            }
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
        existing.insert(key, s.completed);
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

/// 拉取某设备自 `seen_seq` 之后的所有分片并合并。
///
/// 返回 (下载条数, 本地新增条数, 已见到的最大分片序号)。
async fn pull_device(
    db: &DbState,
    cfg: &SyncConfig,
    region: &str,
    entry: &DeviceEntry,
    seen_seq: Option<u32>,
) -> Result<(usize, usize, Option<u32>), String> {
    let mut pulled = 0usize;
    let mut merged = 0usize;
    let mut max_seq = seen_seq;

    // 旧版单文件：manifest 里没有 shards 时回退读一次，保证升级后不丢历史数据
    if entry.shards.is_empty() {
        if let Some(payload) = fetch_legacy_device(cfg, region, &entry.id).await? {
            pulled += payload.sessions.len();
            merged += merge_into_local(db, &payload.sessions)?;
        }
        return Ok((pulled, merged, max_seq));
    }

    for seq in entry.shards_after(seen_seq) {
        let Some(payload) = fetch_shard(cfg, region, &entry.id, seq).await? else {
            // 分片被压缩清理掉了，跳过；压缩后的新分片序号更大，会被后续拉到
            continue;
        };
        pulled += payload.sessions.len();
        merged += merge_into_local(db, &payload.sessions)?;
        max_seq = Some(max_seq.map_or(seq, |m| m.max(seq)));
    }
    Ok((pulled, merged, max_seq))
}

/// 双向增量同步。
///
/// 1. 读 manifest（几百字节），找出各设备还有哪些分片没拉过；
/// 2. 只下载这些分片并合并；
/// 3. 把本地待同步记录写成**新分片**（绝不覆盖旧分片）。
pub async fn sync_now(db: DbState, cfg: SyncConfig) -> Result<SyncResult, String> {
    if !cfg.is_configured() {
        return Err("请先填写 SecretId、SecretKey 和 Bucket".to_string());
    }

    let region = resolve_region(&db, &cfg).await?;
    let me = device_id();
    let mut manifest = fetch_manifest(&cfg, &region).await?;

    // --- 拉取：只下载没见过的分片 ---
    let mut pulled = 0usize;
    let mut merged = 0usize;
    let seen = read_seen_devices(&db)?;

    for entry in manifest.devices.clone() {
        if entry.id == me {
            continue;
        }
        let seen_seq = seen.get(&entry.id).copied();
        let (p, m, max_seq) = pull_device(&db, &cfg, &region, &entry, seen_seq).await?;
        pulled += p;
        merged += m;
        if let Some(seq) = max_seq {
            remember_seen_device(&db, &entry.id, seq)?;
        }
    }

    // --- 推送：把待同步记录写成新分片 ---
    let pending = read_pending_push(&db)?;
    let pushed = pending.len();
    let mut mine = manifest.find(&me).cloned().unwrap_or_else(|| DeviceEntry::new(me.clone()));

    if pushed > 0 || mine.shards.is_empty() {
        let now = now_unix();
        let total = count_local(&db)?;
        let seq = mine.next_seq;
        let payload = DevicePayload {
            version: 2,
            device: me.clone(),
            updated_at: now,
            sessions: pending.clone(),
        };
        push_shard(&cfg, &region, &me, seq, &payload).await?;
        // 推送成功后才置脏标记，失败则下次重试
        mark_synced(&db, &pending)?;

        mine.shards.push(seq);
        mine.next_seq = seq + 1;
        mine.updated_at = now;
        mine.count = total;

        // 分片过多时压缩：把所有分片并成一个新分片，旧分片成为孤儿对象
        if mine.shards.len() > MAX_SHARDS {
            if let Some(compacted) = compact_device(&cfg, &region, &me, &mine).await? {
                mine = compacted;
            }
        }

        manifest.upsert(mine);
        // manifest 写失败必须回滚脏标记：否则分片已上传但清单没登记，
        // 对端永远发现不了这批数据（孤儿分片），等于静默丢数据。
        // 回滚后下次重试会再写一个新分片，对端按 (started_at, round_type) 去重。
        if let Err(e) = push_manifest(&cfg, &region, &manifest).await {
            let _ = unmark_synced(&db, &pending);
            return Err(e);
        }
        write_setting(&db, "sync_last_pushed_ts", &now.to_string())?;
    }

    Ok(SyncResult {
        pushed,
        pulled,
        merged,
        message: format!("已同步：上传 {pushed} 条新增，拉取 {pulled} 条，本地新增 {merged} 条"),
    })
}

/// 把某设备的所有分片合并成一个新分片，返回更新后的清单条目。
///
/// 新分片序号取 `next_seq`（仍是最大值），对端按 `seq > seen` 规则会下载它。
/// 旧分片不删除（COS 删除要额外请求，且孤儿对象只占存储不产生流量）。
async fn compact_device(
    cfg: &SyncConfig,
    region: &str,
    me: &str,
    entry: &DeviceEntry,
) -> Result<Option<DeviceEntry>, String> {
    let mut all: Vec<SyncSession> = Vec::new();
    for &seq in &entry.shards {
        if let Some(p) = fetch_shard(cfg, region, me, seq).await? {
            all.extend(p.sessions);
        }
    }
    if all.is_empty() {
        return Ok(None);
    }
    // 按 (started_at, round_type) 去重，保留 completed = true 的版本
    let mut dedup: HashMap<(i64, String), SyncSession> = HashMap::new();
    for s in all {
        let key = (s.started_at, s.round_type.clone());
        match dedup.get(&key) {
            Some(prev) if prev.completed => {}
            _ => {
                dedup.insert(key, s);
            }
        }
    }
    let mut sessions: Vec<SyncSession> = dedup.into_values().collect();
    sessions.sort_by_key(|s| s.started_at);

    let seq = entry.next_seq;
    let now = now_unix();
    push_shard(
        cfg,
        region,
        me,
        seq,
        &DevicePayload {
            version: 2,
            device: me.to_string(),
            updated_at: now,
            sessions,
        },
    )
    .await?;

    Ok(Some(DeviceEntry {
        id: me.to_string(),
        updated_at: now,
        count: entry.count,
        shards: vec![seq],
        next_seq: seq + 1,
    }))
}

/// 只拉取（不推送）。
pub async fn pull_only(db: DbState, cfg: SyncConfig) -> Result<SyncResult, String> {
    if !cfg.is_configured() {
        return Err("请先填写 SecretId、SecretKey 和 Bucket".to_string());
    }
    let region = resolve_region(&db, &cfg).await?;
    let me = device_id();
    let manifest = fetch_manifest(&cfg, &region).await?;
    let seen = read_seen_devices(&db)?;

    let mut pulled = 0usize;
    let mut merged = 0usize;
    for entry in manifest.devices {
        if entry.id == me {
            continue;
        }
        let (p, m, max_seq) =
            pull_device(&db, &cfg, &region, &entry, seen.get(&entry.id).copied()).await?;
        pulled += p;
        merged += m;
        if let Some(seq) = max_seq {
            remember_seen_device(&db, &entry.id, seq)?;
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
        return Err("请先填写 SecretId、SecretKey 和 Bucket".to_string());
    }
    let region = resolve_region(&db, &cfg).await?;
    let me = device_id();
    let mut manifest = fetch_manifest(&cfg, &region).await?;

    let pending = read_pending_push(&db)?;
    let pushed = pending.len();
    let mut mine = manifest.find(&me).cloned().unwrap_or_else(|| DeviceEntry::new(me.clone()));

    if pushed > 0 || mine.shards.is_empty() {
        let now = now_unix();
        let total = count_local(&db)?;
        let seq = mine.next_seq;
        push_shard(
            &cfg,
            &region,
            &me,
            seq,
            &DevicePayload {
                version: 2,
                device: me.clone(),
                updated_at: now,
                sessions: pending.clone(),
            },
        )
        .await?;
        mark_synced(&db, &pending)?;

        mine.shards.push(seq);
        mine.next_seq = seq + 1;
        mine.updated_at = now;
        mine.count = total;

        if mine.shards.len() > MAX_SHARDS {
            if let Some(compacted) = compact_device(&cfg, &region, &me, &mine).await? {
                mine = compacted;
            }
        }

        manifest.upsert(mine);
        // manifest 写失败必须回滚脏标记，否则分片成为孤儿、对端永远发现不了
        if let Err(e) = push_manifest(&cfg, &region, &manifest).await {
            let _ = unmark_synced(&db, &pending);
            return Err(e);
        }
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

    let region = resolve_region(&db, &cfg).await?;
    let remote_etag = head_etag(&cfg, &region, MANIFEST_KEY).await?;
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
    let etag = head_etag(&cfg, &region, MANIFEST_KEY).await?;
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

/// 读取所有待推送的本地记录（`synced = 0`）。
///
/// 不能用 `started_at > last_pushed_ts`：番茄开始时插入并推送后，
/// `last_pushed_ts` 就被推到当前时间，而结束时只更新 `completed`，
/// `started_at` 不变，完成状态永远推不出去。
fn read_pending_push(db: &DbState) -> Result<Vec<SyncSession>, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let mut stmt = conn
        .prepare(
            "SELECT started_at, round_type, duration_secs, completed
               FROM sessions
              WHERE synced = 0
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

/// 推送成功后把对应记录标记为已同步。
fn mark_synced(db: &DbState, sessions: &[SyncSession]) -> Result<(), String> {
    set_synced(db, sessions, 1)
}

/// 回滚脏标记（manifest 写失败时用），让下次同步重试这批记录。
fn unmark_synced(db: &DbState, sessions: &[SyncSession]) -> Result<(), String> {
    set_synced(db, sessions, 0)
}

fn set_synced(db: &DbState, sessions: &[SyncSession], flag: i64) -> Result<(), String> {
    if sessions.is_empty() {
        return Ok(());
    }
    let conn = db.lock().map_err(|e| e.to_string())?;
    let mut stmt = conn
        .prepare(
            "UPDATE sessions SET synced = ?1
              WHERE started_at = ?2 AND round_type = ?3",
        )
        .map_err(|e| e.to_string())?;
    for s in sessions {
        stmt.execute(params![flag, s.started_at, s.round_type])
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}

fn count_local(db: &DbState) -> Result<usize, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let n: i64 = conn
        .query_row("SELECT COUNT(*) FROM sessions", [], |r| r.get(0))
        .map_err(|e| e.to_string())?;
    Ok(n as usize)
}

/// 本地数据指纹：记录条数 + 最新 started_at + 待同步条数。
///
/// 必须包含待同步条数：番茄完成时只更新 `completed`/`synced`，
/// 条数与 `started_at` 都不变，否则「完成」这个变化检测不到，
/// 轮询会误判为「本地无变化」而跳过同步。
fn local_fingerprint(db: &DbState) -> Result<String, String> {
    let conn = db.lock().map_err(|e| e.to_string())?;
    let (count, max_ts, pending): (i64, i64, i64) = conn
        .query_row(
            "SELECT COUNT(*), COALESCE(MAX(started_at), 0),
                    COALESCE(SUM(CASE WHEN synced = 0 THEN 1 ELSE 0 END), 0)
               FROM sessions",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .map_err(|e| e.to_string())?;
    Ok(format!("{count}:{max_ts}:{pending}"))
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

/// 已同步过的设备分片序号：`id -> 已见的最大 seq`，存成一行 JSON。
///
/// 旧版（阿里云 OSS 单文件覆盖）存的是 `id -> updated_at 时间戳`，
/// 时间戳（如 1796007620）会被当成分片序号，导致 `seq > seen` 把所有分片
/// 都过滤掉 —— 永远拉不到数据。分片序号是从 0 开始的小整数，因此把明显
/// 超出合理范围的值视为旧格式并丢弃，让该设备重新全量拉取一次
/// （合并按 `(started_at, round_type)` 去重，幂等，不会重复计数）。
fn read_seen_devices(db: &DbState) -> Result<HashMap<String, u32>, String> {
    let raw = read_setting(db, "sync_seen_devices")?;
    let parsed: HashMap<String, u32> = serde_json::from_str(&raw).unwrap_or_default();
    Ok(parsed
        .into_iter()
        .filter(|(_, seq)| *seq <= 10_000)
        .collect())
}

fn remember_seen_device(db: &DbState, id: &str, seq: u32) -> Result<(), String> {
    let mut seen = read_seen_devices(db)?;
    let cur = seen.get(id).copied();
    seen.insert(id.to_string(), cur.map_or(seq, |c| c.max(seq)));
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
    fn cos_error_code_extracted_from_xml() {
        let body = "<?xml version='1.0' encoding='utf-8' ?>\n<Error>\n\
                    \x20 <Code>InvalidAccessKeyId</Code>\n\
                    \x20 <Message>The Access Key Id you provided does not exist</Message>\n\
                    </Error>";
        assert_eq!(cos_error_code(body).as_deref(), Some("InvalidAccessKeyId"));
        assert_eq!(cos_error_code("plain text"), None);
    }

    #[test]
    fn access_key_error_mentions_akid_prefix() {
        let msg = explain_cos_error(
            reqwest::StatusCode::FORBIDDEN,
            "<Error><Code>InvalidAccessKeyId</Code><Message>x</Message></Error>",
        );
        // 必须点明 AKID 前缀，否则用户不知道该换密钥而不是换桶
        assert!(msg.contains("AKID"), "got: {msg}");
        assert!(msg.contains("InvalidAccessKeyId"), "got: {msg}");
        // 已知错误不应把整段 XML 再抛给用户
        assert!(!msg.contains("<Message>"), "got: {msg}");
    }

    #[test]
    fn bucket_error_mentions_appid_suffix() {
        let msg = explain_cos_error(
            reqwest::StatusCode::NOT_FOUND,
            "<Error><Code>NoSuchBucket</Code></Error>",
        );
        assert!(msg.contains("APPID"), "got: {msg}");
    }

    #[test]
    fn unknown_error_keeps_raw_body() {
        let msg = explain_cos_error(
            reqwest::StatusCode::BAD_REQUEST,
            "<Error><Code>SomethingWeird</Code></Error>",
        );
        assert!(msg.contains("SomethingWeird"), "got: {msg}");
        assert!(msg.contains("<Error>"), "got: {msg}");
    }

    #[test]
    fn aliyun_key_is_rejected_with_specific_hint() {
        // 用户实际踩过的坑：把阿里云 AccessKey 填进腾讯云配置
        let msg = validate_config("LTAI5t5XzZEtTnsYkpik1djn", "my-pomotroid-1305415837")
            .expect("should reject");
        assert!(msg.contains("阿里云"), "got: {msg}");
        assert!(msg.contains("AKID"), "got: {msg}");
    }

    #[test]
    fn tencent_key_passes() {
        assert!(validate_config("AKIDEXAMPLE0000000000000000000000", "my-pomotroid-1305415837")
            .is_none());
    }

    #[test]
    fn bucket_without_appid_is_rejected() {
        let msg = validate_config("AKIDEXAMPLE0000000000000000000000", "my-pomotroid")
            .expect("should reject");
        assert!(msg.contains("APPID"), "got: {msg}");
    }

    #[test]
    fn empty_config_is_not_validated_eagerly() {
        // 允许先清空再填，避免「填一半保存就报错」
        assert!(validate_config("", "").is_none());
    }

    #[test]
    fn bucket_appid_detection() {
        assert!(looks_like_cos_bucket("my-pomotroid-1305415837"));
        assert!(looks_like_cos_bucket("b-12345"));
        assert!(!looks_like_cos_bucket("my-pomotroid"));
        assert!(!looks_like_cos_bucket("my-pomotroid-"));
        assert!(!looks_like_cos_bucket("-1234567"));
        assert!(!looks_like_cos_bucket("my-bucket-abc"));
    }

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
            bucket: "mybucket-1250000000".into(),
            endpoint: String::new(),
            ..Default::default()
        };
        // 留空时不再写死默认地域，而是交给 detect_region 自动探测
        assert_eq!(c.region(), None);
        assert_eq!(
            c.host_in("ap-shanghai"),
            "mybucket-1250000000.cos.ap-shanghai.myqcloud.com"
        );
        assert_eq!(
            c.url_in("ap-shanghai", MANIFEST_KEY),
            "https://mybucket-1250000000.cos.ap-shanghai.myqcloud.com/pomotroid/manifest.json"
        );
    }

    #[test]
    fn endpoint_accepts_region_or_full_host() {
        // 直接填 region
        let c = SyncConfig {
            bucket: "b-1250000000".into(),
            endpoint: "ap-shanghai".into(),
            ..Default::default()
        };
        assert_eq!(c.region(), Some("ap-shanghai".to_string()));
        assert_eq!(c.host_in("ap-shanghai"), "b-1250000000.cos.ap-shanghai.myqcloud.com");

        // 粘贴完整域名（带协议与尾斜杠）
        let c = SyncConfig {
            bucket: "b-1250000000".into(),
            endpoint: "https://b-1250000000.cos.ap-beijing.myqcloud.com/".into(),
            ..Default::default()
        };
        assert_eq!(c.region(), Some("ap-beijing".to_string()));
        assert_eq!(c.host_in("ap-beijing"), "b-1250000000.cos.ap-beijing.myqcloud.com");
    }

    /// 用户把完整域名粘进 Bucket 字段时，桶名与地域都要能正确拆出来。
    #[test]
    fn bucket_field_accepts_full_host() {
        let c = SyncConfig {
            bucket: "my-pomotroid-1305415837.cos.ap-shanghai.myqcloud.com".into(),
            ..Default::default()
        };
        assert_eq!(c.bucket_name(), "my-pomotroid-1305415837");
        assert_eq!(c.region(), Some("ap-shanghai".to_string()));
        assert_eq!(
            c.host_in("ap-shanghai"),
            "my-pomotroid-1305415837.cos.ap-shanghai.myqcloud.com"
        );
    }

    /// 纯桶名不能被误当成地域。
    #[test]
    fn plain_bucket_name_is_not_a_region() {
        let c = SyncConfig {
            bucket: "my-pomotroid-1305415837".into(),
            ..Default::default()
        };
        assert_eq!(c.bucket_name(), "my-pomotroid-1305415837");
        assert_eq!(c.region(), None, "纯桶名应触发自动探测");
    }

    /// 候选地域列表必须覆盖国内主要地域，且不含重复项。
    #[test]
    fn candidate_regions_are_sane() {
        assert!(CANDIDATE_REGIONS.contains(&"ap-shanghai"));
        assert!(CANDIDATE_REGIONS.contains(&"ap-guangzhou"));
        assert!(CANDIDATE_REGIONS.contains(&"ap-beijing"));
        let mut sorted = CANDIDATE_REGIONS.to_vec();
        sorted.sort_unstable();
        sorted.dedup();
        assert_eq!(sorted.len(), CANDIDATE_REGIONS.len(), "候选地域不应重复");
    }

    #[test]
    fn cos_authorization_has_required_fields() {
        let auth = cos_authorization(
            "AKIDEXAMPLE",
            "SECRET",
            "get",
            "/pomotroid/manifest.json",
            "",
            &[("host", "bucket-1250000000.cos.ap-guangzhou.myqcloud.com")],
        );
        assert!(auth.contains("q-sign-algorithm=sha1"));
        assert!(auth.contains("q-ak=AKIDEXAMPLE"));
        assert!(auth.contains("q-header-list=host"));
        assert!(auth.contains("q-url-param-list="));
        assert!(auth.contains("q-signature="));
        // 签名必须是 40 位十六进制
        let sig = auth.split("q-signature=").nth(1).unwrap();
        assert_eq!(sig.len(), 40);
        assert!(sig.chars().all(|c| c.is_ascii_hexdigit()));
    }

    #[test]
    fn cos_authorization_changes_with_secret() {
        let headers = [("host", "b-1250000000.cos.ap-guangzhou.myqcloud.com")];
        let a = cos_authorization("AKID", "SECRET1", "get", "/k", "", &headers);
        let b = cos_authorization("AKID", "SECRET2", "get", "/k", "", &headers);
        assert_ne!(
            a.split("q-signature=").nth(1),
            b.split("q-signature=").nth(1)
        );
    }

    #[test]
    fn cos_headers_are_sorted_and_url_encoded() {
        // 头名排序 + 头名小写 + `k=v&` 连接（不是 HTTP 的 `k: v` 形式）
        let (http_headers, header_list) = cos_headers(&[
            ("Host", "Bucket-1250000000.COS.ap-guangzhou.myqcloud.com"),
            ("Content-Type", "application/json"),
        ]);
        assert_eq!(header_list, "content-type;host");
        assert_eq!(
            http_headers,
            "content-type=application%2Fjson&host=Bucket-1250000000.COS.ap-guangzhou.myqcloud.com"
        );
    }

    #[test]
    fn uri_encode_keeps_unreserved_only() {
        assert_eq!(uri_encode("aZ0-_.~"), "aZ0-_.~");
        assert_eq!(uri_encode("a/b c"), "a%2Fb%20c");
        assert_eq!(uri_encode("中"), "%E4%B8%AD");
    }

    #[test]
    fn query_names_are_sorted() {
        assert_eq!(query_names("b=2&a=1"), "a;b");
        assert_eq!(query_names(""), "");
    }

    /// 固定向量：与腾讯云官方 Go SDK（`cos-go-sdk-v5/auth.go`）算法逐字节一致。
    /// 期望值由独立实现（Node.js，镜像 Go SDK 的 `safeURLEncode`/`valuesSignMap`）算出。
    #[test]
    fn cos_signature_matches_reference_vector() {
        let auth = cos_authorization_at(
            "AKIDEXAMPLE",
            "SECRET",
            "put",
            "/pomotroid/sessions.json",
            "",
            &[
                ("content-type", "application/json"),
                ("host", "pomotroid-1250000000.cos.ap-guangzhou.myqcloud.com"),
            ],
            "1700000000;1700003600",
        );
        assert_eq!(
            auth,
            "q-sign-algorithm=sha1&q-ak=AKIDEXAMPLE\
             &q-sign-time=1700000000;1700003600&q-key-time=1700000000;1700003600\
             &q-header-list=content-type;host&q-url-param-list=\
             &q-signature=330a7afb38e40d3cbff819d2db8a6c49c2c7b2ce"
        );
    }

    /// 官方文档示例：GET /testfile2.txt，仅 host 参与签名。
    ///
    /// 注意：SecretId/SecretKey 用合成值（不是文档里的真实示例密钥），
    /// 否则会被 GitHub 密钥扫描判定为泄露并阻止推送。签名算法与文档一致，
    /// 期望值由独立实现（镜像官方 Go SDK）算出。
    #[test]
    fn cos_signature_matches_official_doc_example() {
        let auth = cos_authorization_at(
            "AKIDDOCSAMPLE0000000000000000000000",
            "DOCSAMPLEKEY0000000000000000000000",
            "get",
            "/testfile2.txt",
            "",
            &[("host", "examplebucket-1250000000.cos.ap-beijing.myqcloud.com")],
            "1417773892;1417853898",
        );
        assert_eq!(
            auth.split("q-signature=").nth(1).unwrap(),
            "2ae5a7d609426fa68ab27c001f19c46c04226269"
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
            shards: vec![0],
            next_seq: 1,
        });
        m.upsert(DeviceEntry {
            id: "a".into(),
            updated_at: 2,
            count: 9,
            shards: vec![0, 1],
            next_seq: 2,
        });
        assert_eq!(m.devices.len(), 1);
        assert_eq!(m.find("a").unwrap().updated_at, 2);
        assert_eq!(m.find("a").unwrap().count, 9);
        assert_eq!(m.find("a").unwrap().shards, vec![0, 1]);
    }

    #[test]
    fn shard_key_is_namespaced() {
        assert_eq!(shard_key("pc-abc", 3), "pomotroid/devices/pc-abc/3.json");
    }

    #[test]
    fn shards_after_filters_seen() {
        let e = DeviceEntry {
            id: "a".into(),
            updated_at: 0,
            count: 0,
            shards: vec![0, 1, 2, 5],
            next_seq: 6,
        };
        assert_eq!(e.shards_after(None), vec![0, 1, 2, 5]);
        assert_eq!(e.shards_after(Some(1)), vec![2, 5]);
        assert_eq!(e.shards_after(Some(5)), Vec::<u32>::new());
    }

    /// 旧版 manifest（无 shards 字段）必须能反序列化，否则升级后读不到云端数据。
    #[test]
    fn manifest_deserializes_legacy_entries() {
        let raw = r#"{"version":2,"devices":[{"id":"pc","updated_at":100,"count":7}]}"#;
        let m: Manifest = serde_json::from_str(raw).unwrap();
        let e = m.find("pc").unwrap();
        assert_eq!(e.count, 7);
        assert!(e.shards.is_empty());
        assert_eq!(e.next_seq, 0);
    }

    /// 旧 `seen_devices` 存的是时间戳，必须被丢弃，否则 `seq > seen`
    /// 会把所有分片过滤掉，永远拉不到数据。
    #[test]
    fn legacy_seen_timestamps_are_discarded() {
        let conn = rusqlite::Connection::open_in_memory().unwrap();
        crate::db::migrations::run(&conn).unwrap();
        let db: DbState = std::sync::Arc::new(std::sync::Mutex::new(conn));
        write_setting(&db, "sync_seen_devices", r#"{"phone":1796007620,"pc":3}"#).unwrap();
        let seen = read_seen_devices(&db).unwrap();
        assert!(!seen.contains_key("phone"), "时间戳必须被丢弃");
        assert_eq!(seen.get("pc"), Some(&3));
    }

    #[test]
    fn device_id_is_stable_and_readable() {
        let a = device_id();
        let b = device_id();
        assert_eq!(a, b, "同一台机器必须得到相同 ID");
        assert!(a.contains('-'), "ID 应包含主机名与哈希分隔符");
    }
}
