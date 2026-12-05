package com.lanaudio.protocol

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Opus through MediaCodec. Encoding needs Android 10, which is our minSdk anyway. */
object Opus {
    const val MIME = MediaFormat.MIMETYPE_AUDIO_OPUS
    const val BITRATE = 160_000
    private const val PRE_SKIP = 312 // samples, what libopus uses at 48 kHz

    private fun format() = MediaFormat.createAudioFormat(
        MIME, LanAudioProtocol.SAMPLE_RATE, LanAudioProtocol.CHANNELS
    )

    fun canEncode(): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format()) != null

    fun canDecode(): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format()) != null

    class Encoder {
        private val codec = MediaCodec.createEncoderByType(MIME)
        private val info = MediaCodec.BufferInfo()
        private var ptsUs = 0L

        init {
            val f = format()
            f.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        }

        /** Feeds PCM16 and calls [out] for every finished packet. */
        fun encode(pcm: ByteArray, length: Int, out: (ByteArray) -> Unit) {
            val index = codec.dequeueInputBuffer(20_000)
            if (index >= 0) {
                val buf = codec.getInputBuffer(index)!!
                buf.clear()
                val n = minOf(length, buf.remaining())
                buf.put(pcm, 0, n)
                codec.queueInputBuffer(index, 0, n, ptsUs, 0)
                ptsUs += n / LanAudioProtocol.BYTES_PER_FRAME * 1_000_000L / LanAudioProtocol.SAMPLE_RATE
            }
            drain(codec, info, skipConfig = true, out)
        }

        fun release() {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    class Decoder(channels: Int) {
        private val codec = MediaCodec.createDecoderByType(MIME)
        private val info = MediaCodec.BufferInfo()
        private var ptsUs = 0L

        init {
            val f = MediaFormat.createAudioFormat(MIME, LanAudioProtocol.SAMPLE_RATE, channels)
            f.setByteBuffer("csd-0", opusHead(channels))
            f.setByteBuffer("csd-1", nanos(PRE_SKIP * 1_000_000_000L / LanAudioProtocol.SAMPLE_RATE))
            f.setByteBuffer("csd-2", nanos(80_000_000L))
            codec.configure(f, null, null, 0)
            codec.start()
        }

        fun decode(packet: ByteArray, out: (ByteArray) -> Unit) {
            val index = codec.dequeueInputBuffer(20_000)
            if (index >= 0) {
                val buf = codec.getInputBuffer(index)!!
                buf.clear()
                buf.put(packet)
                codec.queueInputBuffer(index, 0, packet.size, ptsUs, 0)
                ptsUs += 20_000
            }
            drain(codec, info, skipConfig = false, out)
        }

        fun release() {
            runCatching { codec.stop() }
            codec.release()
        }

        private fun opusHead(channels: Int): ByteBuffer {
            val b = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
            b.put("OpusHead".toByteArray(Charsets.US_ASCII))
            b.put(1) // version
            b.put(channels.toByte())
            b.putShort(PRE_SKIP.toShort())
            b.putInt(LanAudioProtocol.SAMPLE_RATE)
            b.putShort(0) // gain
            b.put(0) // mapping family
            b.flip()
            return b
        }

        private fun nanos(v: Long): ByteBuffer =
            ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(v).also { it.flip() }
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo, skipConfig: Boolean, out: (ByteArray) -> Unit) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index < 0) {
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
                continue // format or buffers changed
            }
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (info.size > 0 && !(config && skipConfig)) {
                val buf = codec.getOutputBuffer(index)!!
                buf.position(info.offset)
                val bytes = ByteArray(info.size)
                buf.get(bytes)
                out(bytes)
            }
            codec.releaseOutputBuffer(index, false)
        }
    }
}
