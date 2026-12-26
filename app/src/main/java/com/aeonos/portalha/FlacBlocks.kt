package com.aeonos.portalha

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import com.sendspin.protocol.AudioChunk
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * fleet (2026-12-25): FLAC -> 16-bit PCM for the Sendspin player, one FLAC block per server chunk, each decoded block with the
 * server time of ITS chunk.
 *
 * WHY its own class: createDecoderByType("audio/flac") gives the Portals Qualcomm's OMX.qti.audio.decoder.flac, whose
 * presentation times do not belong to the block they come with (flac_test shows it: content block vs stamp). The player cuts and
 * pads by those times, so it threw away and inserted a whole 104 ms block again and again. Android's own software decoder
 * (OMX.google.flac.decoder / c2.android.flac.decoder) hands every input's time to exactly that input's block.
 */
class FlacBlocks(rate: Int, channels: Int, header: ByteArray?, codecName: String? = null) {

    companion object {
        private const val TAG = "PortalHA"
        /** Android's own decoders, the newer first. Never the vendor's while one of these exists. */
        private val OWN = listOf("c2.android.flac.decoder", "OMX.google.flac.decoder")

        fun all(): List<String> = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals("audio/flac", ignoreCase = true) } }
                .map { it.name }.distinct()
        }.getOrDefault(emptyList())

        private fun create(want: String?): MediaCodec {
            if (want != null) return MediaCodec.createByCodecName(want)
            for (n in OWN) runCatching { MediaCodec.createByCodecName(n) }.getOrNull()?.let { return it }
            Log.w(TAG, "sendspin: Android's own FLAC decoder is missing - the vendor's one may play out of step")
            return MediaCodec.createDecoderByType("audio/flac")
        }
    }

    private val info = MediaCodec.BufferInfo()
    private val codec: MediaCodec = create(codecName).also { d ->
        try {
            val mf = MediaFormat.createAudioFormat("audio/flac", rate, channels)
            if (header != null && header.isNotEmpty()) mf.setByteBuffer("csd-0", ByteBuffer.wrap(header))
            d.configure(mf, null, null, 0)
            d.start()
        } catch (e: Exception) { runCatching { d.release() }; throw e }
    }
    val name: String get() = codec.name

    /** One encoded chunk in, every PCM block that is ready out. false = the decoder took nothing (chunk lost). */
    fun decode(c: AudioChunk, out: ArrayDeque<AudioChunk>): Boolean {
        val inIdx = codec.dequeueInputBuffer(20_000L)
        if (inIdx < 0) return false
        val ib = codec.getInputBuffer(inIdx)!!
        ib.clear(); ib.put(c.data)
        codec.queueInputBuffer(inIdx, 0, c.data.size, c.serverTimestampMicros, 0)
        drain(out, 20_000L)
        return true
    }

    fun drain(out: ArrayDeque<AudioChunk>, firstWaitUs: Long) {
        var wait = firstWaitUs
        while (true) {
            val o = codec.dequeueOutputBuffer(info, wait)
            if (o >= 0) {
                wait = 0L
                if (info.size > 0) {
                    val ob = codec.getOutputBuffer(o)!!
                    ob.position(info.offset); ob.limit(info.offset + info.size)
                    val pcm = ByteArray(info.size); ob.get(pcm)
                    out.addLast(AudioChunk(info.presentationTimeUs, pcm))
                }
                codec.releaseOutputBuffer(o, false)
            } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                Log.i(TAG, "sendspin: FLAC output ${codec.outputFormat}")   // the block itself is still to come: keep waiting
            } else if (o != -3) break                                      // -3 = INFO_OUTPUT_BUFFERS_CHANGED (deprecated)
        }
    }

    fun flush() { runCatching { codec.flush() } }
    fun release() { runCatching { codec.stop() }; runCatching { codec.release() } }
}

/**
 * control/set flac_test - which content comes out under which time, for every FLAC decoder of this device. No sound: nothing goes to
 * a speaker. Input = files/flac_test.bin (made on the laptop, real encoder, 4608-sample blocks): int magic, rate, header length, header,
 * blocks, then per block length, CRC32 of its PCM, bytes. The first sample of block k is (k+1)*64.
 */
