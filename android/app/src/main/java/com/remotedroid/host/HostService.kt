package com.remotedroid.host

import android.app.Notification
import android.os.SystemClock
import android.os.PowerManager
import android.os.BatteryManager
import com.remotedroid.core.DeviceQuality
import com.remotedroid.core.Access
import com.remotedroid.core.localIpv4
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.net.nsd.NsdManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.remotedroid.BuildConfig
import com.remotedroid.R
import com.remotedroid.core.DisplayInfo
import com.remotedroid.core.Hello
import com.remotedroid.core.LanDiscovery
import com.remotedroid.core.LanServer
import com.remotedroid.core.LinkStats
import com.remotedroid.core.Msg
import com.remotedroid.core.Ping
import com.remotedroid.core.Pong
import com.remotedroid.core.Quality
import com.remotedroid.core.Rtc
import com.remotedroid.core.RtcPeer
import com.remotedroid.core.Sig
import com.remotedroid.core.Signaling
import com.remotedroid.core.WsSignaling
import com.remotedroid.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import com.remotedroid.core.BulkPhase
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.PeerConnection
import com.remotedroid.core.captureDimensions
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.security.SecureRandom

data class Receipt(val seconds: Long, val actions: Int, val reason: String, val endedAt: Long)

data class HostUi(
    val tools: com.remotedroid.core.Collaboration? = null,
    val voiceRequested: Boolean = false,
    val history: List<Receipt> = emptyList(),
    val running: Boolean = false,
    val id: String? = null,
    val pass: String = "",
    val lanAddr: String? = null,
    val ticket: String? = null,
    val access: Access = Access(),
    val renewal: String? = null,
    val requestFrom: String? = null,
    val streamingWith: String? = null,
    val stats: LinkStats = LinkStats(),
    val notice: String? = null,
    val videoLimit: String? = null,
)

/**
 * Сердце Host-режима. Живёт как foreground-service:
 *  1) «слушает» подключения (облако по ID + LAN-сервер + NSD) — тип FGS specialUse, без захвата экрана;
 *  2) когда владелец нажал «Разрешить» и выдал MediaProjection — переключается на тип mediaProjection,
 *     начинает захват и отвечает WebRTC-answer'ом;
 *  3) по окончании сессии возвращается в режим прослушивания и меняет пароль.
 */
class HostService : Service() {

    companion object {
        const val ACTION_START = "rd.start"
        const val ACTION_STOP = "rd.stop"
        const val ACTION_ACCEPT = "rd.accept"
        const val ACTION_REJECT = "rd.reject"
        const val ACTION_REVOKE = "rd.revoke"
        private const val ACTION_RENEW = "rd.renew"
        fun renew(c: Context, ticket: String) = c.startService(
            Intent(c, HostService::class.java).setAction(ACTION_RENEW).putExtra("renewal", ticket))
        const val ACTION_END = "rd.end"
        const val EXTRA_PROJECTION = "projection"
        private const val CH = "rd_session"
        fun canShowControls(context: Context): Boolean {
            val nm = context.getSystemService(NotificationManager::class.java)
            return nm.areNotificationsEnabled() &&
                (nm.getNotificationChannel(CH)?.importance ?: 0) > NotificationManager.IMPORTANCE_NONE
        }
        private const val NID = 41

        val ui = MutableStateFlow(HostUi())

        fun clearHistory() = ui.update { it.copy(history = emptyList()) }

        fun start(c: Context) = ContextCompat.startForegroundService(c, Intent(c, HostService::class.java).setAction(ACTION_START))
        fun stop(c: Context) = c.startService(Intent(c, HostService::class.java).setAction(ACTION_STOP))
        fun reject(c: Context, ticket: String?) = c.startService(Intent(c, HostService::class.java).setAction(ACTION_REJECT).putExtra("ticket", ticket))
        fun revoke(c: Context) = c.startService(Intent(c, HostService::class.java).setAction(ACTION_REVOKE))
        fun endSession(c: Context) = c.startService(Intent(c, HostService::class.java).setAction(ACTION_END))
        fun accept(c: Context, projection: Intent, ticket: String, assist: Boolean, voice: Boolean) = c.startService(
            Intent(c, HostService::class.java).setAction(ACTION_ACCEPT).putExtra(EXTRA_PROJECTION, projection).putExtra("ticket", ticket).putExtra("assist", assist).putExtra("voice", voice)
        )
    }

