package com.remotedroid.controller

import android.app.Activity
import android.view.SurfaceHolder
import com.remotedroid.core.FrameCadence
import com.remotedroid.core.Cadence
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import com.remotedroid.core.Profile
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.remotedroid.core.GlobalAction
import com.remotedroid.core.Rtc
import com.remotedroid.core.TouchAction
import kotlinx.coroutines.launch
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/** Полноэкранная сессия: видео Host + прозрачный слой жестов + плавающая панель. */
@Composable
fun RemoteScreen(vm: ControllerViewModel, onExit: () -> Unit) {
    val ui by vm.ui.collectAsState()
    val track by vm.video.collectAsState()
    val ctx = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    var qualityOpen by remember { mutableStateOf(false) }
    var barOpen by remember { mutableStateOf(true) }
    val ripple = remember { Animatable(1f) }
    var ripplePos by remember { mutableStateOf(Offset.Zero) }

    // иммерсивный режим на время сессии
    DisposableEffect(Unit) {
        val w = (ctx as Activity).window
        val c = WindowInsetsControllerCompat(w, w.decorView)
        WindowCompat.setDecorFitsSystemWindows(w, false)
        c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        c.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { c.show(WindowInsetsCompat.Type.systemBars()); WindowCompat.setDecorFitsSystemWindows(w, true) }
    }

    val renderer = remember {
        SurfaceViewRenderer(ctx).apply {
            init(Rtc.eglBase.eglBaseContext, null)
            setEnableHardwareScaler(true)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        }
    }
    val meter = remember(track) { FrameCadence(System.nanoTime()) }
    var cadence by remember(track) { mutableStateOf<Cadence?>(null) }
    LaunchedEffect(meter) {
        while (track != null) {
            kotlinx.coroutines.delay(1000)
            cadence = meter.sample(System.nanoTime())
        }
    }
    DisposableEffect(track, renderer) {
        val sink = org.webrtc.VideoSink { frame ->
            meter.frame(frame.timestampNs, System.nanoTime())
            renderer.onFrame(frame)
        }
        track?.addSink(sink)
        onDispose { track?.removeSink(sink) }
    }
    val target = if (track != null && !ui.reconnecting && cadence?.fps != 0.0) ui.profile.fps else 0
    DisposableEffect(renderer, target) {
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (android.os.Build.VERSION.SDK_INT >= 30 && holder.surface.isValid) {
                    runCatching { holder.surface.setFrameRate(target.toFloat(), android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) }
                }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        }
        renderer.holder.addCallback(callback)
        callback.surfaceCreated(renderer.holder)
        onDispose { renderer.holder.removeCallback(callback) }
    }
    DisposableEffect(renderer) { onDispose { renderer.release() } }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val bw = constraints.maxWidth.toFloat()
            val bh = constraints.maxHeight.toFloat()
            val aspect = if (ui.remoteH > 0) ui.remoteW.toFloat() / ui.remoteH else 9f / 19.5f
            val (vw, vh) = if (bw / bh > aspect) (bh * aspect) to bh else bw to (bw / aspect)
            val density = LocalDensity.current

            Box(
                Modifier
                    .align(Alignment.Center)
                    .size(with(density) { vw.toDp() }, with(density) { vh.toDp() })
            ) {
                AndroidView(factory = { renderer }, modifier = Modifier.fillMaxSize())

                // слой жестов: нормализованные координаты → Host
                Box(
                    Modifier.fillMaxSize().pointerInput(vm, ui.access.grant, ui.access.seconds > 0) {
                        if (ui.access.seconds == 0) return@pointerInput
                        awaitEachGesture {
                            val first = awaitFirstDown(requireUnconsumed = false)
                            val w = size.width.toFloat(); val h = size.height.toFloat()
                            fun nx(o: Offset) = (o.x / w).coerceIn(0f, 1f)
                            fun ny(o: Offset) = (o.y / h).coerceIn(0f, 1f)
                            fun dist(a: Offset, b: Offset) = (a - b).getDistance()

                            ripplePos = first.position
                            scope.launch { ripple.snapTo(0f); ripple.animateTo(1f, tween(420)) }
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)

                            var started = false; var multi = false
                            var last = first.position
                            var d0 = 0f; var d1 = 0f; var ctr = Offset.Zero

                            while (true) {
                                // 45 мс «окно»: если второй палец успеет — это щипок, а не тап
                                val ev = if (!started && !multi) withTimeoutOrNull(45) { awaitPointerEvent() } else awaitPointerEvent()
                                if (ev == null) { vm.touch(TouchAction.DOWN, nx(first.position), ny(first.position)); started = true; continue }
                                val pressed = ev.changes.filter { it.pressed }
                                if (pressed.size >= 2) {
                                    if (!multi) {
                                        multi = true
                                        if (started) vm.touch(TouchAction.CANCEL, nx(last), ny(last))
                                        d0 = dist(pressed[0].position, pressed[1].position)
                                    }
                                    d1 = dist(pressed[0].position, pressed[1].position)
                                    ctr = (pressed[0].position + pressed[1].position) / 2f
                                } else if (!multi) {
                                    val c = ev.changes.firstOrNull { it.id == first.id }
                                    if (c != null) {
                                        last = c.position
                                        if (c.pressed) {
                                            if (!started && dist(last, first.position) > viewConfiguration.touchSlop) {
                                                vm.touch(TouchAction.DOWN, nx(first.position), ny(first.position)); started = true
                                            }
                                            if (started) vm.touch(TouchAction.MOVE, nx(last), ny(last))
                                        }
                                    }
                                }
                                ev.changes.forEach { it.consume() }
                                if (pressed.isEmpty()) break
                            }
                            if (multi) {
                                if (d0 > 8f) vm.pinch(nx(ctr), ny(ctr), d0 / w, d1 / w)
                            } else {
                                if (!started) vm.touch(TouchAction.DOWN, nx(first.position), ny(first.position))
                                vm.touch(TouchAction.UP, nx(last), ny(last))
                            }
                        }
                    }
                )

                // ripple-подсветка касания
                Canvas(Modifier.fillMaxSize()) {
                    val p = ripple.value
                    if (p < 1f) drawCircle(Color.White.copy(alpha = 0.35f * (1f - p)), radius = 18.dp.toPx() + 36.dp.toPx() * p, center = ripplePos)
                }
            }
        }

        val st = ui.stats
        val loss = if (st.packets == 0L) "—" else "%.1f%%".format(st.lossPct)
        val mode = when (ui.profile) {
            com.remotedroid.core.Profile.COMPACT -> "Компакт 60"
            com.remotedroid.core.Profile.TEXT -> "Текст"
            com.remotedroid.core.Profile.SAVER -> "Экономия"
            com.remotedroid.core.Profile.BALANCED -> "Баланс"
            com.remotedroid.core.Profile.ULTRA -> "Плавность"
        }
        val summary = buildList {
            add(ui.access.label)
            add(if (ui.reconnecting) "Восстанавливаем связь…" else
                listOfNotNull(if (ui.automatic) "Авто" else null, mode, st.codec.takeIf { it.isNotBlank() }, st.route.takeIf { it.isNotBlank() }).joinToString(" · "))
            add("Запрошено до ${ui.ceilingKbps / 1000f} Мбит/с · ${ui.profile.fps} FPS")
            add("RTT ${st.rttMs.takeIf { it > 0 } ?: "—"} мс · ${st.fps} fps · ${"%.1f".format(st.kbps / 1000f)} Мбит/с")
            cadence?.let { sample ->
                add(listOfNotNull("На входе рендера ${"%.1f".format(sample.fps)} fps",
                    sample.p95Ms?.let { "Интервал p95 $it мс" }).joinToString(" · "))
            }
            st.encodeMs?.let { ms ->
                add(listOfNotNull("Кодирование $ms мс", st.sendQueueMs?.let { "Отправка $it мс" }).joinToString(" · "))
            }
            add(listOfNotNull("Потери $loss", st.jitterMs?.let { "Джиттер $it мс" }, st.jitterBufferMs?.let { "Буфер $it мс" },
                st.decodeMs?.let { "Декод. $it мс" }, st.freezes?.takeIf { it > 0 }?.let { "Зависаний $it" }).joinToString(" · "))
        }
        var details by remember { mutableStateOf(false) }
        val compact = if (ui.reconnecting) "Восстанавливаем связь…" else
            "${st.fps} fps · ${st.rttMs.takeIf { it > 0 } ?: "—"} мс"
        val status = if (details) summary.joinToString("\n") else "${ui.access.label} · $compact"
        Surface(
            onClick = { details = !details },
            modifier = Modifier.align(Alignment.BottomCenter).padding(10.dp),
            color = com.remotedroid.ui.Ink.copy(alpha = .94f), shape = RoundedCornerShape(18.dp)
        ) {
            Row(Modifier.heightIn(min = 48.dp, max = 180.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(ui.message?.let { "$status\n$it" } ?: status,
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                    color = Color.White, fontSize = 12.sp, lineHeight = 17.sp)
                Icon(if (details) Icons.Default.KeyboardArrowDown else Icons.Default.KeyboardArrowUp,
                    if (details) "Скрыть статистику" else "Подробнее о соединении", tint = com.remotedroid.ui.Mint)
            }
        }

        // плавающая панель (spring)
        Box(Modifier.align(Alignment.TopCenter).padding(top = 8.dp)) {
            AnimatedVisibility(
                visible = barOpen,
                enter = slideInVertically(spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium)) { -it } + fadeIn(),
                exit = slideOutVertically { -it } + fadeOut(),
            ) {
                Surface(shape = RoundedCornerShape(28.dp), tonalElevation = 8.dp, color = MaterialTheme.colorScheme.surface.copy(0.92f)) {
                    Row(Modifier.padding(horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                        if (ui.access.seconds > 0) {
                        Tool("Назад", Icons.AutoMirrored.Filled.ArrowBack) { vm.global(GlobalAction.BACK) }
                        Tool("Домой", Icons.Default.Home) { vm.global(GlobalAction.HOME) }
                        Tool("Недавние приложения", Icons.AutoMirrored.Filled.List) { vm.global(GlobalAction.RECENTS) }
                        }
                        Box {
                            Tool("Качество видео", Icons.Default.Settings) { qualityOpen = true }
                            DropdownMenu(expanded = qualityOpen, onDismissRequest = { qualityOpen = false }) {
                                val options = listOf(
                                    null to "Авто · по состоянию сети",
                                    Profile.ULTRA to "Плавность · до 60 FPS",
                                    Profile.BALANCED to "Баланс · до 60 FPS",
                                    Profile.COMPACT to "Компакт · до 60 FPS",
                                    Profile.TEXT to "Текст · чёткость до 30 FPS",
                                    Profile.SAVER to "Экономия · до 30 FPS",
                                )
                                options.forEach { (profile, label) ->
                                    val selected = if (ui.automatic) profile == null else profile == ui.profile
                                    DropdownMenuItem(
                                        text = { Text(label) },
                                        trailingIcon = { if (selected) Text("✓", color = MaterialTheme.colorScheme.primary) },
                                        onClick = {
                                            qualityOpen = false
                                            vm.chooseQuality(profile)
                                        },
                                    )
                                }
                            }
                        }
                        Tool("Завершить сеанс", Icons.Default.Close, tint = MaterialTheme.colorScheme.error) { vm.disconnect(); onExit() }
                        Tool("Свернуть панель", Icons.Default.KeyboardArrowUp) { barOpen = false }
                    }
                }
            }
            if (!barOpen) {
                Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surface) {
                    Row {
                        Tool("Развернуть панель", Icons.Default.KeyboardArrowDown) { barOpen = true }
                        Tool("Завершить сеанс", Icons.Default.Close, tint = MaterialTheme.colorScheme.error) {
                            vm.disconnect()
                            onExit()
                        }
                    }
                }
            }
        }

        ui.tools?.takeIf { it.enabled || it.voice }?.let { tools ->
            Surface(Modifier.align(Alignment.TopCenter).padding(top = 65.dp, start = 10.dp, end = 10.dp),
                shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)) {
                com.remotedroid.ui.SessionTools(tools, renderer)
            }
        }
    }


    LaunchedEffect(ui.phase) { if (ui.phase == Phase.ERROR || ui.phase == Phase.IDLE) onExit() }
}

@Composable
private fun Tool(label: String, icon: ImageVector, active: Boolean = false, tint: Color = Color.Unspecified, onClick: () -> Unit) {
    IconButton(onClick) {
        Icon(
            icon, label,
            tint = if (active) MaterialTheme.colorScheme.primary else if (tint != Color.Unspecified) tint else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.size(22.dp).alpha(if (active) 1f else 0.9f),
        )
    }
}
