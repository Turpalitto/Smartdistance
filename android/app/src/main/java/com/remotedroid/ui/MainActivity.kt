package com.remotedroid.ui

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.Alignment
import androidx.compose.material3.Checkbox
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
import com.remotedroid.host.RemoteControlService

class MainActivity : ComponentActivity() {
    private val vm: ControllerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleLink(intent)
        setContent { RemoteDroidTheme { Surface(Modifier.fillMaxSize()) { Root() } } }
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
        val a11y by RemoteControlService.enabled.collectAsState()
        var scanning by remember { mutableStateOf(false) }

        val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { HostService.start(this) }
        val camPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { scanning = it }
        var ticket by rememberSaveable { mutableStateOf<String?>(null) }
        var grant by rememberSaveable { mutableStateOf(false) }
        val projection = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val data = r.data
            val original = ticket
            ticket = null
            if (original != null && original == HostService.ui.value.ticket) {
                if (r.resultCode == RESULT_OK && data != null) HostService.accept(this, data, original, grant)
                else HostService.reject(this, original)
            }
        }

        val actions = remember {
            HomeActions(
                connect = vm::connect,
                cancel = { vm.disconnect() },
                scanQr = { camPerm.launch(Manifest.permission.CAMERA) },
                startHost = {
                    if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS) else HostService.start(this)
                },
                stopHost = { HostService.stop(this) },
                openAccessibility = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                revoke = { HostService.revoke(this) },
                endSession = { HostService.endSession(this) },
            )
        }

        val live = ctl.phase == Phase.LIVE
        Crossfade(targetState = when { scanning -> 2; live -> 1; else -> 0 }, label = "root") { s ->
            when (s) {
                1 -> RemoteScreen(vm, onExit = {})
                2 -> QrScanner(onResult = { text ->
                    scanning = false
                    Invite.parse(Uri.parse(text))?.let(vm::connect)
                })
                else -> HomeScreen(ctl, host, a11y, actions)
            }
        }

        // Согласие владельца Host: без него экран не отдаётся никогда
        host.requestFrom?.let { who ->
            val request = host.ticket ?: return@let
            var assist by remember(request) { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { HostService.reject(this, request) },
                title = { Text("Показать экран?") },
                text = {
                    Column {
                        Text("«$who» увидит содержимое экрана, включая уведомления. Имя указал собеседник. Подтверждайте только знакомые запросы.")
                        if (a11y) {
                            Row(Modifier.toggleable(assist) { assist = it }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = assist, onCheckedChange = null)
                                Text("Временное управление")
                            }
                            Text("Разрешить до 5 жестов или команд навигации за 60 секунд по всему телефону. Затем останется просмотр.")
                        }
                        Text("Автообмен буфером выключен.")
                    }
                },
                confirmButton = {
                    TextButton({
                        if (ticket != null) return@TextButton
                        ticket = request
                        grant = assist && a11y
                        val manager = getSystemService(MediaProjectionManager::class.java)
                        val capture = if (grant && Build.VERSION.SDK_INT >= 34) {
                            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                        } else manager.createScreenCaptureIntent()
                        projection.launch(capture)
                    }, enabled = ticket == null) { Text(if (assist && a11y) "Дать управление" else "Только просмотр") }
                },
                dismissButton = { TextButton({ HostService.reject(this, request) }) { Text("Отклонить") } },
            )
        }
    }
}
