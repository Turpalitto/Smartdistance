package com.remotedroid.host

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper

// Owned by HostService on the main thread. The texture goes directly to WebRTC.
// A consent token creates exactly one display, including across rotation and profile changes.
internal class ProjectionCapture(
    private val context: Context,
    private val helper: SurfaceTextureHelper,
    private val observer: CapturerObserver,
    private val callback: MediaProjection.Callback
) {
    private var projection: MediaProjection? = null
    private var surface: Surface? = null
    private var display: VirtualDisplay? = null
    private var started = false

    fun start(consent: Intent, width: Int, height: Int) {
        val manager = context.getSystemService(MediaProjectionManager::class.java)
        val session = requireNotNull(manager.getMediaProjection(Activity.RESULT_OK, consent))
        projection = session
        val handler = Handler(Looper.getMainLooper())
        session.registerCallback(callback, handler)
        helper.setTextureSize(width, height)
        val target = Surface(helper.surfaceTexture)
        surface = target
        display = requireNotNull(session.createVirtualDisplay(
            "Smartdistance", width, height, context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, target, null, handler
        ))
        observer.onCapturerStarted(true)
        started = true
        helper.startListening { frame -> observer.onFrameCaptured(frame) }
    }

    fun resize(width: Int, height: Int) {
        val active = requireNotNull(display)
        helper.setTextureSize(width, height)
        active.resize(width, height, context.resources.displayMetrics.densityDpi)
    }

    fun close() {
        if (started) {
            runCatching { helper.stopListening() }
            runCatching { observer.onCapturerStopped() }
            started = false
        }
        runCatching { projection?.unregisterCallback(callback) }
        runCatching { display?.release() }
        surface?.release()
        runCatching { projection?.stop() }
        display = null
        projection = null
        surface = null
    }
}
