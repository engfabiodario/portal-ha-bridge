package com.aeonos.portalha

import android.media.AudioAttributes
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.util.Log
import com.sendspin.protocol.AudioBuffer
import com.sendspin.protocol.AudioChunk
import com.sendspin.protocol.AudioPlayer
import com.sendspin.protocol.ClockSync
import com.sendspin.protocol.StreamFormat
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Sendspin audio sink for the Portal - CLOSED-LOOP synchronised playback.
 *
 * Every chunk carries the server-clock time at which its first sample must reach the speaker.
 * The old sink only waited for that time and then wrote the chunk, which left three errors
 * uncorrected (multi-room rooms audibly apart, 2026-10-10):
 *  - the OUTPUT LATENCY (AudioTrack buffer + Meta's audio HAL/DSP) was never subtracted, and it
 *    differs per model (Portal+ Android 9 vs Portal 10" Android 10);
 *  - a chunk that was late (thread woke late, GC, Wi-Fi burst, a join while the AudioTrack was
 *    still being built - AudioBuffer accepts up to 1 s late) was written anyway and every later
 *    chunk queued behind it: the lag only ever grew and stayed until the next stream/start;
 *  - DAC clock vs server clock drift was never corrected.
 *
 * Now the feeder knows, for every chunk, WHEN the next frame it writes will be heard:
 *   from AudioTrack.getTimestamp (frame P heard at T):  nextOut = T + (framesWritten - P) / rate
 *   when the track is drained:  nextOut = now + hwLatency + (framesWritten - head) / rate
 * (hwLatency learned from the same timestamps, seeded from the hidden AudioTrack.getLatency).
 * It compares that with the chunk's scheduled time S:  error E = nextOut - S  (> 0 = late).
 *  - |E| > 25 ms : hard re-align - trim the late part of the chunk (or drop it), or write
 *                  silence first when early. Happens at start, on a join, after a stall.
 *  - 1.5..25 ms  : gentle catch-up - the chunk is resampled (<= 0.27 %), the classic drift correction; 5..25 ms right after
 *                  a start or a dropout: once, at 0.5 %. The rules are in SendspinSteer.
 * Chunks are otherwise written back to back (the blocking AudioTrack write paces us), so in
 * steady state the pipeline stays full and contiguous. Every player in a group does the same
 * against the same server clock, so a Portal that joins mid-song lands on the others within a
 * few ms. A residual per-model offset the HAL does not report (speaker DSP) = Music Assistant's
 * per-player "Static playback delay", which this client now accepts (set_static_delay).
 */
class SendspinAudioPlayer(
    private val buffer: AudioBuffer,
    private val clock: ClockSync,
) : AudioPlayer {

    companion object {
        /** fleet (2026-12-24): what comes after this device and isn't in its own figures (a TV on HDMI): play this much EARLIER. */
        @Volatile var extraDelayUs = 0L
        private const val TAG = "PortalHA"
        private const val LOOKAHEAD_US = 10_000_000L   // we take chunks long before they are due
        private const val SILENCE_PIECE_FRAMES = 1024  // silence goes in in small blocking writes (stop stays responsive)
        private const val HW_ALPHA = 0.05              // EMA weight of a new hardware-latency sample

        // fleet (2026-11-22, review b6-06): process-wide totals for sensor.<slug>_music_link (the library builds a new
        // player per session; these survive it). Written by the feeder thread only.
        @Volatile @JvmStatic var totUnderruns = 0L
        @Volatile @JvmStatic var totTrims = 0L
        @Volatile @JvmStatic var totPads = 0L
        @Volatile @JvmStatic var totSoft = 0L
        @Volatile @JvmStatic var lastErrMs = 0.0
        @Volatile @JvmStatic var avgErrMs = 0.0
        @Volatile @JvmStatic var outMs = 0L
        @Volatile @JvmStatic var hwMs = 0L
        @Volatile @JvmStatic var lastReportWallMs = 0L

        /**
         * fleet (2026-12-27): the latency this device really had last time, per sample rate. Android's own first figure is far off (79 instead of
         * 144 ms on a Portal 10", 47 instead of 67 on a Portal+, the same at every start), so every start was cut and filled until the real one was
         * measured. Feeder / configure only; gone with the process (then the first start is as before).
         */
        private val knownHwUs = java.util.concurrent.ConcurrentHashMap<Int, Long>()
        private const val EVENTS_MS = 15_000L          // so long after a start every cut and fill has its own log line
    }

    private var track: AudioTrack? = null
    private var format: StreamFormat? = null
    private var feeder: Thread? = null

    @Volatile private var running = false
    @Volatile private var dropped = 0L
    @Volatile private var gain = 1f
    @Volatile private var systemMuted = false
    @Volatile private var written = 0L
    @Volatile private var flushRequested = false

    // Feeder-thread state.
    private var rate = 44100
    private var frameBytes = 4
    private var channels = 2
    private var pcm16 = true
    private var framesWritten = 0L            // frames handed to the track since its last flush
    private var hwLatencyUs = -1L             // HAL/DSP latency beyond the track's own buffer
    private var pending: AudioChunk? = null
    private var steer = SendspinSteer(rate)
    private var lastUnderrunCount = 0
    private val ts = AudioTimestamp()
    private var silence = ByteArray(0)

    // Stats for the 10 s log line.
    private var trims = 0; private var pads = 0; private var soft = 0; private var quick = 0; private var underruns = 0
    private var trimmedUs = 0L; private var paddedUs = 0L

    override val isPlaying: Boolean get() = running
    override val droppedDecodeFrames: Long get() = dropped

    override fun configure(format: StreamFormat) {
        // A track change / seek re-issues stream/start with the SAME format: keep the AudioTrack,
        // drop what is queued (it belongs to the old timeline) and re-align on the next chunk.
        if (format == this.format && track != null) {
            runCatching { onStreamBegin?.invoke() }
            flush()
            Log.i(TAG, "sendspin: stream restarted, same format - buffer flushed, re-aligning")
            return
        }
        val wasRunning = running
        val hadTrack = track != null
        stopFeeder()
        releaseTrack()
        // A fresh start keeps what already arrived for the new stream (stop() flushed the old
        // one); a mid-session format change drops the old-format leftovers.
        if (hadTrack) buffer.flush()
        this.format = format
        // fleet (2026-11-22, review b6-09): FLAC blocks are decoded here (codec_header = fLaC + STREAMINFO) into the same PCM path, each
        // with its chunk's server time, so the closed-loop sync is unchanged. The output is 16-bit whatever the stream has.
        flac = null
        if (format.codec.equals("flac", ignoreCase = true)) {
            val hdr = runCatching { format.codecHeader?.let { android.util.Base64.decode(it, android.util.Base64.DEFAULT) } }.getOrNull()
            flac = FlacFrames(hdr, format.bitDepth)
        } else if (format.codec.equals("opus", ignoreCase = true)) {
            opus = runCatching { OpusFrames(format.sampleRate, format.channels) }.onFailure { Log.w(TAG, "sendspin: no opus decoder: ${it.message}") }.getOrNull() ?: return
        } else if (!format.codec.equals("pcm", ignoreCase = true)) {
            Log.w(TAG, "sendspin: server chose codec '${format.codec}' but only PCM / FLAC are supported")
            return
        }
        val channelMask = if (format.channels >= 2)
            AndroidAudioFormat.CHANNEL_OUT_STEREO else AndroidAudioFormat.CHANNEL_OUT_MONO
        val encoding = when (if (flac != null || opus != null) 16 else format.bitDepth) {
            16 -> AndroidAudioFormat.ENCODING_PCM_16BIT
            8 -> AndroidAudioFormat.ENCODING_PCM_8BIT
            32 -> AndroidAudioFormat.ENCODING_PCM_FLOAT
            else -> {
                Log.w(TAG, "sendspin: unsupported bit depth ${format.bitDepth}, assuming 16")
                AndroidAudioFormat.ENCODING_PCM_16BIT
            }
        }
        rate = format.sampleRate
        steer = SendspinSteer(rate)
        channels = if (format.channels >= 2) 2 else 1
        val bytesPerSample = when (encoding) {
            AndroidAudioFormat.ENCODING_PCM_8BIT -> 1
            AndroidAudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> 2
        }
        pcm16 = encoding == AndroidAudioFormat.ENCODING_PCM_16BIT
        frameBytes = channels * bytesPerSample
        silence = ByteArray(SILENCE_PIECE_FRAMES * frameBytes)
        val minBuf = AudioTrack.getMinBufferSize(format.sampleRate, channelMask, encoding)
            .coerceAtLeast(8192)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
            .setAudioFormat(
                AndroidAudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(format.sampleRate)
                    .setChannelMask(channelMask)
                    .build())
            // A couple of buffers' headroom against scheduling jitter. Its length no longer
            // matters for sync: the feeder measures the whole output latency.
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.setVolume(if (systemMuted) 0f else gain) }   // a rebuild must not un-mute us
        track = t
        resetAlignment()
        hwLatencyUs = knownHwUs[rate] ?: initialHwLatencyUs(t)
        Log.i(TAG, "sendspin: audio configured ${format.sampleRate}Hz " +
            "${format.channels}ch ${format.bitDepth}bit ${format.codec} buf=${minBuf * 2}B " +
            "hwLatency~${hwLatencyUs / 1000}ms resume=$wasRunning")
        if (wasRunning) start()
    }

    /** fleet (2026-11-15): stream/start (true) and stream/end (false) - SendspinPlayer's idle-chatter throttle. */
    @Volatile var onActive: ((Boolean) -> Unit)? = null
    /** fleet (2026-11-22, review b6-08): every stream start, also a track change / seek on a running stream (same format). */
    @Volatile var onStreamBegin: (() -> Unit)? = null

    override fun start() {
        val t = track ?: run { Log.w(TAG, "sendspin: start with no track"); return }
        if (running) return
        runCatching { onActive?.invoke(true) }   // clock sync back to the library's own cadence BEFORE the first chunk
        runCatching { onStreamBegin?.invoke() }
        running = true
        written = 0
        runCatching { t.play() }.onFailure { Log.w(TAG, "sendspin: play failed: ${it.message}") }
        feeder = thread(isDaemon = true, name = "sendspin-audio") { feedLoop() }
        Log.i(TAG, "sendspin: audio started")
    }

    /** Drop everything queued (stream/clear, seek, track restart). The feeder re-aligns. */
    override fun flush() {
        buffer.flush()
        if (running) flushRequested = true else {
            runCatching { track?.pause(); track?.flush() }
            resetAlignment()
        }
    }

    // ── FLAC (review b6-09; our own decoder since 2026-12-25: FlacFrames says why) ──
    private var flac: FlacFrames? = null
    private var decErrors = 0
    private var opus: OpusFrames? = null     // pilot, see OpusFrames; released with the track, used by the feeder only

    private fun nextOpusChunk(o: OpusFrames): AudioChunk? {
        while (running) {
            val raw = buffer.poll(ClockSync.localMicros() + LOOKAHEAD_US) ?: return null
            try { o.decode(raw.data, raw.serverTimestampMicros)?.let { return AudioChunk(it.first, it.second) } } catch (e: Exception) {
                dropped++
                if (decErrors++ < 5) Log.w(TAG, "sendspin: opus packet unreadable (${e.javaClass.simpleName}: ${e.message})")
                o.flush()
            }
        }
        return null
    }

    /** The next PCM chunk: straight from the buffer (PCM) or decoded here and now (FLAC) - one chunk in, its own samples out, its own time. */
    private fun nextPcmChunk(): AudioChunk? {
        opus?.let { return nextOpusChunk(it) }
        val raw = buffer.poll(ClockSync.localMicros() + LOOKAHEAD_US) ?: return null
        val f = flac ?: return raw
        val pcm = try { f.decode(raw.data) } catch (e: Exception) {
            dropped++
            if (decErrors++ < 5) Log.w(TAG, "sendspin: FLAC block unreadable (${e.javaClass.simpleName}: ${e.message}) - silence in its place")
            ByteArray(f.lastFrames * frameBytes)
        }
        return if (pcm.isEmpty()) null else AudioChunk(raw.serverTimestampMicros, pcm)
    }

    override fun stop() {
        runCatching { onActive?.invoke(false) }
        stopFeeder()
        releaseTrack()
        buffer.flush()            // leftovers of this stream must not leak into the next one
        Log.i(TAG, "sendspin: audio stopped (wrote ${written}B)")
    }

    override fun transition(format: StreamFormat) = configure(format)

    /** Stops the feeder thread and waits for it, so it can't outlive the track it writes to. */
    private fun stopFeeder() {
        running = false
        feeder?.let { runCatching { it.join(800) } }
        feeder = null
    }

    override fun setVolume(gain: Float) {
        this.gain = gain.coerceIn(0f, 1f)
        applyGain()
    }

    /**
     * Silence for a call / Alexa turn / the intercom - but keep consuming the stream.
     *
     * Deliberately NOT a pause: this is a synchronised group stream, so stopping would put us
     * out of step with the other rooms. Muting keeps our place in the timeline.
     */
    fun muteForSystem(muted: Boolean) {
        if (systemMuted == muted) return
        systemMuted = muted
        Log.i(TAG, "sendspin: ${if (muted) "muted" else "unmuted"} for system audio")
        applyGain()
    }

    private fun applyGain() {
        runCatching { track?.setVolume(if (systemMuted) 0f else gain) }
    }

    private fun resetAlignment() {
        framesWritten = 0
        pending = null
        steer.reset()
    }

    // ── timing ────────────────────────────────────────────────────────────────

    private fun usToFrames(us: Long): Long = us * rate / 1_000_000L
    private fun framesToUs(frames: Long): Long = frames * 1_000_000L / rate

    /** Seed: hidden AudioTrack.getLatency() (ms, includes the track buffer) minus the buffer. */
    private fun initialHwLatencyUs(t: AudioTrack): Long {
        val totalMs = runCatching {
            AudioTrack::class.java.getMethod("getLatency").invoke(t) as Int
        }.getOrNull()
        val bufUs = runCatching { framesToUs(t.bufferSizeInFrames.toLong()) }.getOrDefault(0L)
        return if (totalMs != null && totalMs > 0) (totalMs * 1000L - bufUs).coerceAtLeast(0L) else 0L
    }

    /** Frames handed to the track but not yet pulled by the mixer. */
    private fun bufferedFrames(t: AudioTrack): Long {
        val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val diff = (framesWritten - head) and 0xFFFFFFFFL
        return if (diff > 0x7FFFFFFFL) 0L else diff
    }

    /**
     * Local time (µs) at which the next frame we write will be heard. Uses the track's
     * presentation timestamp while it plays (and learns the HAL latency from it); when the
     * track is drained (start, stall) the timestamp is stale, so the learned latency is used.
     */
    private fun nextOutUs(t: AudioTrack, nowUs: Long): Long {
        val buffered = bufferedFrames(t)
        val fallback = nowUs + hwLatencyUs.coerceAtLeast(0) + framesToUs(buffered)
        if (framesWritten == 0L) return fallback
        if (!runCatching { t.getTimestamp(ts) }.getOrDefault(false)) return fallback
        val tsUs = ts.nanoTime / 1000L
        if (ts.framePosition <= 0 || nowUs - tsUs > 500_000L || tsUs - nowUs > 200_000L) return fallback
        val ahead = framesWritten - ts.framePosition
        if (ahead < 0 || ahead > usToFrames(5_000_000)) return fallback
        val out = tsUs + framesToUs(ahead)
        val sample = out - nowUs - framesToUs(buffered)
        if (sample < 0 || sample > 2_000_000L) return fallback
        hwLatencyUs = if (hwLatencyUs <= 0) sample
            else (hwLatencyUs * (1 - HW_ALPHA) + sample * HW_ALPHA).roundToLong()
        return out
    }

    /** Local time (µs) the chunk's first sample must be heard. */
    private fun scheduledUs(c: AudioChunk, nowUs: Long): Long =
        clock.toLocalMicros(c.serverTimestampMicros, nowUs) - buffer.staticDelayMicros - extraDelayUs

    // ── feeder ────────────────────────────────────────────────────────────────

    private fun feedLoop() {
        // fleet (2026-11-22, review b6-10): audio priority for the feeder (a busy Portal+ starved it). Buffer size unchanged.
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO) }
        var lastReport = System.currentTimeMillis()
        var idleLogged = false
        val begun = lastReport
        var quickSeen = steer.quickRuns
        while (running) {
            val t = track ?: break
            if (flushRequested) {
                flushRequested = false
                runCatching { t.pause(); t.flush(); t.play() }
                opus?.flush()
                resetAlignment()
            }
            val chunk = pending ?: nextPcmChunk()
            if (chunk == null) {                       // nothing queued yet / stream stalled
                if (!idleLogged && written == 0L &&
                    System.currentTimeMillis() - lastReport > 5_000) {
                    Log.i(TAG, "sendspin: waiting for audio chunks (buffer empty)")
                    idleLogged = true
                }
                Thread.sleep(5)
                continue
            }
            pending = chunk
            val now = ClockSync.localMicros()
            // The track ran dry (stream stall, Wi-Fi gap): whatever comes next is re-aligned at once.
            val urc = runCatching { t.underrunCount }.getOrDefault(0)
            if (urc != lastUnderrunCount) {
                if (steer.aligned && urc > lastUnderrunCount) { steer.lost(); underruns++; totUnderruns++ }
                lastUnderrunCount = urc
            }
            val err = nextOutUs(t, now) - scheduledUs(chunk, now)   // > 0: late, < 0: early
            val chunkFrames = (chunk.data.size / frameBytes).toLong()
            // Cuts and fills on the raw error before the first write; afterwards only after 3 chunks in a row agree
            // (a single noisy timestamp must not cut the music). See SendspinSteer.
            val move = steer.next(err, chunkFrames, pcm16)
            if (move.kind != SendspinSteer.Kind.PLAY || steer.quickRuns != quickSeen) {
                quickSeen = steer.quickRuns
                val at = System.currentTimeMillis() - begun
                if (at < EVENTS_MS) Log.i(TAG, "sendspin: +${at}ms ${if (move.kind == SendspinSteer.Kind.PLAY) "GLIDE" else move.kind.name} " +
                    "${move.us / 1000}ms err=${"%.1f".format(err / 1000.0)}ms hw=${hwLatencyUs / 1000}ms out=${framesToUs(bufferedFrames(t)) / 1000}ms " +
                    "head=${framesWritten} underruns=$urc")
            }
            if (move.kind == SendspinSteer.Kind.PAD) {
                // Early: fill the gap with silence, at most SendspinSteer.MAX_PAD_US per pass (a chunk that is
                // seconds ahead is simply waited for while the silence plays out).
                if (writeSilence(t, usToFrames(move.us))) { pads++; totPads++; paddedUs += move.us }
                continue
            }
            var data = chunk.data
            if (move.kind == SendspinSteer.Kind.CUT) {
                val dropFrames = usToFrames(move.us)
                trims++; totTrims++; trimmedUs += move.us
                if (dropFrames >= chunkFrames) {        // whole chunk is already past
                    pending = null
                    continue
                }
                data = data.copyOfRange((dropFrames * frameBytes).toInt(), data.size)
            } else if (move.frames != 0) {
                data = resample16(data, move.frames)
                if (move.quick) quick++ else { soft++; totSoft++ }
            }
            pending = null
            val n = runCatching { t.write(data, 0, data.size) }.getOrDefault(0)
            if (n < 0) {
                Log.w(TAG, "sendspin: AudioTrack.write error $n")
                dropped++
            } else {
                written += n
                framesWritten += n / frameBytes
                idleLogged = false
            }
            val ms = System.currentTimeMillis()
            if (ms - lastReport > 10_000) {
                Log.i(TAG, "sendspin: audio ${written / 1024}KB written, buffered=${buffer.size} " +
                    "dropped=$dropped sync err=${"%.1f".format(err / 1000.0)}ms " +
                    "avg=${"%.1f".format(steer.smoothUs / 1000.0)}ms hw=${hwLatencyUs / 1000}ms " +
                    "out=${framesToUs(bufferedFrames(t)) / 1000}ms static=${buffer.staticDelayMicros / 1000}ms " +
                    "trims=$trims(${trimmedUs / 1000}ms) pads=$pads(${paddedUs / 1000}ms) soft=$soft quick=$quick underruns=$underruns")
                if (underruns == 0 && trims == 0 && pads == 0 && kotlin.math.abs(err) < 3_000 && hwLatencyUs in 5_000..600_000) knownHwUs[rate] = hwLatencyUs
                lastReport = ms
                lastErrMs = err / 1000.0; avgErrMs = steer.smoothUs / 1000.0
                outMs = framesToUs(bufferedFrames(t)) / 1000; hwMs = hwLatencyUs / 1000; lastReportWallMs = ms
                trims = 0; pads = 0; soft = 0; quick = 0; underruns = 0; trimmedUs = 0; paddedUs = 0
            }
        }
    }

    /** Blocking write of [frames] of silence in small pieces. false if interrupted. */
    private fun writeSilence(t: AudioTrack, frames: Long): Boolean {
        var left = frames
        while (left > 0 && running && !flushRequested) {
            val f = left.coerceAtMost(SILENCE_PIECE_FRAMES.toLong()).toInt()
            val n = runCatching { t.write(silence, 0, f * frameBytes) }.getOrDefault(-1)
            if (n <= 0) return false
            framesWritten += n / frameBytes
            left -= n / frameBytes
        }
        return left <= 0
    }

    /**
     * Linear-interpolation resample of interleaved 16-bit PCM by [delta] frames
     * (negative = fewer frames = catch up, positive = more frames = wait). First and last
     * frames are kept, so chunk boundaries stay continuous.
     */
    private fun resample16(src: ByteArray, delta: Int): ByteArray {
        val inFrames = src.size / frameBytes
        val outFrames = inFrames + delta
        if (outFrames < 2 || inFrames < 2) return src
        val out = ByteArray(outFrames * frameBytes)
        val step = (inFrames - 1).toDouble() / (outFrames - 1).toDouble()
        for (i in 0 until outFrames) {
            val pos = i * step
            val i0 = pos.toInt().coerceAtMost(inFrames - 1)
            val i1 = (i0 + 1).coerceAtMost(inFrames - 1)
            val frac = pos - i0
            for (ch in 0 until channels) {
                val a = sample16(src, i0 * channels + ch)
                val b = sample16(src, i1 * channels + ch)
                val v = (a + (b - a) * frac).roundToInt().coerceIn(-32768, 32767)
                val o = (i * channels + ch) * 2
                out[o] = (v and 0xFF).toByte()
                out[o + 1] = ((v shr 8) and 0xFF).toByte()
            }
        }
        return out
    }

    private fun sample16(b: ByteArray, idx: Int): Int {
        val o = idx * 2
        return (b[o].toInt() and 0xFF) or (b[o + 1].toInt() shl 8)
    }

    private fun releaseTrack() {
        opus?.release(); opus = null
        runCatching { track?.pause(); track?.flush(); track?.stop() }
        runCatching { track?.release() }
        track = null
        resetAlignment()
    }
}
