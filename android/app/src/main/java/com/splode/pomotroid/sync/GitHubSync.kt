package com.splode.pomotroid.sync

import android.content.Context
import android.os.Build
import com.splode.pomotroid.data.Db
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * GitHub 云同步。与桌面版 `src-tauri/src/sync/mod.rs` 使用同一份数据格式，
 * 因此两端可以共用同一个仓库、同一个 `pomotroid-sync.json`。
 *
 * 合并策略是「并集」：以 `(started_at, round_type)` 为去重键，
 * 重复同步不会产生重复数据，多设备各自的记录都会保留。
 */
object GitHubSync {

    private const val API = "https://api.github.com"
    private const val FILE_PATH = "pomotroid-sync.json"

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    // -----------------------------------------------------------------------
    // 数据模型（字段名与桌面版一致）
    // -----------------------------------------------------------------------

    @Serializable
    data class SyncSession(
        @SerialName("started_at") val startedAt: Long,
        @SerialName("round_type") val roundType: String,
        @SerialName("duration_secs") val durationSecs: Long,
        val completed: Boolean,
    )

    @Serializable
    data class SyncPayload(
        val version: Int = 1,
        @SerialName("generated_at") val generatedAt: Long,
        val device: String,
        val sessions: List<SyncSession>,
    )

    @Serializable
    private data class ContentResponse(
        val content: String = "",
        val encoding: String = "",
        val sha: String = "",
    )

    @Serializable
    private data class PutFileRequest(
        val message: String,
        val content: String,
        val branch: String,
        val sha: String? = null,
    )

    data class Config(
        val token: String = "",
        val repo: String = "",
        val branch: String = "main",
    ) {
        val isConfigured: Boolean
            get() = token.isNotBlank() && repo.contains('/')
    }

    data class Result(
        val pushed: Int,
        val pulled: Int,
        val merged: Int,
        val message: String,
    )

    // -----------------------------------------------------------------------
    // 对外入口
    // -----------------------------------------------------------------------

    /** 双向同步：先拉远端合并到本地，再把并集推回远端。 */
    suspend fun syncNow(context: Context, cfg: Config): Result = withContext(Dispatchers.IO) {
        requireConfigured(cfg)
        val db = Db(context)
        val (remote, sha) = fetchRemote(cfg)
        val remoteSessions = remote?.sessions.orEmpty()
        val merged = mergeIntoLocal(db, remoteSessions)
        val local = readLocal(db)
        pushRemote(
            cfg,
            SyncPayload(
                generatedAt = System.currentTimeMillis() / 1000,
                device = deviceName(),
                sessions = local,
            ),
            sha,
        )
        Result(
            pushed = local.size,
            pulled = remoteSessions.size,
            merged = merged,
            message = "已同步：远端 ${remoteSessions.size} 条，本地新增 $merged 条，共 ${local.size} 条",
        )
    }

    /** 只拉取远端并合并到本地。 */
    suspend fun pullOnly(context: Context, cfg: Config): Result = withContext(Dispatchers.IO) {
        requireConfigured(cfg)
        val db = Db(context)
        val (remote, _) = fetchRemote(cfg)
        val remoteSessions = remote?.sessions.orEmpty()
        val merged = mergeIntoLocal(db, remoteSessions)
        Result(
            pushed = 0,
            pulled = remoteSessions.size,
            merged = merged,
            message = "已拉取：远端 ${remoteSessions.size} 条，本地新增 $merged 条",
        )
    }

    /** 只推送本地数据到远端。 */
    suspend fun pushOnly(context: Context, cfg: Config): Result = withContext(Dispatchers.IO) {
        requireConfigured(cfg)
        val db = Db(context)
        val (_, sha) = fetchRemote(cfg)
        val local = readLocal(db)
        pushRemote(
            cfg,
            SyncPayload(
                generatedAt = System.currentTimeMillis() / 1000,
                device = deviceName(),
                sessions = local,
            ),
            sha,
        )
        Result(
            pushed = local.size,
            pulled = 0,
            merged = 0,
            message = "已推送：本地 ${local.size} 条",
        )
    }

