package com.splode.pomotroid.workday

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar

/**
 * 中国法定工作日查询。
 *
 * 调休制度意味着「周六周日可能是工作日，周一至周五可能是休息日」，
 * 因此不能简单用星期几判断，必须查法定节假日表。
 *
 * 多源策略（公司网络限制较多，单一接口随时可能不可用）：
 * 1. `timor.tech` —— 免费、无需 key
 * 2. `api.apihubs.cn` —— 备用公共接口
 * 3. 本地缓存 —— 按日期缓存到 SharedPreferences
 * 4. 兜底 —— 周一至周五视为工作日
 */
object Workday {

    private const val PREFS = "workday_cache"
    private const val KEY_PREFIX = "d_"

    private val json = Json { ignoreUnknownKeys = true }

    data class Info(val isWorkday: Boolean, val fromCache: Boolean)

    /** 查询指定日期（`YYYY-MM-DD`）是否法定工作日。 */
    suspend fun isWorkday(context: Context, date: String): Info = withContext(Dispatchers.IO) {
        readCache(context, date)?.let { return@withContext Info(it, true) }

        for (source in SOURCES) {
            try {
                val v = source.fetch(date)
                if (v != null) {
                    writeCache(context, date, v)
                    return@withContext Info(v, false)
                }
            } catch (_: Exception) {
                // 换下一个源
            }
        }

        Info(weekdayFallback(date), false)
    }

    /** 同步读取缓存（缓存未命中时按星期兜底），供提醒线程使用。 */
    fun cachedIsWorkday(context: Context, date: String): Boolean =
        readCache(context, date) ?: weekdayFallback(date)

    // -----------------------------------------------------------------------
    // 数据源
    // -----------------------------------------------------------------------

    private class Source(
        val name: String,
        val buildUrl: (String) -> String,
        val parse: (String) -> Boolean?,
    )

    private val SOURCES = listOf(
        // timor.tech: {"code":0,"type":{"type":0|1|2|3}}
        // 0=工作日 1=周末 2=节日 3=调休上班
        Source(
            name = "timor.tech",
            buildUrl = { d -> "https://timor.tech/api/holiday/info/$d" },
            parse = { body ->
                val r = runCatching { json.decodeFromString<TimorResp>(body) }.getOrNull()
                if (r == null || r.code != 0) null
                else r.type?.let { it.kind == 0 || it.kind == 3 }
            },
        ),
        // apihubs.cn: {"code":0,"data":{"list":[{"workday":1|0}]}}
        Source(
            name = "apihubs.cn",
            buildUrl = { d -> "https://api.apihubs.cn/holiday/get?date=${d.replace("-", "")}&size=1" },
            parse = { body ->
                val r = runCatching { json.decodeFromString<HubsResp>(body) }.getOrNull()
                if (r == null || r.code != 0) null
                else r.data?.list?.firstOrNull()?.workday?.let { it == 1 }
            },
        ),
    )

    @Serializable
    private data class TimorTy(@SerialName("type") val kind: Int = -1)

    @Serializable
    private data class TimorResp(val code: Int = -1, @SerialName("type") val type: TimorTy? = null)

    @Serializable
    private data class HubsItem(val workday: Int? = null)

    @Serializable
    private data class HubsData(val list: List<HubsItem>? = null)

    @Serializable
    private data class HubsResp(val code: Int = -1, val data: HubsData? = null)

    private fun Source.fetch(date: String): Boolean? {
        val conn = URL(buildUrl(date)).openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.setRequestProperty("User-Agent", "pomotroid-android/1.9")
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            parse(body)
        } catch (_: IOException) {
            null
        } finally {
            conn.disconnect()
        }
    }

    // -----------------------------------------------------------------------
    // 缓存
    // -----------------------------------------------------------------------

    private fun readCache(context: Context, date: String): Boolean? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.contains(KEY_PREFIX + date)) return null
        return p.getBoolean(KEY_PREFIX + date, false)
    }

    private fun writeCache(context: Context, date: String, v: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_PREFIX + date, v).apply()
    }

    /** 清理 7 天前的缓存。 */
    fun pruneCache(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val cutoff = todayString(daysAgo = 7)
        val editor = p.edit()
        p.all.keys
            .filter { it.startsWith(KEY_PREFIX) && it.removePrefix(KEY_PREFIX) < cutoff }
            .forEach { editor.remove(it) }
        editor.apply()
    }

    // -----------------------------------------------------------------------
    // 日期工具
    // -----------------------------------------------------------------------

    fun todayString(daysAgo: Int = 0): String {
        val c = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, -daysAgo) }
        return "%04d-%02d-%02d".format(
            c.get(Calendar.YEAR),
            c.get(Calendar.MONTH) + 1,
            c.get(Calendar.DAY_OF_MONTH),
        )
    }

    /** 当前时刻是当天第几分钟。 */
    fun minuteOfDay(): Int {
        val c = Calendar.getInstance()
        return c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
    }

    /** 星期几兜底：周一至周五视为工作日。 */
    private fun weekdayFallback(date: String): Boolean {
        val parts = date.split("-")
        if (parts.size != 3) return true
        val y = parts[0].toIntOrNull() ?: return true
        val m = parts[1].toIntOrNull() ?: return true
        val d = parts[2].toIntOrNull() ?: return true
        val c = Calendar.getInstance().apply {
            clear()
            set(y, m - 1, d)
        }
        return when (c.get(Calendar.DAY_OF_WEEK)) {
            Calendar.SATURDAY, Calendar.SUNDAY -> false
            else -> true
        }
    }
}
