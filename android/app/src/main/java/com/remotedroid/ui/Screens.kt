package com.remotedroid.ui

import androidx.compose.material3.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.remotedroid.BuildConfig
import com.remotedroid.controller.CtlUi
import com.remotedroid.controller.Phase
import com.remotedroid.controller.Target
import com.remotedroid.core.Invite
import com.remotedroid.core.LanDiscovery
import com.remotedroid.core.LanHost
import com.remotedroid.host.HostUi

class HomeActions(
    val connect: (Target, Boolean) -> Unit,
    val cancel: () -> Unit,
    val scanQr: () -> Unit,
    val startHost: () -> Unit,
    val stopHost: () -> Unit,
    val openNotifications: () -> Unit,
    val openAccessibility: () -> Unit,
    val revoke: () -> Unit,
    val endSession: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(ctl: CtlUi, host: HostUi, a11y: Boolean, actions: HomeActions, notifications: Boolean) {
    var tab by remember { mutableIntStateOf(0) }
    LaunchedEffect(host.running) { if (host.running) tab = 1 }
    val snack = remember { SnackbarHostState() }

    LaunchedEffect(ctl.phase, ctl.message) { if (ctl.phase == Phase.ERROR) ctl.message?.let { snack.showSnackbar(it) } }
    LaunchedEffect(host.notice) { host.notice?.let { snack.showSnackbar(it) } }

    Scaffold(snackbarHost = { SnackbarHost(snack) }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Text("Smartdistance", fontSize = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(20.dp, 20.dp, 20.dp, 4.dp))
            Text(if (BuildConfig.ASSISTED) "Управление с разрешения владельца" else "Совместный просмотр", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp))
            if (BuildConfig.SIGNALING_URL.isNotEmpty() && !host.running && ctl.phase in listOf(Phase.IDLE, Phase.ERROR)) RelayDialog()
            Spacer(Modifier.height(12.dp))
            TabRow(selectedTabIndex = tab) {
                Tab(tab == 0, { tab = 0 }, enabled = !host.running, text = { Text("Помочь") })
                Tab(tab == 1, { tab = 1 }, enabled = ctl.phase in listOf(Phase.IDLE, Phase.ERROR), text = { Text("Получить помощь") })
            }
            AnimatedContent(
                targetState = tab, label = "tab",
                transitionSpec = {
                    val dir = if (targetState > initialState) 1 else -1
                    (slideInHorizontally { it * dir / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it * dir / 3 } + fadeOut())
                },
            ) { t -> if (t == 0) ControllerTab(ctl, actions) else HostTab(host, a11y, actions, notifications) }
        }
    }
}

// ───────────────────────── Controller ─────────────────────────

@Composable
private fun ControllerTab(ctl: CtlUi, a: HomeActions) {
    val ctx = LocalContext.current
    var method by remember { mutableIntStateOf(if (BuildConfig.SIGNALING_URL.isEmpty()) 1 else 0) }
    var id by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var withVoice by remember { mutableStateOf(false) }
    fun connect(target: Target) = a.connect(target, withVoice)
    var ip by remember { mutableStateOf("") }
    val found by remember(method) { if (method == 1) LanDiscovery(ctx).discover() else kotlinx.coroutines.flow.emptyFlow() }.collectAsState(emptyList())
    val busy = ctl.phase in setOf(Phase.CONNECTING, Phase.WAITING_CONSENT, Phase.NEGOTIATING)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("ID", "Wi-Fi", "IP", "QR").forEachIndexed { i, t ->
                FilterChip(method == i, { method = i }, label = { Text(t) })
            }
        }

        if (method != 3 && !busy) {
            FilterChip(selected = withVoice, onClick = { withVoice = !withVoice },
                label = { Text(if (withVoice) "С голосом · только просмотр" else "Добавить голос") })
        }
        Column(Modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (method) {
                0 -> if (BuildConfig.SIGNALING_URL.isEmpty()) {
                    Text("Подключение по ID не настроено. Используйте Wi-Fi, IP или QR в доверенной локальной сети.")
                } else {
                    OutlinedTextField(id, { id = it.filter(Char::isDigit).take(9) }, label = { Text("ID устройства") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth())
                    PassField(pass) { pass = it }
                    Button({ connect(Target.Cloud(id, pass)) }, enabled = !busy && id.length >= 9 && pass.length == 6, modifier = Modifier.fillMaxWidth()) { Text("Подключиться") }
                }
                1 -> {
                    Text("Устройства в доверенной сети Wi-Fi", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    PassField(pass) { pass = it }
                    if (found.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Text("Ищем…")
                    }
                    found.forEach { h -> LanRow(h, enabled = !busy && pass.length == 6) { connect(Target.Lan(h.host, h.port, pass)) } }
                }
                2 -> {
                    Text("Точка доступа / Wi-Fi Direct: введите адрес Host (показан в его приложении)", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(ip, { ip = it.trim() }, label = { Text("192.168.43.1:48620") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    PassField(pass) { pass = it }
                    Button({
                        connect(Target.Lan(ip.substringBefore(':'), ip.substringAfter(':', "48620").toIntOrNull() ?: 48620, pass))
                    }, enabled = !busy && ip.isNotBlank() && pass.length == 6, modifier = Modifier.fillMaxWidth()) { Text("Подключиться") }
                }
                3 -> Button(a.scanQr, enabled = !busy, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text("Сканировать QR-код") }

            }
        }

        if (busy) Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.5.dp)
                Text(ctl.message ?: "", Modifier.weight(1f))
                TextButton(a.cancel) { Text("Отмена") }
            }
        }
    }
}

