package com.lanaudio.sender

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

object SenderState {

    data class Status(
        val running: Boolean = false,
        val connected: Boolean = false,
        val target: String = "",
        val message: String = "Idle",
        val packetsSent: Long = 0,
        val dropped: Long = 0,
        /** Music is playing but we only get silence. */
        val captureBlocked: Boolean = false,
        val level: Float = 0f,
        val error: Boolean = false,
        /** elapsedRealtime, 0 = off */
        val sleepAt: Long = 0L,
        val sleepEndOfSong: Boolean = false,
        /** -1 = unknown */
        val tvVolume: Int = -1,
        val versionNote: String? = null,
        /** The TV doesn't know this phone yet and is showing a code. */
        val pairingNeeded: Boolean = false,
        val pairingError: String? = null,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    fun update(block: (Status) -> Status) = _status.update(block)
}
