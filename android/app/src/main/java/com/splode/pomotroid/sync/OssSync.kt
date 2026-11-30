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
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import android.util.Base64

/**
 * 阿里云 OSS 云同步（增量）。
 *
 * 与桌面版 `src-tauri/src/sync/mod.rs` 使用完全相同的云端布局，因此手机与电脑
 * 可以共用同一个 Bucket：
 *
 * ```text
 * pomotroid/
 *   devices/<device_id>.json   ← 每台设备只写自己的文件
 *   manifest.json              ← 设备清单（含各设备最后写入时间）
 * ```
 *
 * 上传只写自己那个文件且只含**上次同步之后新增**的记录；拉取先读 manifest
 * （几百字节），只有某设备的 `updated_at` 变了才去拉它的文件。这样单次同步
 * 流量与「新增记录数」成正比，而不是与「历史总量」成正比。
 */
object OssSync {

    private const val MANIFEST_KEY = "pomotroid/manifest.json"
    private const val DEVICE_PREFIX = "pomotroid/devices/"
    private const val DEFAULT_ENDPOINT = "oss-cn-hangzhou.aliyuncs.com"

    private const val PREFS = "oss_sync_state"
    private const val K_LAST_PUSHED = "last_pushed_ts"
    private const val K_SEEN = "seen_devices"
    private const val K_LAST_ETAG = "last_etag"
    private const val K_LAST_FP = "last_fingerprint"

