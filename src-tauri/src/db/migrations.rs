use rusqlite::{Connection, Result};

/// Full schema for version 1. Tables use IF NOT EXISTS so the batch is
/// idempotent, but the schema_version check in `run()` prevents re-execution.
const MIGRATION_1: &str = "
    CREATE TABLE IF NOT EXISTS schema_version (
        version INTEGER NOT NULL
    );

    CREATE TABLE IF NOT EXISTS settings (
        key   TEXT PRIMARY KEY NOT NULL,
        value TEXT NOT NULL
    );

    CREATE TABLE IF NOT EXISTS sessions (
        id            INTEGER PRIMARY KEY AUTOINCREMENT,
        started_at    INTEGER NOT NULL,
        ended_at      INTEGER,
        round_type    TEXT NOT NULL CHECK(round_type IN ('work', 'short-break', 'long-break')),
        duration_secs INTEGER NOT NULL CHECK(duration_secs > 0),
        completed     INTEGER NOT NULL DEFAULT 0 CHECK(completed IN (0, 1))
    );

    CREATE TABLE IF NOT EXISTS custom_themes (
        id     INTEGER PRIMARY KEY AUTOINCREMENT,
        name   TEXT NOT NULL UNIQUE,
        colors TEXT NOT NULL
    );

    CREATE INDEX IF NOT EXISTS idx_sessions_started_at ON sessions(started_at);
    CREATE INDEX IF NOT EXISTS idx_sessions_round_type ON sessions(round_type);

    INSERT INTO schema_version VALUES (1);
";

/// Migrates timer duration storage from minute-resolution keys to second-resolution keys.
/// Reads existing `time_*_mins` rows, multiplies by 60, writes `time_*_secs`, then deletes
/// the old keys so key names align with the Settings struct field names.
const MIGRATION_2: &str = "
    INSERT OR IGNORE INTO settings (key, value)
        SELECT 'time_work_secs', CAST(CAST(value AS INTEGER) * 60 AS TEXT)
          FROM settings WHERE key = 'time_work_mins';
    INSERT OR IGNORE INTO settings (key, value)
        SELECT 'time_short_break_secs', CAST(CAST(value AS INTEGER) * 60 AS TEXT)
          FROM settings WHERE key = 'time_short_break_mins';
    INSERT OR IGNORE INTO settings (key, value)
        SELECT 'time_long_break_secs', CAST(CAST(value AS INTEGER) * 60 AS TEXT)
          FROM settings WHERE key = 'time_long_break_mins';
    DELETE FROM settings WHERE key IN
        ('time_work_mins', 'time_short_break_mins', 'time_long_break_mins');
    INSERT INTO schema_version VALUES (2);
";

/// Seeds the `check_for_updates` setting for users upgrading from a version
/// that did not have this setting. Fresh installs get it via seed_defaults.
const MIGRATION_3: &str = "
    INSERT OR IGNORE INTO settings (key, value) VALUES ('check_for_updates', 'true');
    INSERT INTO schema_version VALUES (3);
";

/// Seeds the `global_shortcuts_enabled` setting for all installs. Defaults to
/// 'false' — global shortcuts are now opt-in. This is a breaking change for
/// existing users who relied on shortcuts being active by default; they must
/// re-enable them in Settings → Shortcuts.
const MIGRATION_4: &str = "
    INSERT OR IGNORE INTO settings (key, value) VALUES ('global_shortcuts_enabled', 'false');
    INSERT INTO schema_version VALUES (4);
";

/// Seeds the `short_breaks_enabled` and `long_breaks_enabled` settings for
/// users upgrading from a version that did not have these settings.
/// Both default to 'true' — existing behaviour is preserved.
const MIGRATION_5: &str = "
    INSERT OR IGNORE INTO settings (key, value) VALUES ('short_breaks_enabled', 'true');
    INSERT OR IGNORE INTO settings (key, value) VALUES ('long_breaks_enabled', 'true');
    INSERT INTO schema_version VALUES (5);
";

/// Seeds the seven local shortcut key bindings for users upgrading from a version
/// that did not have this feature. These shortcuts are handled entirely by the frontend
/// (keydown listeners) and require no Rust-side dispatch logic.
const MIGRATION_6: &str = "
    INSERT OR IGNORE INTO settings (key, value) VALUES ('local_shortcut_toggle', ' ');
    INSERT OR IGNORE INTO settings (key, value) VALUES ('local_shortcut_reset', 'ArrowLeft');
    INSERT OR IGNORE INTO settings (key, value) VALUES ('local_shortcut_skip', 'ArrowRight');
    INSERT OR IGNORE INTO settings (key, value) VALUES ('local_shortcut_volume_down', 'ArrowDown');
    INSERT OR IGNORE INTO settings (key, value) VALUES ('local_shortcut_volume_up', 'ArrowUp');
    INSERT OR IGNORE INTO settings (key, value) VALUES ('local_shortcut_mute', 'm');
    INSERT OR IGNORE INTO settings (key, value) VALUES ('local_shortcut_fullscreen', 'F11');
    INSERT INTO schema_version VALUES (6);
