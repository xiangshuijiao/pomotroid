package com.splode.pomotroid.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Calendar

/**
 * 会话记录表。与桌面版 `sessions` 表结构保持一致，便于将来做数据互通。
 *
 * `started_at` 存 Unix 秒，`round_type` 为 work / short-break / long-break。
 */
class Db(context: Context) : SQLiteOpenHelper(context, NAME, null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sessions (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                started_at    INTEGER NOT NULL,
                ended_at      INTEGER,
                round_type    TEXT NOT NULL CHECK(round_type IN ('work', 'short-break', 'long-break')),
                duration_secs INTEGER NOT NULL CHECK(duration_secs > 0),
                completed     INTEGER NOT NULL DEFAULT 0 CHECK(completed IN (0, 1)),
                synced        INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_sessions_started_at ON sessions(started_at)")
        db.execSQL("CREATE INDEX idx_sessions_round_type ON sessions(round_type)")
        db.execSQL("CREATE INDEX idx_sessions_synced ON sessions(synced)")
    }

    /**
     * 为 `sessions` 增加 `synced` 脏标记列。
     *
     * 云同步原来用 `started_at > last_pushed_ts` 判断「本地新增」，但番茄是
     * **开始时就插入**（completed=0）并立刻推送的，`last_pushed_ts` 随即被推到
     * 当前时间；番茄**结束时**只 `UPDATE completed=1`，`started_at` 不变，
     * 于是这条记录永远落在 `started_at > last_pushed_ts` 之外，完成状态再也
     * 推不出去。对端只收到 completed=0 的记录，被所有统计查询过滤掉 ——
     * 这就是「两台设备各玩各的、记录不合并」的根因。
     *
     * 改为显式脏标记：任何写入（插入/完成）都把 `synced` 置 0，
     * 推送成功后置 1。这样完成状态也能正确同步。
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE sessions ADD COLUMN synced INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE sessions SET synced = 0")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_sessions_synced ON sessions(synced)")
        }
        if (oldVersion < 3) {
            // 同步后端从阿里云 OSS 换成腾讯云 COS，且设备文件从「单文件覆盖」
            // 改为「追加式分片」。旧状态必须清掉，否则会静默失效：
            //
            // - `seen_devices` 旧格式是 `设备:updated_at 时间戳`，新格式是
            //   `设备:分片序号`。时间戳（如 1796007620）会被当成序号，
            //   导致 `seq > seen` 把所有分片过滤掉 —— 永远拉不到数据。
            // - `last_etag` / `last_fingerprint` 指向旧后端对象，留着会让
            //   「无变化就跳过」误判。
            //
            // 注意：Android 的设置存在 DataStore（不是 SQLite 的 settings 表），
            // 因此这里只处理 sessions 表；同步状态由 OssSync 在读取时按格式
            // 自动丢弃（见 `readSeen` 的版本校验）。
            db.execSQL("UPDATE sessions SET synced = 0")
        }
    }

    /** 开始一轮时插入一条未完成记录，返回行 id。 */
    fun insertSession(startedAt: Long, roundType: String, durationSecs: Int): Long {
        val values = ContentValues().apply {
            put("started_at", startedAt)
            put("round_type", roundType)
            put("duration_secs", durationSecs)
            put("completed", 0)
            put("synced", 0)
        }
        return writableDatabase.insert("sessions", null, values)
    }

    /**
     * 自然结束时标记完成。
     *
     * 必须同时把 `synced` 置 0：完成状态本身就是要同步的内容，
     * 否则对端永远只看到 completed=0 的记录。
     */
    fun completeSession(id: Long, endedAt: Long) {
        val values = ContentValues().apply {
            put("ended_at", endedAt)
            put("completed", 1)
            put("synced", 0)
        }
        writableDatabase.update("sessions", values, "id = ?", arrayOf(id.toString()))
    }

    /** 中途重置/跳过时删除未完成记录，避免污染统计。 */
    fun deleteSession(id: Long) {
        writableDatabase.delete("sessions", "id = ?", arrayOf(id.toString()))
    }

    fun clearAll() {
        writableDatabase.delete("sessions", null, null)
    }

    /**
     * 清理孤儿记录：应用被强杀时，正在计时的那条未完成记录会留在库里，
     * 但它已经不可能再被标记完成，会永久污染「累计」统计。启动时清掉。
     */
    fun cleanupOrphans(): Int {
        return writableDatabase.delete("sessions", "completed = 0", null)
    }

    // ---------------------------------------------------------------------
    // 统计查询
    // ---------------------------------------------------------------------

    data class AllTime(val totalRounds: Int, val completedRounds: Int, val totalSecs: Long)

    fun allTime(): AllTime {
        readableDatabase.rawQuery(
            """
            SELECT COUNT(*),
                   COALESCE(SUM(CASE WHEN completed = 1 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(duration_secs), 0)
              FROM sessions WHERE round_type = 'work'
            """.trimIndent(),
            null
        ).use { c ->
            return if (c.moveToFirst()) AllTime(c.getInt(0), c.getInt(1), c.getLong(2))
            else AllTime(0, 0, 0)
        }
    }

    data class DayStat(val date: String, val rounds: Int)

    /** 每天完成的番茄数（含今天），供周视图使用。 */
    fun dailyStats(): List<DayStat> {
        val out = ArrayList<DayStat>()
        readableDatabase.rawQuery(
            """
            SELECT date(started_at, 'unixepoch', 'localtime') AS day, COUNT(*) AS cnt
              FROM sessions
             WHERE round_type = 'work' AND completed = 1
             GROUP BY day
             ORDER BY day
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) out.add(DayStat(c.getString(0), c.getInt(1)))
        }
        return out
    }

    data class HeatmapEntry(val date: String, val count: Int)

    /** 全部历史每天完成的番茄数，供年视图热力图使用。 */
    fun heatmap(): List<HeatmapEntry> {
        val out = ArrayList<HeatmapEntry>()
        readableDatabase.rawQuery(
            """
            SELECT date(started_at, 'unixepoch', 'localtime') AS day, COUNT(*) AS cnt
              FROM sessions
             WHERE round_type = 'work' AND completed = 1
             GROUP BY day
             ORDER BY day
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) out.add(HeatmapEntry(c.getString(0), c.getInt(1)))
        }
        return out
    }

    data class TodayStat(val rounds: Int, val focusSecs: Long, val hourly: IntArray)

    /** 任意日期区间（含两端，YYYY-MM-DD）的统计，供日/周/月/年视图共用。 */
    data class RangeStat(
        val rounds: Int,
        val focusSecs: Long,
        val started: Int,
        val hourly: IntArray,
        val days: List<DayStat>,
        /** 历史单日最高完成数（全量，与区间无关），用作柱状图统一高度基准。 */
        val peakDayRounds: Int = 1,
    )

    fun rangeStats(start: String, end: String): RangeStat {
        val started = readableDatabase.rawQuery(
            """SELECT COUNT(*) FROM sessions
                WHERE round_type = 'work'
                  AND date(started_at, 'unixepoch', 'localtime') BETWEEN ? AND ?""",
            arrayOf(start, end),
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

        val rounds = readableDatabase.rawQuery(
            """SELECT COUNT(*) FROM sessions
                WHERE round_type = 'work' AND completed = 1
                  AND date(started_at, 'unixepoch', 'localtime') BETWEEN ? AND ?""",
            arrayOf(start, end),
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

        val focusSecs = readableDatabase.rawQuery(
            """SELECT COALESCE(SUM(duration_secs), 0) FROM sessions
                WHERE round_type = 'work' AND completed = 1
                  AND date(started_at, 'unixepoch', 'localtime') BETWEEN ? AND ?""",
            arrayOf(start, end),
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

        val hourly = IntArray(24)
        readableDatabase.rawQuery(
            """SELECT CAST(strftime('%H', datetime(started_at, 'unixepoch', 'localtime')) AS INTEGER) AS h,
                      COUNT(*) AS cnt
                 FROM sessions
                WHERE round_type = 'work' AND completed = 1
                  AND date(started_at, 'unixepoch', 'localtime') BETWEEN ? AND ?
                GROUP BY h""",
            arrayOf(start, end),
        ).use { c ->
            while (c.moveToNext()) {
                val h = c.getInt(0)
                if (h in 0..23) hourly[h] = c.getInt(1)
            }
        }

        val days = ArrayList<DayStat>()
        readableDatabase.rawQuery(
            """SELECT date(started_at, 'unixepoch', 'localtime') AS day, COUNT(*) AS cnt
                 FROM sessions
                WHERE round_type = 'work' AND completed = 1
                  AND date(started_at, 'unixepoch', 'localtime') BETWEEN ? AND ?
                GROUP BY day
                ORDER BY day""",
            arrayOf(start, end),
        ).use { c ->
            while (c.moveToNext()) days.add(DayStat(c.getString(0), c.getInt(1)))
        }

        // 历史单日最高完成数：柱状图的统一高度基准（与当前区间无关）
        val peak = readableDatabase.rawQuery(
            """SELECT COALESCE(MAX(cnt), 0) FROM (
                   SELECT COUNT(*) AS cnt FROM sessions
                    WHERE round_type = 'work' AND completed = 1
                    GROUP BY date(started_at, 'unixepoch', 'localtime')
               )""",
            null,
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

        return RangeStat(rounds, focusSecs, started, hourly, days, peak)
    }

    fun today(): TodayStat {
        val hourly = IntArray(24)
        var rounds = 0
        var secs = 0L
        readableDatabase.rawQuery(
            """
            SELECT CAST(strftime('%H', datetime(started_at, 'unixepoch', 'localtime')) AS INTEGER) AS h,
                   COUNT(*) AS cnt,
                   COALESCE(SUM(duration_secs), 0) AS secs
              FROM sessions
             WHERE round_type = 'work' AND completed = 1
               AND date(started_at, 'unixepoch', 'localtime') = date('now', 'localtime')
             GROUP BY h
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                val h = c.getInt(0)
                val cnt = c.getInt(1)
                if (h in 0..23) hourly[h] = cnt
                rounds += cnt
                secs += c.getLong(2)
            }
        }
        return TodayStat(rounds, secs, hourly)
    }

    data class Streak(val current: Int, val longest: Int)

    /** 连续天数：昨天有记录但今天还没有时，连续天数仍然有效。 */
    fun streak(): Streak {
        val days = ArrayList<String>()
        readableDatabase.rawQuery(
            """
            SELECT date(started_at, 'unixepoch', 'localtime') AS day
              FROM sessions
             WHERE round_type = 'work' AND completed = 1
             GROUP BY day
             ORDER BY day
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) days.add(c.getString(0))
        }
        if (days.isEmpty()) return Streak(0, 0)

        val nums = days.mapNotNull { dateToDayNum(it) }
        if (nums.isEmpty()) return Streak(0, 0)

        val todayNum = dateToDayNum(todayString()) ?: return Streak(0, 0)
        val last = nums.last()
        var current = 0
        if (last == todayNum || last == todayNum - 1) {
            var expected = last
            for (n in nums.asReversed()) {
                if (n == expected) {
                    current++
                    expected--
                } else if (n < expected) {
                    break
                }
            }
        }

        var longest = 1
        var run = 1
        for (i in 1 until nums.size) {
            if (nums[i] == nums[i - 1] + 1) {
                run++
                if (run > longest) longest = run
            } else if (nums[i] != nums[i - 1]) {
                run = 1
            }
        }
        return Streak(current, maxOf(longest, current))
    }

    companion object {
        private const val NAME = "pomotroid.db"
        private const val VERSION = 3

        fun todayString(): String {
            val c = Calendar.getInstance()
            return "%04d-%02d-%02d".format(
                c.get(Calendar.YEAR),
                c.get(Calendar.MONTH) + 1,
                c.get(Calendar.DAY_OF_MONTH)
            )
        }

        /** "YYYY-MM-DD" → 天数序号，只用于比较差值。 */
        fun dateToDayNum(s: String): Int? {
            val parts = s.split("-")
            if (parts.size != 3) return null
            val y0 = parts[0].toIntOrNull() ?: return null
            val m0 = parts[1].toIntOrNull() ?: return null
            val d = parts[2].toIntOrNull() ?: return null
            val y = if (m0 <= 2) y0 - 1 else y0
            val m = if (m0 <= 2) m0 + 12 else m0
            return y * 365 + y / 4 - y / 100 + y / 400 + (153 * m - 457) / 5 + d
        }
    }
}