    private data class Pending(val via: Signaling, val from: String, val name: String, val voice: Boolean, val ticket: String = java.util.UUID.randomUUID().toString())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var cloud: WsSignaling? = null
    private var lan: LanServer? = null
    private var discovery: LanDiscovery? = null
    private var nsdReg: NsdManager.RegistrationListener? = null

    private var pass = newPass()
    private val failedTries = HashMap<String, Int>()
    private var pending: Pending? = null

    private var peer: RtcPeer? = null
    private var via: Signaling? = null
    private var remoteId: String? = null
    private var peerName = ""
    private var capturer: ProjectionCapture? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var budget: ActionBudget? = null
    private var priorActions = 0
    private var inputRevoked = false
    private var startedAt = 0L
    private var session: Pending? = null
    private var timer: Job? = null
    private var watchJob: Job? = null
    private var dropJob: Job? = null
    private var capW = 0
    private var capH = 0
    private var region: Pair<Int, Int>? = null
    private var deviceQuality = DeviceQuality()
    private var requestedQuality = Quality(12000, 60, 1f)
    private var appliedQuality: Quality? = null
    private var captureScale = 1f
    private var resizeJob: Job? = null

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startListening()
            ACTION_ACCEPT -> {
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_PROJECTION)
                if (pending != null && pending?.ticket == intent.getStringExtra("ticket")) {
                    if (data != null) runCatching { startSession(data, BuildConfig.ASSISTED && intent.getBooleanExtra("assist", false), intent.getBooleanExtra("voice", false)) }
                        .onFailure { endSession("Не удалось начать показ экрана") }
                    else rejectPending()
                }
            }
            ACTION_REJECT -> if (pending?.ticket == intent.getStringExtra("ticket")) rejectPending()
            "com.remotedroid.MUTE" -> ui.value.tools?.microphone(false)
            ACTION_REVOKE -> revokeInput()
            ACTION_RENEW -> {
                val current = budget
                if (current != null && !inputRevoked && session != null && controlAvailable() &&
                    current.consumeRenewal(intent.getStringExtra("renewal"))) {
                    priorActions += current.used
                    budget = newBudget(true)
                    publishAccess(true)
                }
            }
            ACTION_END -> endSession("Отключено владельцем")
            ACTION_STOP -> shutdown()
        }
        return START_NOT_STICKY // после убийства процесса сессия не должна оживать без ведома владельца
    }

    // ───────── прослушивание ─────────

    private fun startListening() {
        if (ui.value.running) return
        foreground(listening = true)

        if (BuildConfig.DEBUG) {
            runCatching {
                val server = LanServer().also { it.start() }
                lan = server
                scope.launch { server.inbox.collect { onInbound(server, it) } }
                discovery = LanDiscovery(this).also { nsdReg = it.advertise(LanServer.DEFAULT_PORT) }
            }
        }

        if (BuildConfig.SIGNALING_URL.isNotBlank()) {
            val ws = WsSignaling(BuildConfig.SIGNALING_URL).also { cloud = it }
            scope.launch { ws.inbox.collect { onInbound(ws, it) } }
            ws.open()
        }

        ui.value = HostUi(history = ui.value.history, running = true, pass = pass, lanAddr = lan?.let { localIpv4() }?.let { "$it:${LanServer.DEFAULT_PORT}" })

        // ротация пароля каждые 10 минут, пока нет активной сессии
        scope.launch {
            while (isActive) {
                delay(10 * 60_000L)
                if (peer == null && pending == null) { failedTries.clear(); pass = newPass(); ui.update { it.copy(pass = pass) } }
            }
        }
    }

    private fun onInbound(from: Signaling, s: Sig) {
        when (s.type) {
            "open" -> if (from === cloud) from.send(Sig("register", id = ui.value.id))
            "registered" -> if (from === cloud) ui.update { it.copy(id = s.id) }
            "error" -> if (from === cloud && s.reason == "network") {
                ui.update { it.copy(id = null) }
                if (pending?.via === cloud) rejectPending()
                if (via === cloud) endSession("Связь с сервером потеряна")
            }
            "connect" -> onConnect(from, s)
            "offer", "ice" -> if (s.from == remoteId && from === via) peer?.onSignal(s)
            "bye" -> {
                if (from === pending?.via && s.from == pending?.from) rejectPending()
                if (from === via && s.from == remoteId) endSession("Контроллер отключился")
            }
        }
    }

    private fun onConnect(from: Signaling, s: Sig) {
        val sender = s.from ?: return
        if (peer != null || pending != null) { from.send(Sig("error", to = sender, reason = "busy")); return }
        if (failedTries.values.sum() >= 12) {
            from.send(Sig("error", to = sender, reason = "rate_limited"))
            return
        }
        val tries = failedTries[sender] ?: 0
        if (tries >= 5) { from.send(Sig("error", to = sender, reason = "rate_limited")); return }
        if (s.pass != pass) {
            failedTries[sender] = tries + 1
            from.send(Sig("error", to = sender, reason = "bad_pass"))
            return
        }
        failedTries.remove(sender)
        val name = s.name?.filter { it.isLetterOrDigit() || it in " .-_" }?.take(40)?.takeIf { it.isNotBlank() } ?: "Неизвестное устройство"
        val request = Pending(from, sender, name, s.voice)
        pending = request
        scope.launch { delay(45_000); if (pending === request) rejectPending() }
        ui.update { it.copy(requestFrom = name, ticket = request.ticket, voiceRequested = s.voice) }
        showRequestNotification(name)
    }

    private fun rejectPending() {
        pending?.let { it.via.send(Sig("rejected", to = it.from)) }
        pending = null
        ui.update { it.copy(ticket = null, requestFrom = null) }
        getSystemService(NotificationManager::class.java).cancel(NID + 1)
    }

    // ───────── сессия ─────────

    private fun startSession(projection: Intent, assist: Boolean, consent: Boolean) {
        val p = pending ?: return
        val voice = p.voice && consent && !assist &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
        inputRevoked = false
        priorActions = 0
        session = p
        startedAt = SystemClock.elapsedRealtime()
        pending = null
        getSystemService(NotificationManager::class.java).cancel(NID + 1)
        foreground(listening = false, microphone = voice) // теперь можно тип mediaProjection

        via = p.via; remoteId = p.from; peerName = p.name
        val factory = Rtc.factory(this)
        val rtc = RtcPeer(this, p.via, p.from, isHost = true, lanOnly = p.via is LanServer, listener = hostListener(p, assist), voice = voice)
        peer = rtc

        // захват экрана
        region = null
        deviceQuality = DeviceQuality()
        requestedQuality = Quality(12000, 60, 1f)
        appliedQuality = null
        sampleDeviceQuality()
        captureScale = deviceQuality.limit(requestedQuality).scale
        val (w, h) = captureSize(); capW = w; capH = h
        val th = SurfaceTextureHelper.create("ScreenCapture", Rtc.eglBase.eglBaseContext).also { helper = it }
        val src = factory.createVideoSource(true).also { source = it }
        val cap = ProjectionCapture(this, th, src.capturerObserver, object : MediaProjection.Callback() {
            override fun onCapturedContentResize(width: Int, height: Int) {
                if (session !== p || width <= 0 || height <= 0) return
                region = width to height
                resizeCapture(rtc)
            }
            override fun onStop() { scope.launch { if (session === p) endSession("Захват экрана остановлен") } }
        }).also { capturer = it }
        cap.start(projection, w, h)
        val t = factory.createVideoTrack("screen0", src).also { track = it }
        rtc.addVideoTrack(t)
        applyVideoQuality(rtc, p)

        p.via.send(Sig("accepted", to = p.from, voice = voice, av1 = Rtc.av1Encoder, hevc = Rtc.hevcEncoder))
        ui.update { it.copy(ticket = null, requestFrom = null, streamingWith = p.name, notice = null) }
        updateNotification()

        // следим за поворотом экрана
        watchJob = scope.launch {
            val started = SystemClock.elapsedRealtime()
            while (isActive) {
                delay(800)
                if (getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) {
                    endSession("Устройство заблокировано")
                    break
                }
                if (budget == null && SystemClock.elapsedRealtime() - started > 25_000) {
                    endSession("Канал управления не открылся")
                    break
                }
                sampleDeviceQuality()
                applyVideoQuality(rtc, p)
                if (region == null) resizeCapture(rtc)
            }
        }
    }

    private fun controlAvailable(): Boolean {
        return BuildConfig.ASSISTED && Control.injector != null && canShowControls(this) &&
            !getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked
    }

    private fun newBudget(allow: Boolean) = ActionBudget(
        allow, if (allow) java.util.UUID.randomUUID().toString() else "", SystemClock::elapsedRealtime)

    private fun publishAccess(force: Boolean = false) {
        val access = budget?.status() ?: Access()
        val ticket = budget?.renewalTicket()
        if (!force && ui.value.access == access && ui.value.renewal == ticket) return
        if (access.seconds == 0) Control.injector?.cancel()
        ui.update { it.copy(access = access, renewal = ticket) }
        peer?.send(access)
        if (force || access.seconds == 0) updateNotification()
    }

    private fun revokeInput() {
        inputRevoked = true
        budget?.revoke()
        publishAccess()
    }

    private fun hostListener(owner: Pending, assist: Boolean) = object : RtcPeer.Listener {
        override fun onConnection(state: PeerConnection.PeerConnectionState) {
            scope.launch {
                if (session !== owner) return@launch
                when (state) {
                    PeerConnection.PeerConnectionState.CONNECTED -> dropJob?.cancel()
                    PeerConnection.PeerConnectionState.DISCONNECTED,
                    PeerConnection.PeerConnectionState.FAILED -> {
                        if (dropJob?.isActive == true) return@launch
                        ui.value.tools?.microphone(false)
                        revokeInput()
                        dropJob?.cancel()
                        dropJob = scope.launch { delay(12_000); if (session === owner) endSession("Связь потеряна") }
                    }
                    PeerConnection.PeerConnectionState.CLOSED -> endSession("Соединение закрыто")
                    else -> Unit
                }
            }
        }

        override fun onChannelOpen() {
            scope.launch {
                if (session !== owner || budget != null) return@launch
                val rtc = peer ?: return@launch
                budget = newBudget(assist && !inputRevoked && controlAvailable())
                val caps = mutableListOf("access-v1")
                if (!assist) {
                    caps.add("share-v1")
                    caps.add("bulk-v2")
                    caps.add("resume-v1")
                    if (com.remotedroid.core.canExtendFiles()) caps.add("files-32")
                    val tools = rtc.collaboration(video = { show ->
                        session === owner && track?.setEnabled(show) == true
                    }) { updateNotification() }
                    ui.update { it.copy(tools = tools) }
                    tools.scope.launch {
                        tools.bulk?.state?.map { it.phase }?.distinctUntilChanged()?.collect {
                            if (session === owner) updateNotification()
                        }
                    }

                }
                rtc.send(Hello(Build.MODEL, Build.VERSION.SDK_INT, capW, capH, rotation(), caps))
                publishAccess(true)
                timer = scope.launch {
                    while (assist && !inputRevoked && session === owner) {
                        delay(250)
                        if (session !== owner) break
                        if (!controlAvailable()) revokeInput() else publishAccess()
                    }
                }
                appliedQuality = null
                applyVideoQuality(rtc, owner)
                rtc.startStats { st -> scope.launch {
                    if (session === owner) {
                        ui.update { it.copy(stats = st) }
                        st.encodeMs?.let { rtc.send(com.remotedroid.core.EncoderTiming(it, st.sendQueueMs), fast = true) }
                    }
                } }
            }
        }

        override fun onMessage(msg: Msg) {
            scope.launch {
                if (session !== owner) return@launch
                val rtc = peer ?: return@launch
                when (msg) {
                    is com.remotedroid.core.Share -> if (msg.op == "ready" && msg.id == "v1")
                        ui.value.tools?.enable(
                            msg.n == 32 && com.remotedroid.core.canExtendFiles(),
                            msg.data == "bulk-v2" || msg.data == "resume-v1",
                            msg.data == "resume-v1"
                        ) else ui.value.tools?.receive(msg)
                    is Quality -> if (msg.kbps in 300..12000 && msg.fps in 10..60 && msg.scale in 1f..3f) {
                        requestedQuality = msg
                        applyVideoQuality(rtc, owner)
                    }
                    is Ping -> rtc.send(Pong(msg.ts))
                    else -> {
                        if (getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked) {
                            endSession("Устройство заблокировано")
                            return@launch
                        }
                        if (inputRevoked || !assist) return@launch
                        if (!controlAvailable()) { revokeInput(); return@launch }
                        val injector = Control.injector ?: return@launch
                        if (budget?.admit(msg) == true) injector.handle(msg)
                        publishAccess()
                    }
                }
            }
        }

        override fun onVideo(track: VideoTrack) = Unit
    }

    private fun endSession(reason: String) {
        if (session == null) return
        session = null
        timer?.cancel()
        val used = priorActions + (budget?.used ?: 0)
        budget = null
        Control.injector?.cancel()
        dropJob?.cancel(); watchJob?.cancel()
        remoteId?.let { via?.send(Sig("bye", to = it)) }
        ui.value.tools?.close()
        peer?.close(); peer = null
        resizeJob?.cancel(); resizeJob = null
        capturer?.close(); capturer = null
        track?.dispose(); track = null
        source?.dispose(); source = null
        helper?.dispose(); helper = null
        via = null; remoteId = null
        failedTries.clear()
        pass = newPass() // одноразовый пароль сгорает после сессии
        val duration = (SystemClock.elapsedRealtime() - startedAt) / 1000
        ui.update {
            it.copy(tools = null, streamingWith = null, access = Access(), renewal = null, ticket = null, requestFrom = null,
                pass = pass, stats = LinkStats(), videoLimit = null, notice = reason,
                history = listOf(Receipt(duration, used, reason, System.currentTimeMillis())) + it.history.take(19))
        }
        if (ui.value.running) foreground(listening = true)
    }

    private fun shutdown() {
        endSession("Остановлено владельцем")
        rejectPending()
        cloud?.close(); cloud = null
        lan?.close(); lan = null
        nsdReg?.let { discovery?.stopAdvertise(it) }
        scope.cancel()
        ui.value = HostUi(history = ui.value.history, notice = "Приём подключений выключен")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (ui.value.running) shutdown()
        super.onDestroy()
    }

    // ───────── уведомления ─────────

    private fun foreground(listening: Boolean, microphone: Boolean = false) {
        ensureChannel()
        val type = when {
            Build.VERSION.SDK_INT < 29 -> 0
            listening -> if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                (if (Build.VERSION.SDK_INT >= 30 && microphone) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
        }
        ServiceCompat.startForeground(this, NID, buildNotification(listening), type)
    }

    private fun updateNotification() =
        getSystemService(NotificationManager::class.java).notify(NID, buildNotification(false))

    private fun buildNotification(listening: Boolean): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, HostService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val mute = PendingIntent.getService(this, 3,
            Intent(this, HostService::class.java).setAction("com.remotedroid.MUTE"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val tools = ui.value.tools
        val message = buildList {
            if (tools?.mic == true) add("Микрофон включён")
            if (tools?.transfer?.stage == com.remotedroid.core.Stage.REQUEST ||
                tools?.bulk?.state?.value?.phase == BulkPhase.ASK) add("Откройте запрос обмена")
            if (tools?.bulk?.state?.value?.phase in listOf(BulkPhase.SEND, BulkPhase.RECEIVE))
                add("Передача файла")
            if (isEmpty()) add("Сессия с «$peerName»")
        }.joinToString(" · ")
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(if (listening) "Smartdistance ожидает подключений" else if (ui.value.access.seconds > 0) "Удалённое управление" else if (ui.value.tools?.paused == true) "Передача видео на паузе" else "Идёт показ экрана")
            .setContentText(if (listening) "Пароль и ID — в приложении" else message)
            .apply { if (tools?.mic == true) addAction(0, "Выключить микрофон", mute) }
            .apply {
                if (ui.value.access.seconds > 0) {
                    val revoke = PendingIntent.getService(this@HostService, 4,
                        Intent(this@HostService, HostService::class.java).setAction(ACTION_REVOKE),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    addAction(0, "Запретить жесты", revoke)
                    setWhen(System.currentTimeMillis() + ui.value.access.seconds * 1000L)
                    setUsesChronometer(true)
                    setChronometerCountDown(true)
                }
            }
            .setOngoing(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.notif_stop), stop) // всегда есть мгновенная кнопка «Отключить»
            .build()
    }

    private fun showRequestNotification(name: String) {
        ensureChannel()
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Запрос на показ экрана")
            .setContentText("«$name» хочет видеть экран")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NID + 1, n)
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null)
            nm.createNotificationChannel(NotificationChannel(CH, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_HIGH))
    }

    // ───────── утилиты ─────────

    private fun newPass(): String = "%06d".format(java.util.Locale.ROOT, SecureRandom().nextInt(1_000_000))

    @Suppress("DEPRECATION")
    private fun rotation(): Int = getSystemService(WindowManager::class.java).defaultDisplay.rotation


    private fun sampleDeviceQuality(): Boolean {
        val power = getSystemService(PowerManager::class.java)
        val thermal = if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else null
        val battery = getSystemService(BatteryManager::class.java)
        val charge = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val conserve = power.isPowerSaveMode || (!battery.isCharging && charge in 0..15)
        val changed = deviceQuality.sample(thermal, conserve)
        if (changed) ui.update { it.copy(videoLimit = deviceQuality.description) }
        return changed
    }

    private fun applyVideoQuality(rtc: RtcPeer, owner: Pending) {
        val effective = deviceQuality.limit(requestedQuality)
        if (appliedQuality == effective) return
        if (runCatching { rtc.applyQuality(effective.copy(scale = 1f)) }.getOrDefault(false)) appliedQuality = effective
        if (captureScale == effective.scale) return
        captureScale = effective.scale
        if (resizeJob?.isActive != true) resizeJob = scope.launch {
            delay(250)
            if (session === owner) resizeCapture(rtc)
        }
    }

    @Suppress("DEPRECATION")
    /** Размер захвата: длинная сторона ≤ 1920, чётные значения. Масштаб применяется на виртуальном дисплее. */
    private fun captureSize(): Pair<Int, Int> {
        region?.let { return captureDimensions(it.first, it.second, captureScale) }
        val dm = DisplayMetrics()
        getSystemService(WindowManager::class.java).defaultDisplay.getRealMetrics(dm)
        return captureDimensions(dm.widthPixels, dm.heightPixels, captureScale)
    }

    private fun resizeCapture(rtc: RtcPeer) {
        val cap = capturer ?: return
        try {
            val (nw, nh) = captureSize()
            if (nw == capW && nh == capH) return
            cap.resize(nw, nh)
            capW = nw
            capH = nh
            rtc.send(DisplayInfo(nw, nh, rotation()))
        } catch (_: Exception) {
            endSession("Не удалось изменить размер показа")
        }
    }
}