";

/// 为 `sessions` 增加 `synced` 脏标记列。
///
/// 云同步原来用 `started_at > last_pushed_ts` 判断「本地新增」，但番茄是
/// **开始时就插入**（completed=0）并立刻推送的，`last_pushed_ts` 随即被推到
/// 当前时间；番茄**结束时**只 `UPDATE completed=1`，`started_at` 不变，
/// 于是这条记录永远落在 `started_at > last_pushed_ts` 之外，完成状态再也
/// 推不出去。对端只收到 completed=0 的记录，被所有统计查询过滤掉 ——
/// 这就是「两台设备各玩各的、记录不合并」的根因。
///
/// 改为显式脏标记：任何写入（插入/完成/删除）都把 `synced` 置 0，
/// 推送成功后置 1。这样完成状态、删除操作都能正确同步。
///
/// 注意：`ALTER TABLE ... ADD COLUMN` 在列已存在时会报错，且 SQLite 不支持
/// `ADD COLUMN IF NOT EXISTS`，因此这里在 Rust 侧先探测列是否存在。
const MIGRATION_7_ADD_COLUMN: &str = "
    ALTER TABLE sessions ADD COLUMN synced INTEGER NOT NULL DEFAULT 0;
";

const MIGRATION_7_FINISH: &str = "
    CREATE INDEX IF NOT EXISTS idx_sessions_synced ON sessions(synced);
    INSERT INTO schema_version VALUES (7);
";

/// 无 `sessions` 表时只记录版本号。
const MIGRATION_7_NO_TABLE: &str = "
    INSERT INTO schema_version VALUES (7);
";

/// 同步后端从阿里云 OSS 换成腾讯云 COS，且设备文件从「单文件覆盖」改为
/// 「追加式分片」。旧状态必须清掉，否则会静默失效：
///
/// - `sync_seen_devices` 旧格式是 `{"设备": updated_at 时间戳}`，
///   新格式是 `{"设备": 分片序号}`。时间戳（如 1796007620）会被当成
///   分片序号，导致 `seq > seen` 把所有分片都过滤掉 —— 永远拉不到数据。
/// - `sync_last_etag` / `sync_last_fingerprint` 指向旧后端的对象，
///   留着会让「无变化就跳过」误判。
/// - 旧的阿里云 AccessKey 在 COS 下必然签名失败，清空让用户重填。
///   Bucket 名保留（用户可能同名），Endpoint 清空走默认地域。
const MIGRATION_8: &str = "
    DELETE FROM settings WHERE key IN (
        'sync_seen_devices',
        'sync_last_etag',
        'sync_last_fingerprint',
        'sync_last_pushed_ts',
        'sync_access_key_id',
        'sync_access_key_secret',
        'sync_endpoint'
    );
    INSERT INTO schema_version VALUES (8);
";

/// Apply any pending migrations. Each migration is wrapped in a transaction
/// so a partial failure leaves the database unchanged.
pub fn run(conn: &Connection) -> Result<()> {
    let version = current_version(conn)?;

    if version < 1 {
        log::info!("[db/migrations] applying MIGRATION_1: initial schema");
        conn.execute_batch(&format!("BEGIN; {MIGRATION_1} COMMIT;"))?;
        log::info!("[db/migrations] MIGRATION_1 complete");
    }

    if version < 2 {
        log::info!("[db/migrations] applying MIGRATION_2: timer durations minutes → seconds");
        conn.execute_batch(&format!("BEGIN; {MIGRATION_2} COMMIT;"))?;
        log::info!("[db/migrations] MIGRATION_2 complete");
    }

    if version < 3 {
        log::info!("[db/migrations] applying MIGRATION_3: seed check_for_updates setting");
        conn.execute_batch(&format!("BEGIN; {MIGRATION_3} COMMIT;"))?;
        log::info!("[db/migrations] MIGRATION_3 complete");
    }

    if version < 4 {
        log::info!("[db/migrations] applying MIGRATION_4: seed global_shortcuts_enabled setting");
        conn.execute_batch(&format!("BEGIN; {MIGRATION_4} COMMIT;"))?;
        log::info!("[db/migrations] MIGRATION_4 complete");
    }

    if version < 5 {
        log::info!("[db/migrations] applying MIGRATION_5: seed short_breaks_enabled and long_breaks_enabled");
        conn.execute_batch(&format!("BEGIN; {MIGRATION_5} COMMIT;"))?;
        log::info!("[db/migrations] MIGRATION_5 complete");
    }

    if version < 6 {
        log::info!("[db/migrations] applying MIGRATION_6: seed local shortcut key bindings");
        conn.execute_batch(&format!("BEGIN; {MIGRATION_6} COMMIT;"))?;
        log::info!("[db/migrations] MIGRATION_6 complete");
    }

    if version < 7 {
        log::info!("[db/migrations] applying MIGRATION_7: add sessions.synced dirty flag");
        // 老库可能没有 sessions 表（例如只跑过部分迁移的测试库），
        // 先探测再决定是否加列，避免 ALTER TABLE 报错。
        let has_sessions: bool = conn.query_row(
            "SELECT COUNT(*) > 0 FROM sqlite_master WHERE type='table' AND name='sessions'",
            [],
            |r| r.get(0),
        )?;
        let has_synced: bool = if has_sessions {
            conn.query_row(
                "SELECT COUNT(*) > 0 FROM pragma_table_info('sessions') WHERE name='synced'",
                [],
                |r| r.get(0),
            )?
        } else {
            false
        };
        if has_sessions && !has_synced {
            conn.execute_batch(&format!(
                "BEGIN; {MIGRATION_7_ADD_COLUMN} {MIGRATION_7_FINISH} COMMIT;"
            ))?;
        } else if has_sessions {
            conn.execute_batch(&format!("BEGIN; {MIGRATION_7_FINISH} COMMIT;"))?;
        } else {
            conn.execute_batch(&format!("BEGIN; {MIGRATION_7_NO_TABLE} COMMIT;"))?;
        }
        log::info!("[db/migrations] MIGRATION_7 complete");
    }

    if version < 8 {
        log::info!("[db/migrations] applying MIGRATION_8: reset sync state for COS + sharded layout");
        conn.execute_batch(&format!("BEGIN; {MIGRATION_8} COMMIT;"))?;
        log::info!("[db/migrations] MIGRATION_8 complete");
    }

    Ok(())
}

