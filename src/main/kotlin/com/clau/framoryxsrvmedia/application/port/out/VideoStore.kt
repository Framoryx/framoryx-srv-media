package com.clau.framoryxsrvmedia.application.port.out

import com.clau.framoryxsrvmedia.domain.entity.Video

interface VideoStore {
    fun create(video: Video)
    fun findById(id: String): Video?
}
