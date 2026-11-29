package com.clau.framoryxsrvmedia.application.port.out

import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch

fun interface ExtractionDispatcher {
    fun dispatch(request: ExtractionDispatch)
}