/// Returns the current schema version, or 0 if the database is fresh.
fn current_version(conn: &Connection) -> Result<i64> {
    let table_exists: bool = conn.query_row(
        "SELECT COUNT(*) > 0 FROM sqlite_master WHERE type='table' AND name='schema_version'",
        [],
        |row| row.get(0),
    )?;

    if !table_exists {
        return Ok(0);
    }

    conn.query_row(
        "SELECT COALESCE(MAX(version), 0) FROM schema_version",
        [],
        |row| row.get(0),
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn migration_is_idempotent() {
        let conn = Connection::open_in_memory().unwrap();
        run(&conn).unwrap();
        // Second run must not error (version check prevents re-application).
        run(&conn).unwrap();
        let v: i64 = conn
            .query_row("SELECT MAX(version) FROM schema_version", [], |r| r.get(0))
            .unwrap();
        assert_eq!(v, 8);
    }

    /// 升级到 8 时必须清掉旧同步状态，否则旧 `seen_devices` 的时间戳会被
    /// 当成分片序号，`seq > seen` 把所有分片过滤掉，永远拉不到数据。
    #[test]
    fn migration_8_clears_legacy_sync_state() {
        let conn = Connection::open_in_memory().unwrap();
        // 先建到版本 7 的库
        run(&conn).unwrap();
        conn.execute(
            "INSERT OR REPLACE INTO settings (key, value) VALUES
                ('sync_seen_devices', '{\"phone\":1796007620}'),
                ('sync_last_etag', '\"ABC\"'),
                ('sync_last_fingerprint', '26:1796007571'),
                ('sync_last_pushed_ts', '1796007607'),
                ('sync_access_key_id', 'LTAI5tOldAliyun'),
                ('sync_access_key_secret', 'oldsecret'),
                ('sync_endpoint', 'oss-cn-hangzhou.aliyuncs.com'),
                ('sync_bucket', 'my-pomotroid')",
            [],
        )
        .unwrap();
        // 回退版本号，模拟从 7 升级
        conn.execute("DELETE FROM schema_version WHERE version = 8", []).unwrap();
        run(&conn).unwrap();

        let left: i64 = conn
            .query_row(
                "SELECT COUNT(*) FROM settings WHERE key IN (
                    'sync_seen_devices','sync_last_etag','sync_last_fingerprint',
                    'sync_last_pushed_ts','sync_access_key_id','sync_access_key_secret',
                    'sync_endpoint')",
                [],
                |r| r.get(0),
            )
            .unwrap();
        assert_eq!(left, 0, "旧同步状态必须被清空");

        // Bucket 名保留，用户不必重填
        let bucket: String = conn
            .query_row("SELECT value FROM settings WHERE key='sync_bucket'", [], |r| r.get(0))
            .unwrap();
        assert_eq!(bucket, "my-pomotroid");
    }

    #[test]
    fn all_tables_created() {
        let conn = Connection::open_in_memory().unwrap();
        run(&conn).unwrap();
        for table in &["settings", "sessions", "custom_themes", "schema_version"] {
            let count: i64 = conn
                .query_row(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?1",
                    [table],
                    |r| r.get(0),
                )
                .unwrap();
            assert_eq!(count, 1, "table '{table}' was not created");
        }
    }
}
