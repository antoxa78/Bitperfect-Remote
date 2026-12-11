package com.antoxa78.bitperfectremote.data

data class PlayerStatus(
    val state: String = "stop", // play, pause, stop
    /** 0-100, or -1 when the server has no volume/mixer value. */
    val volume: Int = -1,
    val repeat: Boolean = false,
    val random: Boolean = false,
    val single: Boolean = false,
    val consume: Boolean = false,
    val songPos: Int = -1,
    val songId: Int = -1,
    val elapsed: Float = 0f,
    val duration: Float = 0f,
    val bitrate: Int = 0,       // kbps
    val sampleRate: Int = 0,    // Hz
    val bitDepth: Int = 0,      // numeric bits, when reported
    val channels: Int = 0,
    /** Server-provided format details for integer/float/DSD and non-integer rates. */
    val sampleRateRaw: String = "",
    val bitDepthRaw: String = "",
    val bitDepthLabel: String = "",
    val serverError: String = ""
)

data class TrackInfo(
    val id: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val duration: Float = 0f,
    val file: String = ""
)

data class QueueItem(
    val id: String,
    val pos: Int,
    val title: String,
    val artist: String,
    val album: String
)
