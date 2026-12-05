package com.splode.pomotroid.timer

import android.os.Bundle
import android.database.sqlite.SQLiteException
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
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
import com.splode.pomotroid.PomotroidApp
import com.splode.pomotroid.settings.SettingsStore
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
            var loaded by rememberSaveable { mutableStateOf(false) }
            var busy by remember { mutableStateOf(false) }
            var error by remember { mutableStateOf("") }
            val scope = rememberCoroutineScope()

            LaunchedEffect(pending) {
                if (pending == null) finish()
            }
            LaunchedEffect(Unit) {
                if (!loaded) {
                    try {
                        task = SettingsStore(applicationContext).flow.first().focusTop1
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
                        Column {
                            Text("默认沿用上次事项；还没做完就继续，也可以填写新事项。")
                            OutlinedTextField(
                                value = task,
                                onValueChange = { task = it },
                                label = { Text("Top1 要处理事项（必填）") },
                                enabled = loaded && !busy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (error.isNotEmpty()) Text(error)
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = loaded && !busy && task.trim().isNotEmpty(),
                            onClick = {
                                busy = true
                                scope.launch {
                                    try {
                                        engine.confirmFocusTask(task)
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
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { Text("开始专注") }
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
