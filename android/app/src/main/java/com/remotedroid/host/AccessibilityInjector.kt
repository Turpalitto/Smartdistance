package com.remotedroid.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.os.Build
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import com.remotedroid.core.Global
import com.remotedroid.core.GlobalAction
import com.remotedroid.core.Msg
import com.remotedroid.core.Pinch
import com.remotedroid.core.Scroll
import com.remotedroid.core.Touch
import com.remotedroid.core.TouchAction

/** Всё, что умеет «руки» Host. Вторая реализация (Shizuku/ADB, настоящий мультитач) — drop-in замена. */
interface InputInjector {
    fun handle(msg: Msg)
    fun cancel()
}

/**
 * Инжектор без root на AccessibilityService.
 *
 * Ключевая идея «ощущения своего телефона» — НЕПРЕРЫВНЫЙ штрих:
 * DOWN открывает штрих с willContinue=true, каждый MOVE дописывает отрезок через
 * continueStroke(...), UP закрывает. Следующий отрезок отправляется только после
 * onCompleted предыдущего (иначе система отменяет жест), а накопленные MOVE схлопываются
 * до последней точки — задержка не растёт даже при потере пакетов.
 */
class AccessibilityInjector(private val svc: AccessibilityService) : InputInjector {
    private companion object { const val STEP_MS = 12L }

    override fun cancel() {
        if (stroke != null) touch(Touch(TouchAction.CANCEL, 0f, 0f))
    }

    private var stroke: StrokeDescription? = null
    private var lastX = 0f
    private var lastY = 0f
    private var pendX: Float? = null
    private var pendY: Float? = null
    private var pendEnd = false
    private var inFlight = false

    override fun handle(msg: Msg) {
        check(Looper.myLooper() == Looper.getMainLooper())
        run {
            when (msg) {
                is Touch -> touch(msg)
                is Pinch -> pinch(msg)
                is Scroll -> scroll(msg)
                is Global -> global(msg.action)
                else -> Unit
            }
        }
    }

    // ───────── касания ─────────

    private fun touch(t: Touch) {
        val (w, h) = screen()
        val x = (t.x * w).coerceIn(0f, w - 1f)
        val y = (t.y * h).coerceIn(0f, h - 1f)
        when (t.a) {
            TouchAction.DOWN -> {
                resetStroke()
                lastX = x; lastY = y
                val s = StrokeDescription(Path().apply { moveTo(x, y) }, 0, 1, true)
                stroke = s
                dispatch(s)
            }
            TouchAction.MOVE -> if (stroke != null) { pendX = x; pendY = y; pump() }
            TouchAction.UP -> if (stroke != null) { pendX = x; pendY = y; pendEnd = true; pump() }
            TouchAction.CANCEL -> if (stroke != null) { pendX = lastX; pendY = lastY; pendEnd = true; pump() }
        }
    }

    private fun pump() {
        if (inFlight) return
        val s = stroke ?: return
        val tx = pendX ?: return
        val ty = pendY ?: return
        val end = pendEnd
        pendX = null; pendY = null; pendEnd = false
        val path = Path().apply { moveTo(lastX, lastY); lineTo(tx, ty) }
        val next = s.continueStroke(path, 0, STEP_MS, !end)
        lastX = tx; lastY = ty
        stroke = if (end) null else next
        dispatch(next)
    }

    private fun dispatch(s: StrokeDescription) {
        inFlight = true
        val g = GestureDescription.Builder().addStroke(s).build()
        val ok = svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(d: GestureDescription) { inFlight = false; pump() }
            override fun onCancelled(d: GestureDescription) { inFlight = false; resetStroke() }
        }, null)
        if (!ok) { inFlight = false; resetStroke() }
    }

    private fun resetStroke() {
        stroke = null; pendX = null; pendY = null; pendEnd = false
    }

    // ───────── составные жесты ─────────

    private fun pinch(p: Pinch) {
        val (w, h) = screen()
        val cx = p.cx * w; val cy = p.cy * h
        val d0 = p.from * w / 2; val d1 = p.to * w / 2
        fun line(sign: Float) = Path().apply { moveTo(cx + sign * d0, cy); lineTo(cx + sign * d1, cy) }
        val g = GestureDescription.Builder()
            .addStroke(StrokeDescription(line(-1f), 0, p.ms.coerceIn(80, 600)))
            .addStroke(StrokeDescription(line(1f), 0, p.ms.coerceIn(80, 600)))
            .build()
        svc.dispatchGesture(g, null, null)
    }

    private fun scroll(s: Scroll) {
        val (w, h) = screen()
        val x0 = (s.x * w).coerceIn(1f, w - 1f); val y0 = (s.y * h).coerceIn(1f, h - 1f)
        val x1 = (x0 + s.dx * w).coerceIn(1f, w - 1f); val y1 = (y0 + s.dy * h).coerceIn(1f, h - 1f)
        val path = Path().apply { moveTo(x0, y0); lineTo(x1, y1) }
        svc.dispatchGesture(GestureDescription.Builder().addStroke(StrokeDescription(path, 0, 140)).build(), null, null)
    }

    // ───────── система и текст ─────────

    private fun global(a: GlobalAction) {
        val code = when (a) {
            GlobalAction.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            GlobalAction.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            GlobalAction.RECENTS -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> return
        }
        svc.performGlobalAction(code)
    }

    @Suppress("DEPRECATION")
    private fun screen(): Pair<Int, Int> {
        val wm = svc.getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= 30) {
            wm.maximumWindowMetrics.bounds.let { it.width() to it.height() }
        } else {
            val dm = DisplayMetrics(); wm.defaultDisplay.getRealMetrics(dm); dm.widthPixels to dm.heightPixels
        }
    }
}
