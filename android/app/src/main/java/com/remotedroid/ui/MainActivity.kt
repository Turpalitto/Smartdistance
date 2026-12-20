package com.remotedroid.ui

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.unit.dp
import android.content.pm.PackageManager
import com.remotedroid.BuildConfig
import android.Manifest
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.media.projection.MediaProjectionConfig
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import com.remotedroid.controller.ControllerViewModel
import com.remotedroid.controller.Phase
import com.remotedroid.controller.RemoteScreen
import com.remotedroid.core.Invite
import com.remotedroid.host.HostService
import com.remotedroid.host.Control

class MainActivity : ComponentActivity() {
    private val vm: ControllerViewModel by viewModels()
    private fun allowed(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private var resumed by mutableStateOf(0)
    override fun onResume() {
        super.onResume()
        resumed++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleLink(intent)
        setContent { RemoteDroidTheme { Surface(Modifier.fillMaxSize()) { Root() } } }
    }

    override fun onStop() {
        vm.ui.value.tools?.microphone(false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLink(intent)
    }

    /** remotedroid://c?... — из QR или ссылки-приглашения. */
    private fun handleLink(i: Intent?) {
        if (HostService.ui.value.running) return
        i?.data?.let { uri ->
            i.data = null
            Invite.parse(uri)?.let(vm::connect)
        }
    }

    @Composable
    private fun Root() {
        val ctl by vm.ui.collectAsState()
        val host by HostService.ui.collectAsState()
        val a11y by Control.enabled.collectAsState()
        var scanning by remember { mutableStateOf(false) }

        var scannerError by remember { mutableStateOf<String?>(null) }
        scannerError?.let { message ->
            AlertDialog(onDismissRequest = { scannerError = null },
                title = { Text("Не удалось подключиться") }, text = { Text(message) },
                confirmButton = { TextButton({ scannerError = null }) { Text("Закрыть") } })
        }
        val preferences = remember { getSharedPreferences("permission_choices", MODE_PRIVATE) }
        val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { HostService.start(this) }
        val camPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            scanning = allowed
            if (!allowed) scannerError = "Для сканирования нужна камера. Можно подключиться по Wi-Fi или IP."
        }
        var ticket by rememberSaveable { mutableStateOf<String?>(null) }
        var grant by rememberSaveable { mutableStateOf(false) }
        var voiceTicket by rememberSaveable { mutableStateOf<String?>(null) }
        var target by remember { mutableStateOf<com.remotedroid.controller.Target?>(null) }
        val callerMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            val selected = target
            target = null
            if (selected != null && !HostService.ui.value.running) vm.connect(selected, allowed)
        }
        val projection = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val data = r.data
            val original = ticket
            ticket = null
            if (original != null && original == HostService.ui.value.ticket) {
                if (r.resultCode == RESULT_OK && data != null) HostService.accept(this, data, original, grant, voiceTicket == original)
                else HostService.reject(this, original)
            }
        }

        fun requestScreen(request: String, control: Boolean, voice: Boolean) {
            if (ticket != null || request != HostService.ui.value.ticket) return
            if (control && (!BuildConfig.ASSISTED || !Control.enabled.value || !HostService.canShowControls(this))) return
            ticket = request
            grant = control
            voiceTicket = request.takeIf { voice && !control && allowed(Manifest.permission.RECORD_AUDIO) }
            val manager = getSystemService(MediaProjectionManager::class.java)
            val capture = if (grant && Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else manager.createScreenCaptureIntent()
            projection.launch(capture)
        }

        var consentFor by rememberSaveable { mutableStateOf<String?>(null) }
        val hostMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val request = consentFor
            consentFor = null
            if (granted && request != null) requestScreen(request, false, true)
        }

        var disclosure by remember { mutableStateOf(false) }
        if (disclosure && !a11y && host.streamingWith == null) AlertDialog(
            onDismissRequest = { disclosure = false },
            title = { Text("Как работает управление") },
            text = { Text("Служба специальных возможностей Smartdistance выполняет касания, свайпы, масштабирование и команды навигации по всему телефону от подключённого помощника. Она не читает текст окон. Показ экрана отдельно передаёт изображение помощнику, включая видимые личные данные. Не открывайте пароли, банковские приложения и коды подтверждения. Без службы доступен просмотр. Разрешение на жесты выдаётся отдельно в каждом сеансе.") },
            confirmButton = { TextButton({
                disclosure = false
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }) { Text("Согласен, открыть настройки") } },
            dismissButton = { TextButton({ disclosure = false }) { Text("Только просмотр") } },
        )

