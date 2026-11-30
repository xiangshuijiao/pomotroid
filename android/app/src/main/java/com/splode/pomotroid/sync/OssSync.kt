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
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import android.util.Base64

/**
 * 腾讯云 COS 云同步（增量）。
 *
 * 与桌面版 `src-tauri/src/sync/mod.rs` 使用完全相同的云端布局与签名算法，
 * 因此手机与电脑可以共用同一个 Bucket：
 *
 * ```text
 * pomotroid/
 *   devices/<device_id>.json   ← 每台设备只写自己的文件
 *   manifest.json              ← 设备清单（含各设备最后写入时间）
 * ```
 *
 * 上传只写自己那个文件且只含**待同步**（synced = 0）的记录；拉取先读 manifest
 * （几百字节），只有某设备的 `updated_at` 变了才去拉它的文件。这样单次同步
 * 流量与「待同步记录数」成正比，而不是与「历史总量」成正比。
 */
object OssSync {

    private const val MANIFEST_KEY = "pomotroid/manifest.json"
    private const val DEVICE_PREFIX = "pomotroid/devices/"

    /** 单设备分片数上限，超过则压缩成一个分片。 */
    private const val MAX_SHARDS = 50

    /**
     * 探测地域时依次尝试的候选列表。
     *
     * 按国内常用度排序，命中即停，因此绝大多数用户第一次就成功。
     * 桶名在全球 COS 内不唯一，必须配合地域才能定位，所以不能写死默认值。
     */
    private val CANDIDATE_REGIONS = listOf(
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
    )