@Composable
private fun PassField(value: String, onChange: (String) -> Unit) =
    OutlinedTextField(value, { onChange(it.filter(Char::isDigit).take(6)) }, label = { Text("Одноразовый пароль (6 цифр)") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), singleLine = true, modifier = Modifier.fillMaxWidth())

@Composable
private fun LanRow(h: LanHost, enabled: Boolean, onClick: () -> Unit) {
    Card(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(h.name, fontWeight = FontWeight.SemiBold)
            Text("${h.host}:${h.port}", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
        }
    }
}

// ───────────────────────── Host ─────────────────────────

@Composable
private fun HostTab(host: HostUi, a11y: Boolean, a: HomeActions, notifications: Boolean) {
    val ctx = LocalContext.current
    val qr = remember(host.id, host.pass, host.lanAddr, host.streamingWith) {
        if (host.running && host.streamingWith == null && (host.id != null || host.lanAddr != null)) qrBitmap(Invite.build(BuildConfig.SIGNALING_URL, host.id, host.pass, host.lanAddr)) else null
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        host.streamingWith?.let { who ->
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(host.access.label, fontWeight = FontWeight.Bold)
                        Text("Экран видит $who")
                        host.tools?.let { SessionTools(it) }
                        if (host.access.seconds > 0) {
                            androidx.compose.material3.LinearProgressIndicator(progress = { host.access.seconds / 60f }, modifier = Modifier.fillMaxWidth())
                            OutlinedButton(a.revoke) { Text("Оставить только просмотр") }
                        }
                        host.renewal?.let { ticket ->
                            var confirm by remember(ticket) { mutableStateOf(false) }
                            OutlinedButton({ confirm = true }) { Text("Снова разрешить управление") }
                            if (confirm) AlertDialog(
                                onDismissRequest = { confirm = false },
                                title = { Text("Ещё минута управления?") },
                                text = { Text("«$who» сможет снова нажимать и выполнять жесты на всём телефоне до 60 секунд. Не разрешайте доступ по просьбе незнакомого человека.") },
                                confirmButton = { TextButton({
                                    confirm = false
                                    com.remotedroid.host.HostService.renew(ctx, ticket)
                                }) { Text("Разрешить на минуту") } },
                                dismissButton = { TextButton({ confirm = false }) { Text("Оставить просмотр") } }
                            )
                        }
                        Text("${host.stats.rttMs} мс · ${host.stats.fps} fps · ${host.stats.kbps / 1000f} Мбит · ${host.stats.codec} ${host.stats.route}")
                        Button(a.endSession) { Text("Отключить немедленно") }
                    }
                }
            }
        }
        if (host.streamingWith != null) return@LazyColumn
        host.receipt?.let { receipt ->
            item {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Последний сеанс · ${receipt.seconds / 60} мин ${receipt.seconds % 60} с", fontWeight = FontWeight.Bold)
                        Text(receipt.reason)
                        if (BuildConfig.ASSISTED) Text("Принято команд за сеанс · ${receipt.actions}")
                        Text("Одноразовый пароль заменён", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth().animateContentSize(), shape = RoundedCornerShape(24.dp)) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!host.running) {
                        Text(if (BuildConfig.ASSISTED) "Разрешить удалённый доступ к этому телефону" else "Показать экран без управления", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                        Text(if (BuildConfig.ASSISTED) "Сначала вы увидите запрос. Управление на минуту можно разрешить при подключении. Локальный режим предназначен только для доверенного Wi-Fi." else "Собеседник сможет видеть экран только после вашего подтверждения. Удалённые нажатия недоступны. Используйте доверенную сеть Wi-Fi.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(a.startHost, Modifier.fillMaxWidth()) { Text("Начать приём подключений") }
                    } else {
                        if (BuildConfig.SIGNALING_URL.isNotEmpty()) {
                            Text("Ваш ID", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(host.id?.chunked(3)?.joinToString(" ") ?: "подключаемся…", fontSize = 34.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                        }
                        Text("Одноразовый пароль", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(host.pass, fontSize = 28.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
                        host.lanAddr?.let { Text("В локальной сети: $it", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (host.id != null) OutlinedButton({
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("id", host.id ?: ""))
                            }) { Text("Копировать ID") }
                            TextButton(a.stopHost) { Text("Остановить") }
                        }
                    }
                }
            }
        }
        if (BuildConfig.ASSISTED && (!a11y || (host.running && !notifications))) item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Сейчас доступен просмотр", fontWeight = FontWeight.SemiBold)
                    if (!a11y) {
                        Text("Чтобы разрешать жесты, сначала настройте службу Smartdistance.")
                        OutlinedButton(a.openAccessibility) { Text("Настроить управление") }
                    }
                    if (host.running && !notifications) {
                        Text("Для остановки управления из уведомления нужен доступ к уведомлениям сеанса.")
                        OutlinedButton(a.openNotifications) { Text("Настройки уведомлений") }
                    }
                }
            }
        }
        if (qr != null) item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Или отсканируйте QR на втором телефоне", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Image(qr, null, Modifier.size(220.dp).clip(RoundedCornerShape(12.dp)))
                }
            }
        }


    }
}
