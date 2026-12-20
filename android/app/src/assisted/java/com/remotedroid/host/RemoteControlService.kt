package com.remotedroid.host

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * AccessibilityService — «руки» Host. Сам по себе ничего не делает:
 * команды приходят только из активной, одобренной владельцем сессии (HostService).
 * Включается пользователем вручную.
 */
class RemoteControlService : AccessibilityService() {

    companion object {
        @Volatile var instance: RemoteControlService? = null
        private val _enabled = MutableStateFlow(false)
        val enabled: StateFlow<Boolean> = _enabled
    }

    var injector: InputInjector? = null
        private set


    override fun onServiceConnected() {
        instance = this
        injector = AccessibilityInjector(this)
        _enabled.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        injector?.cancel()
        instance = null; injector = null; _enabled.value = false
        return super.onUnbind(intent)
    }
}