    private const val PREFS = "oss_sync_state"
    private const val K_LAST_PUSHED = "last_pushed_ts"
    private const val K_SEEN = "seen_devices"
    private const val K_LAST_ETAG = "last_etag"
    private const val K_LAST_FP = "last_fingerprint"
    private const val K_REGION_CACHE = "region_cache"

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
        /** 已写入的分片序号（升序）。对端只需下载 `seq > 自己已见的最大 seq`。 */
        val shards: List<Int> = emptyList(),
        /** 下一个可用分片序号 */
        @SerialName("next_seq") val nextSeq: Int = 0,
    ) {
        /** 对端已见 [seenSeq] 时，还需要下载哪些分片。 */
        fun shardsAfter(seenSeq: Int?): List<Int> =
            if (seenSeq == null) shards else shards.filter { it > seenSeq }
    }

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
        // 用户常从网页/文档复制密钥，容易带上换行或首尾空格。
        // 换行混进 Authorization 头会直接导致 "Unexpected char 0x0a in header value"。
        val keyId: String get() = accessKeyId.sanitize()
        val keySecret: String get() = accessKeySecret.sanitize()
        val bucketName: String get() = bucket.sanitize()

        val isConfigured: Boolean
            get() = keyId.isNotEmpty() && keySecret.isNotEmpty() && bucketName.isNotEmpty()

        /**
         * 地域（region），如 `ap-shanghai`。
         *
         * 兼容用户直接粘贴完整域名（`bucket-1250000000.cos.ap-shanghai.myqcloud.com`）
         * 或带协议前缀的写法，统一抽出 region 段。留空时返回 `null`，
         * 由 [detectRegion] 自动探测。
         */
        val region: String?
            get() {
                val raw = endpoint.sanitize()
                if (raw.isEmpty()) return null
                val host = raw
                    .removePrefix("https://")
                    .removePrefix("http://")
                    .trimEnd('/')
                val idx = host.indexOf(".cos.")
                if (idx >= 0) {
                    val rest = host.substring(idx + 5)
                    val end = rest.indexOf(".myqcloud.com")
                    if (end > 0) return rest.substring(0, end)
                }
                return host
            }

        /** 指定地域下的 COS 访问域名：`<bucket>.cos.<region>.myqcloud.com`。 */
        fun hostIn(region: String) = "$bucketName.cos.$region.myqcloud.com"

        /** 指定地域下某个 key 的完整 URL。 */
        fun urlIn(region: String, key: String) = "https://${hostIn(region)}/$key"

        /**
         * 保存前的静态校验（与桌面端 `sync::validate_config` 保持一致）。
         *
         * 这两类错误占了 COS 同步失败的绝大多数，而且都不会自愈 ——
         * 与其让用户等到同步失败后去猜「是权限还是网络」，不如保存时就指出字段。
         */
        val configError: String?
            get() {
                if (keyId.isNotEmpty() && !keyId.startsWith("AKID")) {
                    val hint = if (keyId.startsWith("LTAI")) {
                        "以 `LTAI` 开头的是阿里云 AccessKey，在腾讯云 COS 上用不了；" +
                            "腾讯云的 SecretId 以 `AKID` 开头。"
                    } else {
                        "腾讯云的 SecretId 以 `AKID` 开头。"
                    }
                    return "SecretId 格式不对：$hint" +
                        "请到腾讯云控制台「访问管理 → API 密钥管理」重新复制。"
                }
                if (bucketName.isNotEmpty() && !looksLikeCosBucket(bucketName)) {
                    return "桶名 `$bucketName` 缺少 APPID 后缀。腾讯云 COS 的桶名形如 " +
                        "`my-pomotroid-1305415837`（末尾是数字 APPID），请到控制台复制完整桶名。"
                }
                return null
            }

        /** 桶名末尾是否带 `-<数字>` 的 APPID 后缀。 */
        private fun looksLikeCosBucket(name: String): Boolean {
            val idx = name.lastIndexOf('-')
            if (idx <= 0) return false
            val appid = name.substring(idx + 1)
            return appid.length >= 5 && appid.all { it.isDigit() }
        }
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

    /**
     * 拉取某设备自 [seenSeq] 之后的所有分片并合并。
     *
     * 返回 (下载条数, 本地新增条数, 已见到的最大分片序号)。
     */
    private fun pullDevice(
        db: Db,
        cfg: Config,
        region: String,
        entry: DeviceEntry,
        seenSeq: Int?,
    ): Triple<Int, Int, Int?> {
        var pulled = 0
        var merged = 0
        var maxSeq = seenSeq

        // 旧版单文件：manifest 里没有 shards 时回退读一次，保证升级后不丢历史数据
        if (entry.shards.isEmpty()) {
            fetchLegacyDevice(cfg, region, entry.id)?.let {
                pulled += it.sessions.size
                merged += mergeIntoLocal(db, it.sessions)
            }
            return Triple(pulled, merged, maxSeq)
        }

        for (seq in entry.shardsAfter(seenSeq)) {
            // 分片被压缩清理掉了就跳过；压缩后的新分片序号更大，会被后续拉到
            val payload = fetchShard(cfg, region, entry.id, seq) ?: continue
            pulled += payload.sessions.size
            merged += mergeIntoLocal(db, payload.sessions)
            maxSeq = maxOf(maxSeq ?: seq, seq)
        }
        return Triple(pulled, merged, maxSeq)
    }

    /**
     * 双向增量同步。
     *
     * 1. 读 manifest（几百字节），找出各设备还有哪些分片没拉过；
     * 2. 只下载这些分片并合并；
     * 3. 把本地待同步记录写成**新分片**（绝不覆盖旧分片）。
     */
    suspend fun syncNow(context: Context, cfg: Config): Result = withContext(Dispatchers.IO) {
        requireConfigured(cfg)
        val db = Db(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val me = deviceId()
        val region = resolveRegion(prefs, cfg)

        var manifest = fetchManifest(cfg, region)
        val seen = readSeen(prefs)

        var pulled = 0
        var merged = 0
        for (entry in manifest.devices) {
            if (entry.id == me) continue
            val (p, m, maxSeq) = pullDevice(db, cfg, region, entry, seen[entry.id])
            pulled += p
            merged += m
            if (maxSeq != null) rememberSeen(prefs, entry.id, maxSeq)
        }

        val pending = readPendingPush(db)
        val pushed = pending.size
        var mine = manifest.find(me) ?: DeviceEntry(me, 0)

        if (pushed > 0 || mine.shards.isEmpty()) {
            val now = nowUnix()
            val seq = mine.nextSeq
            pushShard(
                cfg, region, me, seq,
                DevicePayload(device = me, updatedAt = now, sessions = pending),
            )
            // 推送成功后才置脏标记，失败则下次重试
            markSynced(db, pending)

            mine = mine.copy(
                updatedAt = now,
                count = countLocal(db),
                shards = mine.shards + seq,
                nextSeq = seq + 1,
            )
            // 分片过多时压缩：把所有分片并成一个新分片，旧分片成为孤儿对象
            if (mine.shards.size > MAX_SHARDS) {
                mine = compactDevice(cfg, region, me, mine) ?: mine
            }

            manifest = manifest.upsert(mine)
            // manifest 写失败必须回滚脏标记：否则分片已上传但清单没登记，
            // 对端永远发现不了这批数据（孤儿分片），等于静默丢数据。
            // 回滚后下次重试会再写一个新分片，对端按 (startedAt, roundType) 去重。
            try {
                pushManifest(cfg, region, manifest)
            } catch (e: Exception) {
                runCatching { setSynced(db, pending, 0) }
                throw e
            }
            prefs.edit().putLong(K_LAST_PUSHED, now).apply()
        }

        saveState(context, cfg, region, db)
        Result(
            pushed = pushed,
            pulled = pulled,
            merged = merged,
            message = "已同步：上传 $pushed 条，拉取 $pulled 条，本地新增 $merged 条",
        )
    }

    /**
     * 把某设备的所有分片合并成一个新分片，返回更新后的清单条目。
     *
     * 新分片序号取 `nextSeq`（仍是最大值），对端按 `seq > seen` 规则会下载它。
     * 旧分片不删除（COS 删除要额外请求，且孤儿对象只占存储不产生流量）。
     */
    private fun compactDevice(
        cfg: Config,
        region: String,
        me: String,
        entry: DeviceEntry,
    ): DeviceEntry? {
        val all = ArrayList<SyncSession>()
        for (seq in entry.shards) {
            fetchShard(cfg, region, me, seq)?.let { all.addAll(it.sessions) }
        }
        if (all.isEmpty()) return null

        // 按 (startedAt, roundType) 去重，保留 completed = true 的版本
        val dedup = LinkedHashMap<Pair<Long, String>, SyncSession>()
        for (s in all) {
            val key = s.startedAt to s.roundType
            val prev = dedup[key]
            if (prev == null || (!prev.completed && s.completed)) dedup[key] = s
        }
        val sessions = dedup.values.sortedBy { it.startedAt }

        val seq = entry.nextSeq
        val now = nowUnix()
        pushShard(
            cfg, region, me, seq,
            DevicePayload(device = me, updatedAt = now, sessions = sessions),
        )
        return entry.copy(updatedAt = now, shards = listOf(seq), nextSeq = seq + 1)
    }

    /** 只拉取。 */
    suspend fun pullOnly(context: Context, cfg: Config): Result = withContext(Dispatchers.IO) {
        requireConfigured(cfg)
        val db = Db(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val me = deviceId()
        val region = resolveRegion(prefs, cfg)
        val manifest = fetchManifest(cfg, region)
        val seen = readSeen(prefs)

        var pulled = 0
        var merged = 0
        for (entry in manifest.devices) {
            if (entry.id == me) continue
            val (p, m, maxSeq) = pullDevice(db, cfg, region, entry, seen[entry.id])
            pulled += p
            merged += m
            if (maxSeq != null) rememberSeen(prefs, entry.id, maxSeq)
        }
        saveState(context, cfg, region, db)
        Result(0, pulled, merged, "已拉取：$pulled 条，本地新增 $merged 条")
    }

    /** 只推送本地新增。 */
    suspend fun pushOnly(context: Context, cfg: Config): Result = withContext(Dispatchers.IO) {
        requireConfigured(cfg)
        val db = Db(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val me = deviceId()
        val region = resolveRegion(prefs, cfg)
        var manifest = fetchManifest(cfg, region)

        val pending = readPendingPush(db)
        val pushed = pending.size
        var mine = manifest.find(me) ?: DeviceEntry(me, 0)

        if (pushed > 0 || mine.shards.isEmpty()) {
            val now = nowUnix()
            val seq = mine.nextSeq
            pushShard(
                cfg, region, me, seq,
                DevicePayload(device = me, updatedAt = now, sessions = pending),
            )
            markSynced(db, pending)

            mine = mine.copy(
                updatedAt = now,
                count = countLocal(db),
                shards = mine.shards + seq,
                nextSeq = seq + 1,
            )
            if (mine.shards.size > MAX_SHARDS) {
                mine = compactDevice(cfg, region, me, mine) ?: mine
            }

            manifest = manifest.upsert(mine)
            // manifest 写失败必须回滚脏标记，否则分片成为孤儿、对端永远发现不了
            try {
                pushManifest(cfg, region, manifest)
            } catch (e: Exception) {
                runCatching { setSynced(db, pending, 0) }
                throw e
            }
            prefs.edit().putLong(K_LAST_PUSHED, now).apply()
        }
        saveState(context, cfg, region, db)
        Result(pushed, 0, 0, "已推送 $pushed 条")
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
            val region = resolveRegion(prefs, cfg)

            val remoteEtag = headEtag(cfg, region, MANIFEST_KEY)
            val lastEtag = prefs.getString(K_LAST_ETAG, null)
            val localFp = localFingerprint(db)
            val lastFp = prefs.getString(K_LAST_FP, null)

            if (remoteEtag == lastEtag && localFp == lastFp) return@withContext null
            syncNow(context, cfg)
        }

    // -----------------------------------------------------------------------
    // 本地读写
    // -----------------------------------------------------------------------

    /// 读取所有待推送的本地记录（`synced = 0`）。
    ///
    /// 不能用 `started_at > last_pushed_ts`：番茄开始时插入并推送后，
    /// `last_pushed_ts` 就被推到当前时间，而结束时只更新 `completed`，
    /// `started_at` 不变，完成状态永远推不出去。
    private fun readPendingPush(db: Db): List<SyncSession> {
        val out = ArrayList<SyncSession>()
        db.readableDatabase.rawQuery(
            "SELECT started_at, round_type, duration_secs, completed FROM sessions " +
                "WHERE synced = 0 ORDER BY started_at",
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

    /** 推送成功后把对应记录标记为已同步。 */
    private fun markSynced(db: Db, sessions: List<SyncSession>) = setSynced(db, sessions, 1)

    /** 回滚脏标记（manifest 写失败时用），让下次同步重试这批记录。 */
    private fun setSynced(db: Db, sessions: List<SyncSession>, flag: Int) {
        if (sessions.isEmpty()) return
        db.writableDatabase.beginTransaction()
        try {
            for (s in sessions) {
                db.writableDatabase.execSQL(
                    "UPDATE sessions SET synced = ? WHERE started_at = ? AND round_type = ?",
                    arrayOf(flag, s.startedAt, s.roundType),
                )
            }
            db.writableDatabase.setTransactionSuccessful()
        } finally {
            db.writableDatabase.endTransaction()
        }
    }

    private fun countLocal(db: Db): Int =
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM sessions", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }

    /**
     * 本地数据指纹：记录条数 + 最新 started_at + 待同步条数。
     *
     * 必须包含待同步条数：番茄完成时只更新 `completed`/`synced`，
     * 条数与 `started_at` 都不变，否则「完成」这个变化检测不到，
     * 轮询会误判为「本地无变化」而跳过同步。
     */
    private fun localFingerprint(db: Db): String =
        db.readableDatabase.rawQuery(
            "SELECT COUNT(*), COALESCE(MAX(started_at), 0), " +
                "COALESCE(SUM(CASE WHEN synced = 0 THEN 1 ELSE 0 END), 0) FROM sessions",
            null,
        ).use {
            if (it.moveToFirst()) "${it.getLong(0)}:${it.getLong(1)}:${it.getLong(2)}"
            else "0:0:0"
        }

    /**
     * 把远端记录并入本地，返回新增条数。
     *
     * 去重键是 `(started_at, round_type)`，但**不能**只跳过已存在的键：
     * 番茄开始时先插入 `completed = 0` 并推送，结束时只把本地改成 `completed = 1`。
     * 若对端只收到过 `completed = 0` 的版本，它本地已有该键，简单跳过就会让
     * 「完成」永远同步不过去，两端统计各算各的。因此已存在时要按需升级状态。
     */
    private fun mergeIntoLocal(db: Db, remote: List<SyncSession>): Int {
        val existing = HashMap<Pair<Long, String>, Boolean>()
        db.readableDatabase.rawQuery(
            "SELECT started_at, round_type, completed FROM sessions", null,
        ).use { c ->
            while (c.moveToNext()) {
                existing[c.getLong(0) to c.getString(1)] = c.getInt(2) == 1
            }
        }

        var added = 0
        db.writableDatabase.beginTransaction()
        try {
            for (s in remote) {
                val key = s.startedAt to s.roundType
                val localCompleted = existing[key]
                if (localCompleted != null) {
                    // 本地是未完成、远端已完成 → 升级为已完成（不重复计数）
                    if (s.completed && !localCompleted) {
                        db.writableDatabase.execSQL(
                            "UPDATE sessions SET completed = 1, ended_at = ?, synced = 1 " +
                                "WHERE started_at = ? AND round_type = ?",
                            arrayOf(s.startedAt + s.durationSecs, s.startedAt, s.roundType),
                        )
                        existing[key] = true
                    }
                    continue
                }
                db.writableDatabase.execSQL(
                    "INSERT INTO sessions (started_at, ended_at, round_type, duration_secs, completed, synced) " +
                        "VALUES (?, ?, ?, ?, ?, 1)",
                    arrayOf(
                        s.startedAt,
                        if (s.completed) s.startedAt + s.durationSecs else null,
                        s.roundType,
                        s.durationSecs,
                        if (s.completed) 1 else 0,
                    ),
                )
                existing[key] = s.completed
                added++
            }
            db.writableDatabase.setTransactionSuccessful()
        } finally {
            db.writableDatabase.endTransaction()
        }
        return added
    }

    // -----------------------------------------------------------------------
    // 腾讯云 COS 请求（q-sign-algorithm=sha1）
    // -----------------------------------------------------------------------

    private fun hmacSha1Hex(key: ByteArray, data: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))
        return mac.doFinal(data).joinToString("") { "%02x".format(it) }
    }

    private fun sha1Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest(data).joinToString("") { "%02x".format(it) }

    /**
     * RFC 3986 百分号编码（COS 要求大写十六进制，仅保留 `A-Za-z0-9-_.~`）。
     *
     * 与官方 Go SDK 的 `safeURLEncode` 等价：`encodeURIComponent` 之外还要额外
     * 转义 `!'()*`。
     */
    private fun uriEncode(s: String): String {
        val out = StringBuilder(s.length)
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~'
            ) {
                out.append(ch)
            } else {
                out.append('%').append("%02X".format(c))
            }
        }
        return out.toString()
    }

    /**
     * 把 `(name, value)` 头列表编码成 COS 的 `HttpHeaders` 形式。
     *
     * COS 要求：头名转小写、头名与头值都做 URL 编码、按头名排序、用 `&` 连接成
     * `key1=value1&key2=value2`（**不是** HTTP 的 `key: value` 形式）。
     * 头值**不**转小写（与官方 Go/Java SDK 一致）。
     * 返回 (httpHeaders, headerList)。
     */
    private fun cosHeaders(pairs: List<Pair<String, String>>): Pair<String, String> {
        val items = pairs
            .map { (k, v) -> k.lowercase() to uriEncode(v) }
            .sortedBy { it.first }
        val headerList = items.joinToString(";") { it.first }
        val httpHeaders = items.joinToString("&") { (k, v) -> "$k=$v" }
        return httpHeaders to headerList
    }

    /**
     * 生成 COS 请求签名。
     *
     * ```text
     * SignKey     = HMAC-SHA1(SecretKey, KeyTime)
     * HttpString  = method\nuri_path\nquery_string\nhttp_headers\n
     * StringToSign= sha1\nKeyTime\nsha1(HttpString)\n
     * Signature   = HMAC-SHA1(SignKey, StringToSign)
     * ```
     */
    private fun cosAuthorization(
        secretId: String,
        secretKey: String,
        method: String,
        uriPath: String,
        query: String,
        headerPairs: List<Pair<String, String>>,
    ): String {
        val now = System.currentTimeMillis() / 1000
        // 签名有效期：现在 - 60s 到 现在 + 3600s，容忍设备时钟轻微偏差
        val keyTime = "${now - 60};${now + 3600}"
        return cosAuthorizationAt(
            secretId, secretKey, method, uriPath, query, headerPairs, keyTime,
        )
    }

    /** 与 [cosAuthorization] 相同，但显式传入 `KeyTime`，便于用固定向量做测试。 */
    internal fun cosAuthorizationAt(
        secretId: String,
        secretKey: String,
        method: String,
        uriPath: String,
        query: String,
        headerPairs: List<Pair<String, String>>,
        keyTime: String,
    ): String {
        val (httpHeaders, headerList) = cosHeaders(headerPairs)
        val signKey = hmacSha1Hex(secretKey.toByteArray(), keyTime.toByteArray())
        val httpString = "${method.lowercase()}\n$uriPath\n$query\n$httpHeaders\n"
        val stringToSign = "sha1\n$keyTime\n${sha1Hex(httpString.toByteArray())}\n"
        val signature = hmacSha1Hex(signKey.toByteArray(), stringToSign.toByteArray())

        val paramList = queryNames(query)
        return "q-sign-algorithm=sha1&q-ak=$secretId&q-sign-time=$keyTime" +
            "&q-key-time=$keyTime&q-header-list=$headerList&q-url-param-list=$paramList" +
            "&q-signature=$signature"
    }

    /** 从 `k=v&k2=v2` 形式的查询串里抽出参数名（分号分隔、已排序）。 */
    private fun queryNames(query: String): String {
        if (query.isEmpty()) return ""
        return query.split('&')
            .mapNotNull { it.substringBefore('=', "").takeIf { n -> n.isNotEmpty() } }
            .sorted()
            .joinToString(";")
    }

    private fun open(
        cfg: Config,
        region: String,
        key: String,
        method: String,
        contentType: String = "",
    ): HttpURLConnection {
        val uriPath = "/$key"
        val host = cfg.hostIn(region)
        // 参与签名的头必须与实际发送的头完全一致
        val headerPairs = buildList {
            if (contentType.isNotEmpty()) add("content-type" to contentType)
            add("host" to host)
        }
        val auth = cosAuthorization(
            cfg.keyId,
            cfg.keySecret,
            method.lowercase(),
            uriPath,
            "",
            headerPairs,
        )
        val conn = URL(cfg.urlIn(region, key)).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("Authorization", auth)
        if (contentType.isNotEmpty()) conn.setRequestProperty("Content-Type", contentType)
        return conn
    }

    /** 读取对象，返回 (bytes, etag)；不存在时 (null, null)。 */
    private fun getObject(cfg: Config, region: String, key: String): Pair<ByteArray?, String?> {
        val conn = open(cfg, region, key, "GET")
        try {
            if (conn.responseCode == 404) return null to null
            if (conn.responseCode !in 200..299) {
                throw IOException(cosFailure(conn.responseCode, readBody(conn)))
            }
            val etag = conn.getHeaderField("ETag")
            return conn.inputStream.use { it.readBytes() } to etag
        } finally {
            conn.disconnect()
        }
    }

    /** HEAD 只取 ETag，不产生下行流量。 */
    private fun headEtag(cfg: Config, region: String, key: String): String? {
        val conn = open(cfg, region, key, "HEAD")
        try {
            if (conn.responseCode == 404) return null
            if (conn.responseCode !in 200..299) return null
            return conn.getHeaderField("ETag")
        } finally {
            conn.disconnect()
        }
    }

    private fun putObject(cfg: Config, region: String, key: String, body: ByteArray) {
        val conn = open(cfg, region, key, "PUT", "application/json")
        try {
            conn.doOutput = true
            conn.outputStream.use { it.write(body) }
            if (conn.responseCode !in 200..299) {
                throw IOException(cosFailure(conn.responseCode, readBody(conn)))
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream?.bufferedReader()?.use { it.readText() }.orEmpty()
    }

    /** 从 COS 的 XML 错误体里抽出 `<Code>` 内容。 */
    private fun cosErrorCode(body: String): String? {
        val start = body.indexOf("<Code>").takeIf { it >= 0 }?.plus("<Code>".length) ?: return null
        val end = body.indexOf("</Code>", start).takeIf { it >= 0 } ?: return null
        return body.substring(start, end).trim().ifEmpty { null }
    }

    /**
     * 把 COS 的原始错误翻译成用户能直接照做的中文提示（与桌面端一致）。
     *
     * COS 的错误体是英文 + 错误码，用户看不出「我该改哪里」。
     */
    private fun cosFailure(status: Int, body: String): String {
        val code = cosErrorCode(body)
        val hint = when (code) {
            "InvalidAccessKeyId" ->
                "SecretId 无效。腾讯云的 SecretId 必须以 `AKID` 开头；" +
                    "以 `LTAI` 开头的是阿里云 AccessKey，在这里用不了。" +
                    "请到腾讯云控制台「访问管理 → API 密钥管理」重新复制 SecretId 与 SecretKey。"
            "SignatureDoesNotMatch" ->
                "SecretKey 不正确（签名校验失败）。请重新复制完整的 SecretKey，注意不要漏掉结尾字符。"
            "NoSuchBucket" ->
                "桶不存在。腾讯云桶名必须带 APPID 后缀，形如 `my-pomotroid-1305415837`；" +
                    "只填 `my-pomotroid` 会找不到桶。"
            "AccessDenied" ->
                "没有权限。请确认该密钥所属账号/子账号被授予了这个桶的读写权限" +
                    "（需要 GetObject、PutObject、HeadObject、GetBucket）。"
            "RequestTimeTooSkewed" -> "本机系统时间偏差过大，请校准系统时间后重试。"
            else -> null
        }

        val base = hint?.let { "COS 同步失败：$it" } ?: "COS 返回 $status"
        val withCode = if (code.isNullOrEmpty()) base else "$base（错误码 $code）"
        // 只对未知错误附带原始响应体，已知错误不必再刷一屏 XML。
        return if (hint == null) "$withCode: $body" else withCode
    }

    /**
     * 判断桶是否存在于指定地域（HEAD 桶根路径，零下行流量）。
     *
     * 返回 200 = 存在且有权限；403 = 存在但无权限；404 = 该地域没有这个桶。
     */
    private fun headBucket(cfg: Config, region: String): Int {
        val host = cfg.hostIn(region)
        val auth = cosAuthorization(
            cfg.keyId,
            cfg.keySecret,
            "head",
            "/",
            "",
            listOf("host" to host),
        )
        val conn = URL("https://$host/").openConnection() as HttpURLConnection
        conn.requestMethod = "HEAD"
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.setRequestProperty("Authorization", auth)
        return try {
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 探测桶所在地域。
     *
     * COS 的桶名不是全局唯一的，必须配合地域才能定位。用户只填桶名时，
     * 逐个候选地域发一次 HEAD，命中即停。
     *
     * 密钥完全无效时所有地域都会返回 403，无法区分，所以优先返回 200 的地域；
     * 只有全部是 403 时才退回第一个 403 的地域（桶大概率在那里，只是权限不足）。
     */
    private fun detectRegion(cfg: Config): String {
        var forbidden: String? = null
        for (region in CANDIDATE_REGIONS) {
            val code = runCatching { headBucket(cfg, region) }.getOrDefault(404)
            when {
                code in 200..299 -> return region
                code == 403 && forbidden == null -> forbidden = region
            }
        }
        forbidden?.let { return it }
        throw IOException(
            "在常见地域都找不到桶 ${cfg.bucketName}。" +
                "请确认桶名包含 APPID 后缀（如 my-pomotroid-1305415837）。"
        )
    }

    /**
     * 解析出可用地域：优先用配置里的，否则自动探测。
     *
     * 探测结果会缓存到 SharedPreferences（`region_cache`），避免每次同步都
     * 重新扫一遍候选地域（19 次 HEAD 请求）。桶名或密钥变化时缓存自动失效。
     */
    private fun resolveRegion(
        prefs: android.content.SharedPreferences,
        cfg: Config,
    ): String {
        cfg.region?.let { return it }
        val cacheKey = "${cfg.bucketName}|${cfg.keyId}"
        val cached = prefs.getString(K_REGION_CACHE, null)
        if (cached != null) {
            val i = cached.indexOf('|')
            if (i > 0 && cached.substring(0, i) == cacheKey) {
                return cached.substring(i + 1)
            }
        }
        val region = detectRegion(cfg)
        prefs.edit().putString(K_REGION_CACHE, "$cacheKey|$region").apply()
        return region
    }

    private fun fetchManifest(cfg: Config, region: String): Manifest {
        val (raw, _) = getObject(cfg, region, MANIFEST_KEY)
        if (raw == null) return Manifest()
        return runCatching { json.decodeFromString<Manifest>(String(raw, Charsets.UTF_8)) }
            .getOrDefault(Manifest())
    }

    private fun pushManifest(cfg: Config, region: String, manifest: Manifest) {
        putObject(
            cfg,
            region,
            MANIFEST_KEY,
            json.encodeToString(Manifest.serializer(), manifest).toByteArray(),
        )
    }

    private fun shardKey(id: String, seq: Int) = "$DEVICE_PREFIX$id/$seq.json"

    /** 旧版（单文件全量）设备文件的 key，仅用于升级时回退读取。 */
    private fun legacyDeviceKey(id: String) = "$DEVICE_PREFIX$id.json"

    private fun fetchShard(cfg: Config, region: String, id: String, seq: Int): DevicePayload? {
        val raw = getObject(cfg, region, shardKey(id, seq)).first ?: return null
        return runCatching { json.decodeFromString<DevicePayload>(String(raw, Charsets.UTF_8)) }
            .getOrNull()
    }

    /** 读取旧版单文件设备数据（升级兼容）。 */
    private fun fetchLegacyDevice(cfg: Config, region: String, id: String): DevicePayload? {
        val raw = getObject(cfg, region, legacyDeviceKey(id)).first ?: return null
        return runCatching { json.decodeFromString<DevicePayload>(String(raw, Charsets.UTF_8)) }
            .getOrNull()
    }

    private fun pushShard(cfg: Config, region: String, id: String, seq: Int, payload: DevicePayload) {
        putObject(
            cfg,
            region,
            shardKey(id, seq),
            json.encodeToString(DevicePayload.serializer(), payload).toByteArray(),
        )
    }

    // -----------------------------------------------------------------------
    // 状态与工具
    // -----------------------------------------------------------------------

    private fun saveState(context: Context, cfg: Config, region: String, db: Db) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val etag = runCatching { headEtag(cfg, region, MANIFEST_KEY) }.getOrNull()
        prefs.edit()
            .putString(K_LAST_ETAG, etag)
            .putString(K_LAST_FP, localFingerprint(db))
            .apply()
    }

    /**
     * 读取「已见分片序号」。
     *
     * 旧版（阿里云 OSS 单文件覆盖）存的是 `设备:updated_at 时间戳`，
     * 新格式是 `设备:分片序号`。时间戳（如 1796007620）会被当成分片序号，
     * 导致 `seq > seen` 把所有分片都过滤掉 —— 永远拉不到数据。
     *
     * 分片序号是「从 0 开始的小整数」，因此把明显超出合理范围的值视为旧格式
     * 并丢弃，让该设备重新全量拉取一次（合并是幂等的，不会重复计数）。
     */
    private fun readSeen(prefs: android.content.SharedPreferences): Map<String, Int> {
        val raw = prefs.getString(K_SEEN, null) ?: return emptyMap()
        // 格式：id:seq,id:seq（避免依赖 Map 序列化器）
        return raw.split(',')
            .mapNotNull { part ->
                val i = part.lastIndexOf(':')
                if (i <= 0) return@mapNotNull null
                val seq = part.substring(i + 1).toIntOrNull() ?: return@mapNotNull null
                // 分片序号不可能超过 10000；更大的值一定是旧格式的时间戳
                if (seq < 0 || seq > 10_000) return@mapNotNull null
                part.substring(0, i) to seq
            }
            .toMap()
    }

    private fun rememberSeen(prefs: android.content.SharedPreferences, id: String, seq: Int) {
        val cur = readSeen(prefs)
        val next = cur + (id to maxOf(cur[id] ?: seq, seq))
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
            throw IOException("请先填写 SecretId、SecretKey 和 Bucket")
        }
    }
}
