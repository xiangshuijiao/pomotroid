package com.splode.pomotroid.timer

import android.os.Bundle
import android.database.sqlite.SQLiteException
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.splode.pomotroid.PomotroidApp
import com.splode.pomotroid.settings.SettingsStore
import com.splode.pomotroid.tempo.JiraIssue
import com.splode.pomotroid.tempo.TempoClient
import com.splode.pomotroid.ui.theme.PomotroidTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.IOException

class FocusTaskActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        val engine = (applicationContext as PomotroidApp).timerEngine
        setContent {
            val pending by engine.focusTaskRequest.collectAsState()
            var task by rememberSaveable { mutableStateOf("") }
            var issue by rememberSaveable { mutableStateOf("") }
            var loaded by rememberSaveable { mutableStateOf(false) }
            var busy by remember { mutableStateOf(false) }
            var error by remember { mutableStateOf("") }
            var choices by remember { mutableStateOf(emptyList<JiraIssue>()) }
            var nextPageToken by remember { mutableStateOf<String?>(null) }
            var searching by remember { mutableStateOf(false) }
            var searched by remember { mutableStateOf(false) }
            var queryError by remember { mutableStateOf("") }
            val client = remember { TempoClient(applicationContext) }
            val scope = rememberCoroutineScope()

            fun loadIssues(append: Boolean = false) {
                if (busy || searching) return
                val token = if (append) nextPageToken else null
                searching = true
                queryError = ""
                if (!append) {
                    choices = emptyList()
                    nextPageToken = null
                    searched = false
                }
                scope.launch {
                    try {
                        val result = client.searchMyIssues(token)
                        choices = (choices + result.issues).distinctBy { it.key }
                        nextPageToken = result.nextPageToken
                        searched = true
                    } catch (e: IOException) {
                        Log.e("FocusTaskActivity", "Jira task search failed", e)
                        queryError = e.localizedMessage ?: "查询 Jira 任务失败；仍可手动填写任务号"
                    } catch (e: IllegalArgumentException) {
                        Log.w("FocusTaskActivity", "Invalid Jira search configuration", e)
                        queryError = e.localizedMessage ?: "Jira 配置无效；仍可手动填写任务号"
                    } finally {
                        searching = false
                    }
                }
            }

            LaunchedEffect(pending) {
                if (pending == null) finish()
            }
            LaunchedEffect(Unit) {
                if (!loaded) {
                    try {
                        val settings = SettingsStore(applicationContext).flow.first()
                        task = settings.focusTop1
                        issue = settings.focusJiraIssue
                        loaded = true
                    } catch (e: IOException) {
                        Log.e("FocusTaskActivity", "Failed to read previous Top1 task", e)
                        error = "读取上次事项失败：${e.localizedMessage}"
                    }
                }
            }

            PomotroidTheme {
                AlertDialog(
                    onDismissRequest = {
                        if (!busy) { engine.cancelFocusTask(); finish() }
                    },
                    title = { Text("这次专注的 Top1 事项") },
                    text = {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Text("默认沿用上次事项；还没做完就继续，也可以填写新事项。")
                            OutlinedTextField(
                                value = task,
                                onValueChange = { task = it },
                                label = { Text("Top1 要处理事项（必填）") },
                                enabled = loaded && !busy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = issue,
                                onValueChange = { issue = it },
                                label = { Text("Jira 任务（必填：ABC-123 或数字 issueId）") },
                                enabled = loaded && !busy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            TextButton(
                                enabled = loaded && !busy && !searching,
                                onClick = { loadIssues() },
                            ) { Text(if (searching) "正在查询 Jira…" else "查询我的未完成任务") }
                            if (queryError.isNotEmpty()) {
                                Text(queryError, color = MaterialTheme.colorScheme.error)
                            }
                            if (choices.isNotEmpty()) {
                                Text(
                                    "仅显示经办人为自己且未完成的任务，按最近更新排序。点击选入任务号，专注内容保持不变。",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                                    items(choices, key = { it.key }) { choice ->
                                        OutlinedCard(
                                            onClick = { issue = choice.key },
                                            enabled = !busy,
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                        ) {
                                            Column(Modifier.padding(12.dp)) {
                                                Text(
                                                    "${choice.key} · ${choice.status}",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                                Text(
                                                    choice.summary,
                                                    maxLines = 3,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                            } else if (searched && nextPageToken == null && !searching) {
                                Text("未找到经办人为自己的未完成任务。", style = MaterialTheme.typography.bodySmall)
                            }
                            if (nextPageToken != null) {
                                TextButton(
                                    enabled = !busy && !searching,
                                    onClick = { loadIssues(true) },
                                ) { Text("加载更多任务") }
                            }
                            if (error.isNotEmpty()) Text(error)
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = loaded && !busy && task.trim().isNotEmpty() && issue.trim().isNotEmpty(),
                            onClick = {
                                busy = true
                                scope.launch {
                                    try {
                                        val warning = engine.confirmFocusTask(task, issue)
                                        if (warning != null) Toast.makeText(
                                            applicationContext, "计时已开始，但 Tempo 需要处理：$warning", Toast.LENGTH_LONG,
                                        ).show()
                                        finish()
                                    } catch (e: IOException) {
                                        Log.e("FocusTaskActivity", "Failed to save Top1 task", e)
                                        error = "保存事项失败：${e.localizedMessage}"
                                    } catch (e: IllegalArgumentException) {
                                        Log.w("FocusTaskActivity", "Focus request is no longer valid", e)
                                        error = e.localizedMessage ?: "无法开始专注"
                                    } catch (e: SQLiteException) {
                                        Log.e("FocusTaskActivity", "Failed to start focus session", e)
                                        error = "开始专注失败：${e.localizedMessage}"
                                    } catch (e: IllegalStateException) {
                                        Log.w("FocusTaskActivity", "Focus submission is in progress")
                                        error = e.localizedMessage ?: "请等待提交完成"
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { Text(if (busy) "正在提交…" else "开始专注") }
                    },
                    dismissButton = {
                        TextButton(enabled = !busy, onClick = {
                            engine.cancelFocusTask()
                            finish()
                        }) { Text("取消") }
                    },
                )
            }
        }
    }
}