    private val json = Json {
        ignoreUnknownKeys = true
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
    data class DeviceEntry(
        val id: String,
        @SerialName("updated_at") val updatedAt: Long,
        val count: Int = 0,
    )

    @Serializable
    data class Manifest(
        val version: Int = 2,
        val devices: List<DeviceEntry> = emptyList(),
    ) {
        fun find(id: String): DeviceEntry? = devices.firstOrNull { it.id == id }

        fun upsert(entry: DeviceEntry): Manifest =
            copy(devices = devices.filterNot { it.id == entry.id } + entry)
    }

    @Serializable
    data class DevicePayload(
        val version: Int = 2,
        val device: String,
        @SerialName("updated_at") val updatedAt: Long,
        val sessions: List<SyncSession> = emptyList(),
    )

    data class Config(
        val accessKeyId: String = "",
        val accessKeySecret: String = "",
        val bucket: String = "",
        val endpoint: String = "",
        val enabled: Boolean = false,
        val intervalMins: Int = 10,
    ) {
        // 用户常从网页/文档复制 AccessKey，容易带上换行或首尾空格。
        // 换行混进 Authorization 头会直接导致 "Unexpected char 0x0a in header value"。
        val keyId: String get() = accessKeyId.sanitize()
        val keySecret: String get() = accessKeySecret.sanitize()
        val bucketName: String get() = bucket.sanitize()

        val isConfigured: Boolean
            get() = keyId.isNotEmpty() && keySecret.isNotEmpty() && bucketName.isNotEmpty()

        val host: String
            get() = endpoint.sanitize()
                .removePrefix("https://")
                .removePrefix("http://")
                .trimEnd('/')
                .ifEmpty { DEFAULT_ENDPOINT }

        fun urlFor(key: String) = "https://${bucketName}.$host/$key"

        /** 供签名与请求头使用：已去除所有空白与控制字符。 */
        fun authHeader(auth: String) = "OSS $keyId:$auth"
    }

    /** 去掉所有空白字符（含首尾空格、\r、\n、制表符）与不可见控制字符。 */
    private fun String.sanitize(): String =
        filterNot { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }

    data class Result(
        val pushed: Int,
        val pulled: Int,
        val merged: Int,
        val message: String,
    )

    // -----------------------------------------------------------------------
    // 对外入口
    // -----------------------------------------------------------------------

    /** 双向增量同步。 */
    suspend fun syncNow(context: Context, cfg: Config): Result = withContext(Dispatchers.IO) {
        requireConfigured(cfg)
        val db = Db(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val me = deviceId()

        var manifest = fetchManifest(cfg)
        val seen = readSeen(prefs)

        var pulled = 0
        var merged = 0
        for (entry in manifest.devices) {
            if (entry.id == me) continue
            if (seen[entry.id] == entry.updatedAt) continue
            val payload = fetchDevice(cfg, entry.id) ?: continue
            pulled += payload.sessions.size
            merged += mergeIntoLocal(db, payload.sessions)
            rememberSeen(prefs, entry.id, entry.updatedAt)
        }

        val lastPushed = prefs.getLong(K_LAST_PUSHED, 0L)
        val newSessions = readLocalSince(db, lastPushed)
        val pushed = newSessions.size

        if (pushed > 0 || manifest.find(me) == null) {
            val now = nowUnix()
            pushDevice(
                cfg,
                DevicePayload(device = me, updatedAt = now, sessions = newSessions),
            )
            manifest = manifest.upsert(DeviceEntry(me, now, countLocal(db)))
            pushManifest(cfg, manifest)
            prefs.edit().putLong(K_LAST_PUSHED, now).apply()
        }

        saveState(context, cfg, db)
        Result(
            pushed = pushed,
            pulled = pulled,
            merged = merged,
            message = "已同步：上传 $pushed 条新增，拉取 $pulled 条，本地新增 $merged 条",
        )
    }

    /** 只拉取。 */
    suspend fun pullOnly(context: Context, cfg: Config): Result = withContext(Dispatchers.IO) {
        requireConfigured(cfg)
        val db = Db(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val me = deviceId()
        val manifest = fetchManifest(cfg)
        val seen = readSeen(prefs)

        var pulled = 0
        var merged = 0
        for (entry in manifest.devices) {
            if (entry.id == me || seen[entry.id] == entry.updatedAt) continue
            val payload = fetchDevice(cfg, entry.id) ?: continue
            pulled += payload.sessions.size
            merged += mergeIntoLocal(db, payload.sessions)
            rememberSeen(prefs, entry.id, entry.updatedAt)
        }
        saveState(context, cfg, db)
        Result(0, pulled, merged, "已拉取：$pulled 条，本地新增 $merged 条")
    }

    /** 只推送本地新增。 */
    suspend fun pushOnly(context: Context, cfg: Config): Result = withContext(Dispatchers.IO) {
        requireConfigured(cfg)
        val db = Db(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val me = deviceId()
        var manifest = fetchManifest(cfg)

        val lastPushed = prefs.getLong(K_LAST_PUSHED, 0L)
        val newSessions = readLocalSince(db, lastPushed)
        val pushed = newSessions.size

        if (pushed > 0 || manifest.find(me) == null) {
            val now = nowUnix()
            pushDevice(cfg, DevicePayload(device = me, updatedAt = now, sessions = newSessions))
            manifest = manifest.upsert(DeviceEntry(me, now, countLocal(db)))
            pushManifest(cfg, manifest)
            prefs.edit().putLong(K_LAST_PUSHED, now).apply()
        }
        saveState(context, cfg, db)
        Result(pushed, 0, 0, "已推送 $pushed 条新增")
    }

    /**
     * 数据变更触发的同步：只有云端或本地确实有变化时才真正传输。
     *
     * 先 HEAD manifest（零下行流量）比对 ETag，再比对本地指纹。
     */
    suspend fun syncIfChanged(context: Context, cfg: Config): Result? =
        withContext(Dispatchers.IO) {
            if (!cfg.isConfigured || !cfg.enabled) return@withContext null
            val db = Db(context)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

            val remoteEtag = headEtag(cfg, MANIFEST_KEY)
            val lastEtag = prefs.getString(K_LAST_ETAG, null)
            val localFp = localFingerprint(db)
            val lastFp = prefs.getString(K_LAST_FP, null)

            if (remoteEtag == lastEtag && localFp == lastFp) return@withContext null
            syncNow(context, cfg)
        }

    // -----------------------------------------------------------------------
    // 本地读写
    // -----------------------------------------------------------------------

    private fun readLocalSince(db: Db, since: Long): List<SyncSession> {
        val out = ArrayList<SyncSession>()
        db.readableDatabase.rawQuery(
            "SELECT started_at, round_type, duration_secs, completed FROM sessions " +
                "WHERE started_at > ? ORDER BY started_at",
            arrayOf(since.toString()),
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

    private fun countLocal(db: Db): Int =
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM sessions", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    private fun localFingerprint(db: Db): String =
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*), COALESCE(MAX(started_at), 0) FROM sessions",
            null,
        ).use { if (it.moveToFirst()) "${it.getLong(0)}:${it.getLong(1)}" else "0:0" }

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
    // OSS 请求
    // -----------------------------------------------------------------------

    private fun rfc1123(ms: Long): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date(ms))
    }

    private fun sign(
        secret: String,
        method: String,
        contentType: String,
        date: String,
        resource: String,
    ): String {
        val toSign = "$method\n\n$contentType\n$date\n$resource"
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA1"))
        return Base64.encodeToString(mac.doFinal(toSign.toByteArray()), Base64.NO_WRAP)
    }

    private fun open(cfg: Config, key: String, method: String, contentType: String = ""): HttpURLConnection {
        val date = rfc1123(System.currentTimeMillis())
        val resource = "/${cfg.bucketName}/$key"
        val auth = sign(cfg.keySecret, method, contentType, date, resource)
        val conn = URL(cfg.urlFor(key)).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("Date", date)
        conn.setRequestProperty("Authorization", cfg.authHeader(auth))
        if (contentType.isNotEmpty()) conn.setRequestProperty("Content-Type", contentType)
        return conn
    }

    /** 读取对象，返回 (bytes, etag)；不存在时 (null, null)。 */
    private fun getObject(cfg: Config, key: String): Pair<ByteArray?, String?> {
        val conn = open(cfg, key, "GET")
        try {
            if (conn.responseCode == 404) return null to null
            if (conn.responseCode !in 200..299) {
                throw IOException("OSS 返回 ${conn.responseCode}: ${readBody(conn)}")
            }
            val etag = conn.getHeaderField("ETag")
            return conn.inputStream.use { it.readBytes() } to etag
        } finally {
            conn.disconnect()
        }
    }

    /** HEAD 只取 ETag，不产生下行流量。 */
    private fun headEtag(cfg: Config, key: String): String? {
        val conn = open(cfg, key, "HEAD")
        try {
            if (conn.responseCode == 404) return null
            if (conn.responseCode !in 200..299) return null
            return conn.getHeaderField("ETag")
        } finally {
            conn.disconnect()
        }
    }

    private fun putObject(cfg: Config, key: String, body: ByteArray) {
        val conn = open(cfg, key, "PUT", "application/json")
        try {
            conn.doOutput = true
            conn.outputStream.use { it.write(body) }
            if (conn.responseCode !in 200..299) {
                throw IOException("OSS 返回 ${conn.responseCode}: ${readBody(conn)}")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
    }

    private fun fetchManifest(cfg: Config): Manifest {
        val (raw, _) = getObject(cfg, MANIFEST_KEY)
        if (raw == null) return Manifest()
        return runCatching { json.decodeFromString<Manifest>(String(raw, Charsets.UTF_8)) }
            .getOrDefault(Manifest())
    }

    private fun pushManifest(cfg: Config, manifest: Manifest) {
        putObject(cfg, MANIFEST_KEY, json.encodeToString(Manifest.serializer(), manifest).toByteArray())
    }

    private fun deviceKey(id: String) = "$DEVICE_PREFIX$id.json"

    private fun fetchDevice(cfg: Config, id: String): DevicePayload? {
        val raw = getObject(cfg, deviceKey(id)).first ?: return null
        return runCatching { json.decodeFromString<DevicePayload>(String(raw, Charsets.UTF_8)) }
            .getOrNull()
    }

    private fun pushDevice(cfg: Config, payload: DevicePayload) {
        putObject(
            cfg,
            deviceKey(payload.device),
            json.encodeToString(DevicePayload.serializer(), payload).toByteArray(),
        )
    }

    // -----------------------------------------------------------------------
    // 状态与工具
    // -----------------------------------------------------------------------

    private fun saveState(context: Context, cfg: Config, db: Db) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val etag = runCatching { headEtag(cfg, MANIFEST_KEY) }.getOrNull()
        prefs.edit()
            .putString(K_LAST_ETAG, etag)
            .putString(K_LAST_FP, localFingerprint(db))
            .apply()
    }

    private fun readSeen(prefs: android.content.SharedPreferences): Map<String, Long> {
        val raw = prefs.getString(K_SEEN, null) ?: return emptyMap()
        // 格式：id:updated_at,id:updated_at（避免依赖 Map 序列化器）
        return raw.split(',')
            .mapNotNull { part ->
                val i = part.lastIndexOf(':')
                if (i <= 0) null
                else part.substring(0, i) to (part.substring(i + 1).toLongOrNull() ?: return@mapNotNull null)
            }
            .toMap()
    }

    private fun rememberSeen(prefs: android.content.SharedPreferences, id: String, updatedAt: Long) {
        val next = readSeen(prefs) + (id to updatedAt)
        val raw = next.entries.joinToString(",") { "${it.key}:${it.value}" }
        prefs.edit().putString(K_SEEN, raw).apply()
    }

    private fun nowUnix() = System.currentTimeMillis() / 1000

    /** 设备 ID：机型 + 短哈希，稳定且可读。 */
    private fun deviceId(): String {
        val name = "${Build.MANUFACTURER}-${Build.MODEL}".replace(" ", "").lowercase()
        val digest = MessageDigest.getInstance("SHA-1").digest(name.toByteArray())
        val short = Base64.encodeToString(digest.copyOf(6), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return "$name-$short"
    }

    private fun requireConfigured(cfg: Config) {
        if (!cfg.isConfigured) {
            throw IOException("请先填写 AccessKey ID、AccessKey Secret 和 Bucket")
        }
    }
}
