package com.lanaudio.sender

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Process-wide status shared between [CaptureService] and [MainActivity]. */
object SenderState {

    data class Status(
        val running: Boolean = false,
        val connected: Boolean = false,
        val target: String = "",
        val message: String = "Idle",
        val packetsSent: Long = 0,
        val dropped: Long = 0,
        /** Media is playing but every captured sample is zero → the app probably blocks capture. */
        val captureBlocked: Boolean = false,
        /** Peak level of the captured audio, 0..1 (log scale, −50 dBFS floor). */
        val level: Float = 0f,
        /** True when the last stop was an error rather than the user pressing Stop. */
        val error: Boolean = false,
        /** Sleep timer: elapsedRealtime() when streaming stops (0 = off), or stop at end of song. */
        val sleepAt: Long = 0L,
        val sleepEndOfSong: Boolean = false,
        /** TV volume 0..100, as last reported by the TV or set from the phone (−1 = unknown). */
        val tvVolume: Int = -1,
        /** Set when the phone and TV apps are different versions ("update the TV app"). */
        val versionNote: String? = null,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    fun update(block: (Status) -> Status) = _status.update(block)
}
