package com.clau.framoryxsrvmedia.application.port.out

import com.clau.framoryxsrvmedia.application.message.DispatchContext

fun interface DispatchContextProvider {
    fun capture(): DispatchContext
}
