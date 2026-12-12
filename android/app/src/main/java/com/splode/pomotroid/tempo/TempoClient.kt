package com.splode.pomotroid.tempo

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

@Serializable
data class TempoConfig(
    val enabled: Boolean = false,
    val requireSuccess: Boolean = false,
    val accountId: String = "",
    val token: String = "",
    val jiraUrl: String = "",
    val jiraEmail: String = "",
    val jiraToken: String = "",
)

@Serializable
internal data class TempoJournal(
    val task: String,
    val issue: String,
    val startedAt: Long,
    val worklogId: Long? = null,
    val accountId: String,
    val durationSecs: Int = 0,
)

class TempoClient(context: Context) {
    private val root = context.noBackupFilesDir
    private val json = Json { ignoreUnknownKeys = true }

    private fun read(name: String): String? = synchronized(lock) {
        val file = AtomicFile(File(root, name))
        try { file.openRead().use { it.readBytes().toString(Charsets.UTF_8) } }
        catch (e: java.io.FileNotFoundException) {
            if (File(root, name).exists()) throw IOException("无法读取本机 Tempo 配置", e)
            null
        }
    }

    private fun write(name: String, text: String) = synchronized(lock) {
        val file = AtomicFile(File(root, name))
        val stream = file.startWrite()
        try {
            stream.write(text.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (e: IOException) {
            file.failWrite(stream)
            throw e
        }
    }

    fun loadConfig(): TempoConfig = try {
        read(CONFIG)?.let { json.decodeFromString<TempoConfig>(it) } ?: TempoConfig()
    } catch (e: kotlinx.serialization.SerializationException) {
        throw IOException("本机 Tempo 配置无效", e)
    }

    fun saveConfig(config: TempoConfig) {
        if (config.jiraUrl.isNotBlank()) validateJiraUrl(config.jiraUrl)
        val old = loadConfig()
        write(CONFIG, json.encodeToString(TempoConfig.serializer(), config.copy(
            accountId = "",
            token = config.token.ifEmpty { old.token },
            jiraToken = config.jiraToken.ifEmpty { old.jiraToken },
        )))
    }

    fun hasJournal(): Boolean = read(JOURNAL) != null

    fun clearJournal() = synchronized(lock) {
        if (submitting.get()) throw IOException("正在提交工时，请等待结果")
        AtomicFile(File(root, JOURNAL)).delete()
        if (File(root, JOURNAL).exists()) throw IOException("解除 Tempo 提交锁失败")
    }

    internal fun writeJournal(value: TempoJournal) {
        write(JOURNAL, json.encodeToString(TempoJournal.serializer(), value))
    }

    internal fun readJournal(): TempoJournal? = read(JOURNAL)?.let {
        try { json.decodeFromString<TempoJournal>(it) }
        catch (e: kotlinx.serialization.SerializationException) {
            throw IOException("提交记录无效，请核对 Tempo 后解除提交锁", e)
        }
    }

    suspend fun submit(config: TempoConfig, task: String, issue: String, startedAt: Long, durationSecs: Int): Long =
        submitTo(config, task, issue, startedAt, durationSecs, API)

    internal suspend fun submitTo(config: TempoConfig, task: String, issue: String, startedAt: Long,
        durationSecs: Int, api: String, jiraApi: String? = null): Long =
        withContext(Dispatchers.IO) {
            if (!submitting.compareAndSet(false, true)) throw IOException("正在提交另一笔工时")
            try {
                if (config.token.isBlank()) {
                    throw IOException("请在设置中配置个人 Tempo Token")
                }
                if (config.jiraEmail.isBlank() || config.jiraToken.isBlank()) {
                    throw IOException("请配置 Jira 地址、邮箱及 API Token，以自动获取账号")
                }
                val basic = Base64.encodeToString(
                    "${config.jiraEmail.trim()}:${config.jiraToken.trim()}".toByteArray(Charsets.UTF_8), Base64.NO_WRAP,
                )
                val base = jiraApi ?: validateJiraUrl(config.jiraUrl).trimEnd('/')
                val myself = request("$base/rest/api/3/myself", "GET", "Basic $basic", null)
                if (myself.first != 200) throw IOException("自动获取 Jira 账号失败（HTTP ${myself.first}）")
                val account = try { JSONObject(myself.second).getString("accountId") }
                    catch (e: JSONException) { throw IOException("Jira 账号响应无效") }
                if (account.isBlank()) throw IOException("Jira 未返回 Account ID")
                val old = readJournal()
                if (old != null) {
                    return@withContext receipt(old, task, issue, startedAt, account, durationSecs)
                }
                val issueId = issue.toLongOrNull() ?: run {
                    if (config.jiraEmail.isBlank() || config.jiraToken.isBlank()) {
                        throw IOException("任务号需要 Jira 地址、邮箱及 API Token，也可填写数字 issueId")
                    }
                    val url = validateJiraUrl(config.jiraUrl).trimEnd('/') + "/rest/api/3/issue/$issue?fields=id"
                    val basic = Base64.encodeToString(
                        "${config.jiraEmail.trim()}:${config.jiraToken.trim()}".toByteArray(Charsets.UTF_8),
                        Base64.NO_WRAP,
                    )
                    val result = request(url, "GET", "Basic $basic", null)
                    if (result.first != 200) throw IOException("查询 Jira 失败（HTTP ${result.first}），请检查认证和任务权限")
                    parseId(result.second, "id")
                }
                val journal = TempoJournal(task, issue, startedAt, accountId = account, durationSecs = durationSecs)
                writeJournal(journal)
                val result = request(
                    "$api/worklogs", "POST", "Bearer ${config.token.trim()}",
                    payload(task, issueId, account, startedAt, durationSecs).toString(),
                )
                if (result.first !in listOf(200, 201)) {
                    throw IOException("Tempo 提交失败（HTTP ${result.first}），请检查权限及必填工时属性，并核对后解除提交锁")
                }
                val id = parseId(result.second, "tempoWorklogId")
                writeJournal(journal.copy(worklogId = id))
                id
            } finally { submitting.set(false) }
        }

    private fun request(url: String, method: String, authorization: String, body: String?): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.requestMethod = method
            connection.setRequestProperty("Authorization", authorization)
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val text = if (status in 200..299) connection.inputStream.bufferedReader().use { it.readText() } else ""
            return status to text
        } catch (e: IOException) {
            throw IOException(if (method == "POST")
                "Tempo 连接失败，提交结果不确定；请核对 Tempo 后解除提交锁"
                else "Jira 连接失败，尚未提交 Tempo 工时")
        } finally { connection.disconnect() }
    }

