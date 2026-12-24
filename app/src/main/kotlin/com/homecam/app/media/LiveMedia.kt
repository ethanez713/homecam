package com.homecam.app.media

/** The media half of one live session. */
interface LiveMedia {
    val id: String
    fun close()
}
