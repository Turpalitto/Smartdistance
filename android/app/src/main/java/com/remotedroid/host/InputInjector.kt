package com.remotedroid.host

import com.remotedroid.core.Msg

interface InputInjector {
    fun handle(msg: Msg)
    fun cancel()
}