object FlacTest {
    private const val TAG = "PortalHA"
    @Volatile private var busy = false

    fun run(dir: File?, mode: String, say: (String) -> Unit) {
        if (busy) { say("flac_test: still running"); return }
        val f = File(dir, "flac_test.bin")
        if (!f.exists()) { say("flac_test: no $f"); return }
        busy = true
        kotlin.concurrent.thread(name = "flac-test", isDaemon = true) {
            try {
                DataInputStream(f.inputStream().buffered()).use { d ->
                    require(d.readInt() == 0x464C5431) { "not a test file" }
                    val rate = d.readInt()
                    val hdr = ByteArray(d.readInt()).also { d.readFully(it) }
                    val crc = LongArray(d.readInt())
                    val blk = Array(crc.size) { i -> val n = d.readInt(); crc[i] = d.readInt().toLong() and 0xFFFFFFFFL; ByteArray(n).also { d.readFully(it) } }
                    say("flac_test: ${blk.size} blocks, $rate Hz, mode $mode, decoders ${FlacBlocks.all()}")
                    for (name in FlacBlocks.all()) say(runCatching { one(name, rate, hdr, blk, crc, mode) }.getOrElse { "flac_test $name: ${it.javaClass.simpleName} ${it.message}" })
                }
            } catch (e: Exception) { say("flac_test: ${e.javaClass.simpleName} ${e.message}") } finally { busy = false }
        }
    }

    /** mode live = a block every 104 ms, as from a live source; fast = as quick as it goes; jitter = 5 blocks at a time; flush = as fast, with a flush in the middle. */
    private fun one(name: String, rate: Int, hdr: ByteArray, blk: Array<ByteArray>, crc: LongArray, mode: String): String {
        val dec = FlacBlocks(rate, 2, hdr, name)
        val out = ArrayDeque<AudioChunk>()
        val got = ArrayList<IntArray>()          // content block, stamp block, how many blocks were in when it came out
        var lost = 0; var badPcm = 0; var other = 0; var frames = 0
        val step = 4608L * 1_000_000L / rate
        fun stamp(k: Int) = 5_000_000_000L + k * 4608L * 1_000_000L / rate
        fun take(sent: Int) {
            while (true) {
                val c = out.removeFirstOrNull() ?: break
                frames += c.data.size / 4
                val v = (c.data[0].toInt() and 0xFF) or (c.data[1].toInt() shl 8)
                val k = v / 64 - 1
                if (v % 64 != 0 || k !in blk.indices || c.data.size != 4608 * 4) { other++; continue }
                val z = java.util.zip.CRC32().also { it.update(c.data) }.value
                if (z != crc[k]) badPcm++
                got.add(intArrayOf(k, Math.round((c.serverTimestampMicros - stamp(0)).toDouble() / step).toInt(), sent))
            }
        }
        val t0 = SystemClock.elapsedRealtimeNanos()
        try {
            for (i in blk.indices) {
                val due = when (mode) { "live" -> i.toLong(); "jitter" -> (i / 5 * 5).toLong(); else -> 0L } * step * 1000L
                val w = due - (SystemClock.elapsedRealtimeNanos() - t0)
                if (w > 0) Thread.sleep(w / 1_000_000L)
                if (mode == "flush" && i == blk.size / 2) dec.flush()     // a track change / seek in the middle
                if (!dec.decode(AudioChunk(stamp(i), blk[i]), out)) lost++
                take(i + 1)
            }
            repeat(10) { dec.drain(out, 50_000L); take(blk.size) }
        } finally { dec.release() }
        val off = got.groupingBy { it[1] - it[0] }.eachCount().toSortedMap()
        val lag = got.groupingBy { it[2] - 1 - it[0] }.eachCount().toSortedMap()
        var jumps = 0
        for (i in 1 until got.size) if (got[i][1] - got[i - 1][1] != 1) jumps++
        Log.i(TAG, "flac_test $name $mode content:stamp " + got.take(60).joinToString(" ") { "${it[0]}:${it[1]}" })
        return "flac_test $name $mode: in ${blk.size} out ${got.size} other $other lost $lost badPcm $badPcm | stamp minus content (blocks) $off | stamp jumps $jumps | blocks held back $lag"
    }
}