        val actions = remember {
            HomeActions(
                connect = { selected, voice ->
                    if (!voice || allowed(Manifest.permission.RECORD_AUDIO)) vm.connect(selected, voice)
                    else if (target == null) {
                        target = selected
                        callerMic.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                cancel = { vm.disconnect() },
                scanQr = { if (allowed(Manifest.permission.CAMERA)) scanning = true else camPerm.launch(Manifest.permission.CAMERA) },
                startHost = {
                    if (Build.VERSION.SDK_INT >= 33 && !allowed(Manifest.permission.POST_NOTIFICATIONS) &&
                        !preferences.getBoolean("asked_notifications", false)) {
                        preferences.edit().putBoolean("asked_notifications", true).apply()
                        notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else HostService.start(this)
                },
                stopHost = { HostService.stop(this) },
                openNotifications = {
                    startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                },
                openAccessibility = { if (com.remotedroid.BuildConfig.ASSISTED) disclosure = true },
                revoke = { HostService.revoke(this) },
                endSession = { HostService.endSession(this) },
            )
        }

        val live = ctl.phase == Phase.LIVE
        Crossfade(targetState = when { scanning -> 2; live -> 1; else -> 0 }, label = "root") { s ->
            when (s) {
                1 -> RemoteScreen(vm, onExit = {})
                2 -> Box(Modifier.fillMaxSize()) {
                    BackHandler(enabled = scanning) { scanning = false }
                    QrScanner(onResult = { text ->
                        if (scanning) {
                            scanning = false
                            val invite = runCatching { Invite.parse(Uri.parse(text)) }.getOrNull()
                            if (invite != null) vm.connect(invite)
                            else scannerError = if (text.isBlank()) "Камера недоступна. Выберите Wi-Fi или IP."
                                else "Это не приглашение Smartdistance. На втором телефоне откройте «Получить помощь» и создайте приглашение."
                        }
                    })
                    Surface(Modifier.align(Alignment.BottomCenter).systemBarsPadding().padding(16.dp),
                        shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
                        color = Ink, contentColor = androidx.compose.ui.graphics.Color.White) {
                        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("Наведите камеру на QR-код Smartdistance")
                            Button({ scanning = false }, Modifier.fillMaxWidth()) { Text("Закрыть сканер") }
                        }
                    }
                }
                else -> HomeScreen(ctl, host, a11y, actions, remember(host.running, resumed) {
                    host.running && HostService.canShowControls(this)
                })
            }
        }

        // Согласие владельца Host: без него экран не отдаётся никогда
        host.requestFrom?.let { who ->
            val request = host.ticket ?: return@let
            val canControl = remember(request, a11y, resumed) {
                BuildConfig.ASSISTED && a11y && HostService.canShowControls(this)
            }
            val ready = ticket == null && consentFor == null
            AlertDialog(
                onDismissRequest = { HostService.reject(this, request) },
                title = { Text("Запрос от «$who»") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Помощник увидит экран и уведомления. Имя указал собеседник. Подтверждайте только знакомые запросы.")
                        if (canControl) {
                            Text("Управление разрешает касания, свайпы, масштабирование и навигацию по всему телефону. Через минуту останется просмотр. Голос и файлы при управлении отключены.")
                            OutlinedButton({ requestScreen(request, true, false) }, enabled = ready,
                                modifier = Modifier.fillMaxWidth()) { Text("Управление на 1 минуту") }
                        } else if (BuildConfig.ASSISTED) {
                            Text(if (!a11y) "Для управления сначала настройте службу в разделе «Получить помощь»."
                                 else "Для управления нужны уведомления сеанса с кнопкой отключения.")
                        }
                        Button({ requestScreen(request, false, false) }, enabled = ready,
                            modifier = Modifier.fillMaxWidth()) { Text("Только просмотр") }
                        if (host.voiceRequested) {
                            OutlinedButton({
                                if (allowed(Manifest.permission.RECORD_AUDIO)) requestScreen(request, false, true)
                                else {
                                    consentFor = request
                                    hostMic.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }, enabled = ready, modifier = Modifier.fillMaxWidth()) { Text("Просмотр с голосом") }
                            Text("Микрофон включается вручную в сеансе.")
                        }
                    }
                },
                confirmButton = { TextButton({ HostService.reject(this, request) }) { Text("Отклонить") } },
            )
        }
    }
}
