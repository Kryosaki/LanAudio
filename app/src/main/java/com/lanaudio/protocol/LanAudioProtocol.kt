package com.lanaudio.protocol

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Wire format. Every packet is a 28-byte header followed by the payload.
 *
 *  offset size  field
 *  0      4     magic "LAUD" (0x4C415544)
 *  4      1     protocol version (1)
 *  5      1     codec (1 = PCM16 LE; 0x10 now-playing JSON; 0x11 artwork; 0x12 volume; 0x13 hello; 0x14 command)
 *  6      1     channel count
 *  7      1     flags (reserved, 0)
 *  8      4     sample rate (Hz)
 *  12     4     sequence number (wraps at 2^32)
 *  16     8     capture timestamp, sender's elapsedRealtimeNanos()
 *  24     4     payload length in bytes
 *
 * Header is big-endian. PCM payload is little-endian (as AudioRecord/AudioTrack use it).
 */
object LanAudioProtocol {
    const val SERVICE_TYPE = "_lanaudio._tcp"
    const val DEFAULT_PORT = 50505

    const val MAGIC = 0x4C415544
    const val VERSION = 1
    const val CODEC_PCM16 = 1
    /** One Opus packet (20 ms). Only sent to TVs whose hello says {"opus": true}. */
    const val CODEC_OPUS = 2
    /** Now playing: title, artist, album, playing, source, duration, position, speed (JSON). */
    const val CODEC_META = 0x10
    /** JPEG; empty = no artwork. */
    const val CODEC_ART = 0x11
    /** One byte, 0..100. Phone sets it; TV reports changes back. */
    const val CODEC_VOLUME = 0x12
    /** Sent both ways on connect: {"level", "version"}, plus {"id", "name"} from the phone
     *  and {"paired"} from the TV. */
    const val CODEC_HELLO = 0x13
    /** Pairing. Phone sends {"code"}, TV answers {"ok"}. */
    const val CODEC_PAIR = 0x15
    /** TV -> phone, one byte (CMD_*). */
    const val CODEC_COMMAND = 0x14
    /** Phone -> TV: {"accent"}, the user's colour as an ARGB int. Sent on connect and on change. */
    const val CODEC_STYLE = 0x17
    /** Phone -> TV: empty, asks for logs. TV -> phone: its log as UTF-8 text. */
    const val CODEC_LOGS = 0x16
    const val CMD_PLAY_PAUSE = 1
    const val CMD_NEXT = 2
    const val CMD_PREVIOUS = 3

    /** Bump when phone and TV need to be updated together. */
    const val FEATURE_LEVEL = 4
    const val HEADER_SIZE = 28
    const val MAX_PAYLOAD = 512 * 1024

    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 2
    const val BYTES_PER_FRAME = CHANNELS * 2

    // 10 ms chunks
    const val CHUNK_FRAMES = SAMPLE_RATE / 100
    const val CHUNK_BYTES = CHUNK_FRAMES * BYTES_PER_FRAME
}

data class PacketHeader(
    val codec: Int,
    val channels: Int,
    val sampleRate: Int,
    val sequence: Long,
    val timestampNanos: Long,
    val payloadLength: Int,
)

class PacketWriter(private val out: OutputStream) {
    private val header = ByteBuffer.allocate(LanAudioProtocol.HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)

    @Throws(IOException::class)
    fun write(
        payload: ByteArray,
        length: Int,
        sequence: Int,
        timestampNanos: Long,
        sampleRate: Int = LanAudioProtocol.SAMPLE_RATE,
        channels: Int = LanAudioProtocol.CHANNELS,
        codec: Int = LanAudioProtocol.CODEC_PCM16,
    ) {
        header.clear()
        header.putInt(LanAudioProtocol.MAGIC)
        header.put(LanAudioProtocol.VERSION.toByte())
        header.put(codec.toByte())
        header.put(channels.toByte())
        header.put(0.toByte())
        header.putInt(sampleRate)
        header.putInt(sequence)
        header.putLong(timestampNanos)
        header.putInt(length)
        out.write(header.array(), 0, LanAudioProtocol.HEADER_SIZE)
        out.write(payload, 0, length)
        out.flush()
    }

    @Throws(IOException::class)
    fun writeControl(codec: Int, payload: ByteArray) {
        header.clear()
        header.putInt(LanAudioProtocol.MAGIC)
        header.put(LanAudioProtocol.VERSION.toByte())
        header.put(codec.toByte())
        header.put(0.toByte())
        header.put(0.toByte())
        header.putInt(0)
        header.putInt(0)
        header.putLong(0L)
        header.putInt(payload.size)
        out.write(header.array(), 0, LanAudioProtocol.HEADER_SIZE)
        out.write(payload, 0, payload.size)
        out.flush()
    }
}

class PacketReader(private val input: DataInputStream) {
    private val headerBytes = ByteArray(LanAudioProtocol.HEADER_SIZE)
    private val header = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)

    @Throws(IOException::class)
    fun readHeader(): PacketHeader {
        input.readFully(headerBytes)
        header.rewind()
        val magic = header.getInt()
        if (magic != LanAudioProtocol.MAGIC) throw IOException("Bad magic 0x%08X".format(magic))
        val version = header.get().toInt() and 0xFF
        if (version != LanAudioProtocol.VERSION) throw IOException("Unsupported protocol version $version")
        val codec = header.get().toInt() and 0xFF
        val channels = header.get().toInt() and 0xFF
        header.get() // flags
        val sampleRate = header.getInt()
        val sequence = header.getInt().toLong() and 0xFFFFFFFFL
        val ts = header.getLong()
        val len = header.getInt()
        if (len < 0 || len > LanAudioProtocol.MAX_PAYLOAD) throw IOException("Bad payload length $len")
        if (codec == LanAudioProtocol.CODEC_PCM16 || codec == LanAudioProtocol.CODEC_OPUS) {
            if (channels !in 1..2) throw IOException("Unsupported channel count $channels")
            if (sampleRate !in 8_000..192_000) throw IOException("Unsupported sample rate $sampleRate")
        }
        return PacketHeader(codec, channels, sampleRate, sequence, ts, len)
    }

    @Throws(IOException::class)
    fun readPayload(dst: ByteArray, length: Int) = input.readFully(dst, 0, length)
}