    companion object {
        private const val API = "https://api.tempo.io/4"
        private const val CONFIG = "tempo-config.json"
        private const val JOURNAL = "tempo-journal.json"
        private val lock = Any()
        private val submitting = AtomicBoolean(false)

        fun validateIssue(value: String): String {
            val issue = value.trim().uppercase(Locale.ROOT)
            require(issue.toLongOrNull()?.let { it > 0 } == true || Regex("[A-Z][A-Z0-9_]*-[0-9]+").matches(issue)) {
                "请填写 Jira 任务号（ABC-123）或正数 issueId"
            }
            return issue
        }

        fun validateJiraUrl(value: String): String {
            val uri = try { URI(value.trim()) }
            catch (e: java.net.URISyntaxException) { throw IllegalArgumentException("Jira 地址无效") }
            require(uri.scheme == "https" && uri.host != null && uri.userInfo == null
                && uri.query == null && uri.fragment == null && uri.path in listOf("", "/")) {
                "Jira 地址须为 HTTPS 站点，不含路径或嵌入的凭据"
            }
            return value.trim()
        }

        internal fun payload(task: String, issueId: Long, account: String, startedAt: Long, durationSecs: Int): JSONObject {
            val local = Instant.ofEpochSecond(startedAt).atZone(ZoneId.systemDefault())
            return JSONObject().put("issueId", issueId).put("authorAccountId", account)
                .put("startDate", local.toLocalDate().toString())
                .put("startTime", local.format(DateTimeFormatter.ofPattern("HH:mm:ss")))
                .put("timeSpentSeconds", durationSecs).put("description", task)
        }

        internal fun receipt(old: TempoJournal, task: String, issue: String, startedAt: Long, account: String, durationSecs: Int): Long {
            if (old.task == task && old.issue == issue && old.startedAt == startedAt
                && old.accountId == account && old.durationSecs == durationSecs && old.worklogId != null) {
                return old.worklogId
            }
            throw IOException("上次工时需核对；请在 Tempo 核对后到设置解除提交锁，不会自动重复登记")
        }

        private fun parseId(text: String, key: String): Long {
            val id = try { JSONObject(text).getString(key).toLongOrNull() }
            catch (e: JSONException) { throw IOException("接口响应无效，请核对 Tempo 后重试") }
            if (id == null || id <= 0) throw IOException("接口返回的 ID 无效，请核对 Tempo 后重试")
            return id
        }
    }
}
