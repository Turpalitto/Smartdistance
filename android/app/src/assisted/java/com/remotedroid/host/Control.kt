package com.remotedroid.host

internal object Control {
    val enabled get() = RemoteControlService.enabled
    val injector get() = RemoteControlService.instance?.injector
}
