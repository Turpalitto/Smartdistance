package com.remotedroid.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.remotedroid.core.RelayAccess
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
fun RelayDialog() {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("Резервная связь TURN") }
    if (!open) return
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) open = false },
        title = { Text("Резервная связь") },
        text = {
            androidx.compose.foundation.layout.Column {
                val until = RelayAccess.expiry * 1000
                Text(if (until > System.currentTimeMillis())
                    "Доступно до " + DateFormat.getTimeInstance().format(Date(until))
                else "Получите у администратора отдельный код для каждого телефона. Введите его перед подключением по ID.")
                OutlinedTextField(code, { code = it.trim().take(32) }, singleLine = true,
                    label = { Text("Код TURN") }, visualTransformation = PasswordVisualTransformation(),
                    enabled = !busy)
                if (failed) Text("Проверьте код и соединение с сервером.", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && code.length == 32, onClick = {
                val ticket = code
                code = ""
                busy = true
                scope.launch {
                    runCatching { RelayAccess.exchange(ticket) }
                        .onSuccess { open = false }.onFailure { failed = true }
                    busy = false
                }
            }) { Text(if (busy) "Проверка…" else "Активировать") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { open = false }) { Text("Закрыть") } }
    )
}