    // -----------------------------------------------------------------------
    // 本地读写
    // -----------------------------------------------------------------------

    private fun readLocal(db: Db): List<SyncSession> {
        val out = ArrayList<SyncSession>()
        db.readableDatabase.rawQuery(
            "SELECT started_at, round_type, duration_secs, completed FROM sessions ORDER BY started_at",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    SyncSession(
                        startedAt = c.getLong(0),
                        roundType = c.getString(1),
                        durationSecs = c.getLong(2),
                        completed = c.getInt(3) == 1,
                    )
                )
            }
        }
        return out
    }

    /** 把远端记录并入本地，返回新增条数。 */
    private fun mergeIntoLocal(db: Db, remote: List<SyncSession>): Int {
        val existing = HashSet<Pair<Long, String>>()
        db.readableDatabase.rawQuery("SELECT started_at, round_type FROM sessions", null).use { c ->
            while (c.moveToNext()) existing.add(c.getLong(0) to c.getString(1))
        }

        var added = 0
        db.writableDatabase.beginTransaction()
        try {
            for (s in remote) {
                val key = s.startedAt to s.roundType
                if (existing.contains(key)) continue
                db.writableDatabase.execSQL(
                    "INSERT INTO sessions (started_at, ended_at, round_type, duration_secs, completed) " +
                        "VALUES (?, ?, ?, ?, ?)",
                    arrayOf(
                        s.startedAt,
                        if (s.completed) s.startedAt + s.durationSecs else null,
                        s.roundType,
                        s.durationSecs,
                        if (s.completed) 1 else 0,
                    ),
                )
                existing.add(key)
                added++
            }
            db.writableDatabase.setTransactionSuccessful()
        } finally {
            db.writableDatabase.endTransaction()
        }
        return added
    }

    // -----------------------------------------------------------------------
    // GitHub Contents API
    // -----------------------------------------------------------------------

    private fun contentsUrl(cfg: Config) = "$API/repos/${cfg.repo}/contents/$FILE_PATH"

    /** 读取远端文件，返回 (payload, sha)；文件不存在时返回 (null, null)。 */
    private fun fetchRemote(cfg: Config): Pair<SyncPayload?, String?> {
        val conn = open("${contentsUrl(cfg)}?ref=${cfg.branch}", "GET", cfg.token)
        try {
            if (conn.responseCode == 404) return null to null
            val body = readBody(conn)
            if (conn.responseCode !in 200..299) {
                throw IOException("GitHub 返回 ${conn.responseCode}: $body")
            }
            val cr = json.decodeFromString<ContentResponse>(body)
            val raw = if (cr.encoding == "base64") {
                Base64.getMimeDecoder().decode(cr.content)
            } else {
                cr.content.toByteArray()
            }
            val payload = runCatching {
                json.decodeFromString<SyncPayload>(String(raw, Charsets.UTF_8))
            }.getOrNull()
            return payload to cr.sha
        } finally {
            conn.disconnect()
        }
    }

    private fun pushRemote(cfg: Config, payload: SyncPayload, sha: String?) {
        val encoded = Base64.getEncoder().encodeToString(
            json.encodeToString(SyncPayload.serializer(), payload).toByteArray()
        )
        val body = json.encodeToString(
            PutFileRequest.serializer(),
            PutFileRequest(
                message = "sync: ${payload.sessions.size} sessions (${payload.generatedAt})",
                content = encoded,
                branch = cfg.branch,
                sha = sha,
            ),
        )
        val conn = open(contentsUrl(cfg), "PUT", cfg.token)
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray()) }
            val resp = readBody(conn)
            if (conn.responseCode !in 200..299) {
                throw IOException("GitHub 返回 ${conn.responseCode}: $resp")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String, method: String, token: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "pomotroid-android")
        return conn
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
    }

    private fun requireConfigured(cfg: Config) {
        if (!cfg.isConfigured) {
            throw IOException("请先填写 GitHub Token 和仓库（owner/repo）")
        }
    }

    private fun deviceName(): String =
        "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "android" }
}
