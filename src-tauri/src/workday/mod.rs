//! 中国法定工作日查询。
//!
//! 中国的调休制度意味着「周六周日可能是工作日，周一至周五可能是休息日」，
//! 因此不能简单用星期几判断，必须查法定节假日表。
//!
//! # 多源策略
//!
//! 公司网络限制较多，单一接口随时可能不可用，因此按顺序尝试：
//!
//! 1. `timor.tech` —— 免费、无需 key、返回 JSON
//! 2. `api.apihubs.cn` —— 备用公共接口
//! 3. 本地缓存 —— 上次成功查询的结果（按日期缓存，跨天失效）
//! 4. 兜底 —— 周一至周五视为工作日
//!
//! 查询结果按「日期」缓存到 settings 表，同一天内不重复请求。

use serde::Deserialize;

use crate::db::DbState;

/// 缓存键前缀。
const CACHE_PREFIX: &str = "workday_cache_";

/// 查询结果。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct WorkdayInfo {
    /// 是否法定工作日。
    pub is_workday: bool,
    /// 是否来自缓存（用于日志）。
    pub from_cache: bool,
}

/// 查询指定日期（`YYYY-MM-DD`）是否法定工作日。
///
/// 结果会缓存到 settings 表，同一天内不重复请求网络。
pub async fn is_workday(db: &DbState, date: &str) -> WorkdayInfo {
    // 1. 先看缓存
    if let Some(cached) = read_cache(db, date) {
        return WorkdayInfo {
            is_workday: cached,
            from_cache: true,
        };
    }

    // 2. 依次尝试各数据源
    for source in SOURCES {
        match source.fetch(date).await {
            Ok(Some(v)) => {
                write_cache(db, date, v);
                log::debug!("[workday] {date} = {v}（来源 {}）", source.name());
                return WorkdayInfo {
                    is_workday: v,
                    from_cache: false,
                };
            }
            Ok(None) => log::debug!("[workday] {} 无 {date} 数据", source.name()),
            Err(e) => log::warn!("[workday] {} 查询失败: {e}", source.name()),
        }
    }

    // 3. 全部失败 → 按星期几兜底
    let fallback = weekday_fallback(date);
    log::warn!("[workday] 所有数据源失败，{date} 按星期兜底为 {fallback}");
    WorkdayInfo {
        is_workday: fallback,
        from_cache: false,
    }
}

// ---------------------------------------------------------------------------
// 数据源
// ---------------------------------------------------------------------------

struct Source {
    name: &'static str,
    url: fn(&str) -> String,
    parse: fn(&str) -> Option<bool>,
}

impl Source {
    fn name(&self) -> &'static str {
        self.name
    }

    async fn fetch(&self, date: &str) -> Result<Option<bool>, String> {
        let resp = reqwest::Client::builder()
            .user_agent("pomotroid/1.9")
            .timeout(std::time::Duration::from_secs(8))
            .build()
            .map_err(|e| e.to_string())?
            .get((self.url)(date))
            .send()
            .await
            .map_err(|e| e.to_string())?;

        if !resp.status().is_success() {
            return Err(format!("HTTP {}", resp.status()));
        }
        let body = resp.text().await.map_err(|e| e.to_string())?;
        Ok((self.parse)(&body))
    }
}

static SOURCES: &[Source] = &[
    // timor.tech：{"code":0,"type":{"type":0|1|2|3}}
    // type: 0=工作日 1=周末 2=节日 3=调休上班
    Source {
        name: "timor.tech",
        url: |d| format!("https://timor.tech/api/holiday/info/{d}"),
        parse: |body| {
            #[derive(Deserialize)]
            struct Resp {
                code: i32,
                #[serde(rename = "type")]
                ty: Option<Ty>,
            }
            #[derive(Deserialize)]
            struct Ty {
                #[serde(rename = "type")]
                kind: i32,
            }
            let r: Resp = serde_json::from_str(body).ok()?;
            if r.code != 0 {
                return None;
            }
            let kind = r.ty?.kind;
            Some(kind == 0 || kind == 3)
        },
    },
    // apihubs.cn：{"code":0,"data":{"list":[{"workday":1|0}]}}
    Source {
        name: "apihubs.cn",
        url: |d| {
            let compact = d.replace('-', "");
            format!("https://api.apihubs.cn/holiday/get?date={compact}&size=1")
        },
        parse: |body| {
            #[derive(Deserialize)]
            struct Resp {
                code: i32,
                data: Option<Data>,
            }
            #[derive(Deserialize)]
            struct Data {
                list: Option<Vec<Item>>,
            }
            #[derive(Deserialize)]
            struct Item {
                workday: Option<i32>,
            }
            let r: Resp = serde_json::from_str(body).ok()?;
            if r.code != 0 {
                return None;
            }
            let item = r.data?.list?.into_iter().next()?;
            Some(item.workday? == 1)
        },
    },
];

