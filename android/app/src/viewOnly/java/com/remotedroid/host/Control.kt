package com.remotedroid.host

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal object Control {
    val enabled: StateFlow<Boolean> = MutableStateFlow(false)
    val injector: InputInjector? get() = null
}
