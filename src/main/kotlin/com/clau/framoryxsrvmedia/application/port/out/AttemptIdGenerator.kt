package com.clau.framoryxsrvmedia.application.port.out

fun interface AttemptIdGenerator {
    fun next(): String
}
