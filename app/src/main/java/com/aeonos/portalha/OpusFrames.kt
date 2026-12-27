package com.aeonos.portalha

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PILOT (fleet 2026-12-27, off unless control/set 'sendspin_codec:opus'): Opus packets of a Sendspin stream -> 16-bit PCM.
 *
 * Only for rooms with a weak Wi-Fi link: a quarter of the air time of FLAC, not lossless. Android's own software decoder (every model has it;
 * no vendor makes one for Opus here). A packet's samples come out under the server time of THAT packet: the times wait in a queue beside the codec, so
 * a decoder that holds a packet back cannot put the sound under another time (that was the fault with Qualcomm's FLAC decoder, see FlacFrames).
 */
internal class OpusFrames(private val rate: Int, private val channels: Int) {
    private val times = ArrayDeque<Long>()
    private val info = MediaCodec.BufferInfo()
    private val codec: MediaCodec = MediaCodec.createByCodecName(NAMES.first { n -> runCatching { MediaCodec.createByCodecName(n).release() }.isSuccess }).also { c ->
        val f = MediaFormat.createAudioFormat("audio/opus", rate, channels)
        f.setByteBuffer("csd-0", ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII)); put(1); put(channels.toByte())
            putShort(0); putInt(rate); putShort(0); put(0); flip()          // pre-skip 0: the server's times have it in them
        })
        f.setByteBuffer("csd-1", long(0L)); f.setByteBuffer("csd-2", long(0L))
        c.configure(f, null, null, 0); c.start()
        Log.i("PortalHA", "sendspin: opus decoder ${c.name}")
    }

    private fun long(v: Long) = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).apply { putLong(v); flip() }

    /** One packet in, at most one block out: (server time, PCM), or null when the decoder has nothing yet. */
    fun decode(packet: ByteArray, serverUs: Long): Pair<Long, ByteArray>? {
        val i = codec.dequeueInputBuffer(20_000)
        if (i < 0) return null
        codec.getInputBuffer(i)!!.apply { clear(); put(packet) }
        codec.queueInputBuffer(i, 0, packet.size, serverUs, 0)
        times.addLast(serverUs)
        for (n in 1..4) {
            val o = codec.dequeueOutputBuffer(info, 20_000)
            if (o == MediaCodec.INFO_TRY_AGAIN_LATER) return null
            if (o < 0) continue
            val pcm = ByteArray(info.size)
            if (info.size > 0) codec.getOutputBuffer(o)!!.apply { position(info.offset); get(pcm) }
            codec.releaseOutputBuffer(o, false)
            if (pcm.isNotEmpty() && times.isNotEmpty()) return times.removeFirst() to pcm
        }
        return null
    }

    /** A jump or a new song: what is inside belongs to the old times. */
    fun flush() { times.clear(); runCatching { codec.flush() } }

    fun release() { runCatching { codec.stop() }; runCatching { codec.release() } }

    private companion object { val NAMES = listOf("c2.android.opus.decoder", "OMX.google.opus.decoder") }
}
