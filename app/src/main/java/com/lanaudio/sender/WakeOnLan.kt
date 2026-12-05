package com.lanaudio.sender

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/** Wake-on-LAN magic packet. Only works if the TV has network standby / WoL enabled. */
object WakeOnLan {

    private val MAC = Regex("^([0-9A-Fa-f]{2})([:-]?)([0-9A-Fa-f]{2})(\\2[0-9A-Fa-f]{2}){4}$")

    fun isValidMac(mac: String) = MAC.matches(mac.trim())

    /** [hostHint] is the TV's last known IP, used for a subnet broadcast as well. */
    fun send(mac: String, hostHint: String?) {
        val bytes = parse(mac) ?: return
        Thread({
            val payload = ByteArray(6 + 16 * 6)
            for (i in 0 until 6) payload[i] = 0xFF.toByte()
            for (r in 0 until 16) System.arraycopy(bytes, 0, payload, 6 + r * 6, 6)
            val targets = buildList {
                add("255.255.255.255")
                hostHint?.split('.')?.takeIf { it.size == 4 }?.let { add("${it[0]}.${it[1]}.${it[2]}.255") }
            }
            runCatching {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    repeat(3) {
                        for (t in targets) for (port in intArrayOf(9, 7)) {
                            runCatching {
                                socket.send(DatagramPacket(payload, payload.size, InetAddress.getByName(t), port))
                            }
                        }
                        Thread.sleep(400)
                    }
                }
            }.onFailure { Log.w("LanAudioWol", "Wake-on-LAN failed", it) }
        }, "lanaudio-wol").start()
    }

    private fun parse(mac: String): ByteArray? {
        val hex = mac.trim().replace(":", "").replace("-", "")
        if (hex.length != 12) return null
        return runCatching { ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }.getOrNull()
    }
}
