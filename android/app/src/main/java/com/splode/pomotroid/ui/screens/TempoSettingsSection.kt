package com.splode.pomotroid.ui.screens

import android.util.Log
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import com.splode.pomotroid.tempo.TempoClient
import com.splode.pomotroid.tempo.TempoConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

@Composable
fun TempoSettingsSection() {
    val context = LocalContext.current
    val client = remember { TempoClient(context.applicationContext) }
    val scope = rememberCoroutineScope()
    var config by remember { mutableStateOf(TempoConfig()) }
    var hasToken by remember { mutableStateOf(false) }
    var hasJiraToken by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf(false) }
    var verified by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("") }

    suspend fun load() {
        val (saved, hasJournal) = withContext(Dispatchers.IO) { client.loadConfig() to client.hasJournal() }
        hasToken = saved.token.isNotEmpty()
        hasJiraToken = saved.jiraToken.isNotEmpty()
        config = saved.copy(token = "", jiraToken = "")
        pending = hasJournal
    }
    suspend fun run(action: suspend () -> Unit) {
        busy = true
        status = ""
        try { action(); load(); status = "已保存" }
        catch (e: IOException) {
            Log.e("TempoSettings", "Local Tempo operation failed")
            status = e.message ?: "本机配置操作失败"
        } catch (e: IllegalArgumentException) {
            Log.w("TempoSettings", "Invalid Jira configuration")
            status = e.message ?: "配置无效"
        } finally { busy = false }
    }
    LaunchedEffect(Unit) { run { load() } }

    Column {
        Text("工时时长＝专注时长＋短休息时长，起点为确认时间；暂停或重置不修改工时。配置 Tempo Token 和 Jira 地址、邮箱及 API Token，账号自动获取。凭据仅保存在此设备、不云同步。",
            color = com.splode.pomotroid.ui.theme.themeColors.foreground.copy(alpha = .6f),
            fontSize = 12.sp)
        Group {
        ToggleRow("提交专注工时到 Tempo", checked = config.enabled, enabled = !busy,
            onChange = { config = config.copy(enabled = it) })
        ToggleRow("必须登记成功才能开始", checked = config.requireSuccess, enabled = !busy,
            onChange = { config = config.copy(requireSuccess = it) })
        TempoField("Tempo Token${if (hasToken) "（已保存，留空沿用）" else ""}", config.token, !busy, true) {
            config = config.copy(token = it)
        }
        TempoField("Jira URL", config.jiraUrl, !busy) { config = config.copy(jiraUrl = it) }
        TempoField("Jira Email", config.jiraEmail, !busy) { config = config.copy(jiraEmail = it) }
        TempoField("Jira API Token${if (hasJiraToken) "（已保存，留空沿用）" else ""}", config.jiraToken, !busy, true) {
            config = config.copy(jiraToken = it)
        }
        }
        TextButton(enabled = !busy, onClick = {
            scope.launch { run { withContext(Dispatchers.IO) { client.saveConfig(config) } } }
        }) { Text("保存") }
        if (pending) {
            Text("上次工时提交需核对，不会自动重复登记。请先在 Tempo 核对并处理已有工时，再解除提交锁。")
            ToggleRow("已核对并处理上次提交", checked = verified, enabled = !busy, onChange = { verified = it })
            TextButton(enabled = !busy && verified, onClick = {
                scope.launch { run { withContext(Dispatchers.IO) { client.clearJournal() } } }
            }) { Text("解除提交锁") }
        }
        if (status.isNotEmpty()) Text(status)
    }
}

@Composable
private fun TempoField(label: String, value: String, enabled: Boolean, secret: Boolean = false, onChange: (String) -> Unit) {
    TextFieldRow(label, value, "", onChange, enabled = enabled, secret = secret)
}