// ---------------------------------------------------------------------------
// 缓存
// ---------------------------------------------------------------------------

fn cache_key(date: &str) -> String {
    format!("{CACHE_PREFIX}{date}")
}

fn read_cache(db: &DbState, date: &str) -> Option<bool> {
    let conn = db.lock().ok()?;
    let v: String = conn
        .query_row(
            "SELECT value FROM settings WHERE key = ?1",
            [cache_key(date)],
            |r| r.get(0),
        )
        .ok()?;
    match v.as_str() {
        "1" => Some(true),
        "0" => Some(false),
        _ => None,
    }
}

fn write_cache(db: &DbState, date: &str, is_workday: bool) {
    let Ok(conn) = db.lock() else { return };
    let _ = conn.execute(
        "INSERT INTO settings (key, value) VALUES (?1, ?2)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        rusqlite::params![cache_key(date), if is_workday { "1" } else { "0" }],
    );
}

/// 同步读取缓存的工作日判定（缓存未命中时按星期几兜底）。
///
/// 提醒线程不能 await，因此这里只读缓存；缓存由启动时的异步查询填充。
pub fn cached_is_workday(db: &DbState, date: &str) -> bool {
    if let Some(v) = read_cache(db, date) {
        return v;
    }
    weekday_fallback(date)
}

/// 清理过期缓存（只保留最近 7 天）。
pub fn prune_cache(db: &DbState) {
    let Ok(conn) = db.lock() else { return };
    let _ = conn.execute(
        "DELETE FROM settings WHERE key LIKE ?1 AND key < ?2",
        rusqlite::params![format!("{CACHE_PREFIX}%"), cache_key(&days_ago(7))],
    );
}

// ---------------------------------------------------------------------------
// 日期工具
// ---------------------------------------------------------------------------

/// 把 `YYYY-MM-DD` 转成「距 1970-01-01 的天数」。
fn days_from_civil(date: &str) -> Option<i64> {
    let mut it = date.split('-');
    let y: i64 = it.next()?.parse().ok()?;
    let m: i64 = it.next()?.parse().ok()?;
    let d: i64 = it.next()?.parse().ok()?;
    if !(1..=12).contains(&m) || !(1..=31).contains(&d) {
        return None;
    }
    let y = if m <= 2 { y - 1 } else { y };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let mp = if m > 2 { m - 3 } else { m + 9 };
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    Some(era * 146_097 + doe - 719_468)
}

/// 星期几兜底：周一至周五视为工作日。
fn weekday_fallback(date: &str) -> bool {
    let Some(days) = days_from_civil(date) else {
        return true;
    };
    // 1970-01-01 是周四（周日=0）
    let dow = (days + 4).rem_euclid(7);
    dow != 0 && dow != 6
}

/// 今天（中国时区）的 `YYYY-MM-DD`。
pub fn today_string() -> String {
    civil_from_days(local_days())
}

fn local_days() -> i64 {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs() as i64;
    (now + 8 * 3600).div_euclid(86_400)
}

fn days_ago(n: i64) -> String {
    civil_from_days(local_days() - n)
}

fn civil_from_days(days: i64) -> String {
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
    format!("{y:04}-{m:02}-{d:02}")
}

/// 当前时刻是当天第几分钟。
pub fn minute_of_day() -> u32 {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs() as i64;
    ((now + 8 * 3600).rem_euclid(86_400) / 60) as u32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn weekday_fallback_handles_known_dates() {
        // 2026-11-30 是周一
        assert!(weekday_fallback("2026-11-30"));
        // 2026-11-29 是周日
        assert!(!weekday_fallback("2026-11-29"));
        // 2026-11-28 是周六
        assert!(!weekday_fallback("2026-11-28"));
    }

    #[test]
    fn civil_roundtrip() {
        for d in ["2026-01-01", "2026-11-30", "2000-02-29", "1970-01-01"] {
            let days = days_from_civil(d).unwrap();
            assert_eq!(civil_from_days(days), d);
        }
    }

    #[test]
    fn today_string_is_well_formed() {
        let t = today_string();
        assert_eq!(t.len(), 10);
        assert_eq!(t.matches('-').count(), 2);
    }

    #[test]
    fn minute_of_day_in_range() {
        assert!(minute_of_day() < 1440);
    }
}
