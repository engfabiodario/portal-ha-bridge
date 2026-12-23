package com.aeonos.portalha

import android.content.Context
import android.media.MediaCodecInfo
import android.util.Log
import com.pedro.common.ConnectChecker
import com.pedro.library.util.sources.audio.NoAudioSource
import com.aeonos.portalha.rtspserver.FleetRtspServerStream
import com.aeonos.portalha.rtspserver.IpType

// Headless camera -> H.264 (+ optional AAC) -> RTSP server. RtspServerStream is
// the source-based (no preview view) variant, so it runs in our background
// service. It owns Camera 0 (and the mic when audio is on) while streaming, so
// it replaces the MJPEG path; motion detection can't run at the same time.
class RtspStreamer(private val context: Context, private val port: Int = 8554) : ConnectChecker {

    companion object {
        private val MTK = android.os.Build.HARDWARE.startsWith("mt", true) || android.os.Build.DEVICE.equals("crown", true)

        /**
         * The Echo Show's MediaTek encoder divides the bitrate by the rate it was CONFIGURED with and gives every picture
         * that share, however many come (measured 2026-12-23: 600 kbit/s at 5/s configured, 21 pictures/s sent = 3 Mbit/s).
         * It is configured for 30/s, so asking for bitrate x 30 / fps gives the wanted total.
         */
        private fun encoderBitrate(fps: Int, bitrate: Int): Int =
            if (MTK && fps in 1 until FrameGate.FULL) (bitrate.toLong() * FrameGate.FULL / fps).coerceAtMost(12_000_000L).toInt() else bitrate
        private const val TAG = "PortalHA"
        /** RootEncoder 2.4.6 always configures CBR when the codec supports it (see [start]). */
        const val EFFECTIVE_MODE = "cbr"
    }

    private var stream: FleetRtspServerStream? = null
    @Volatile var isStreaming = false
        private set
    // Fired when the stream is fatally dead while isStreaming is still true —
    // the server socket failed to bind (EADDRINUSE after a restart) or a client
    // asked for video the encoder never produced (camera refused/never opened).
    // BridgeService uses it to flag recovery; without it these states were
    // invisible and the stream stayed dead until an app restart.
    @Volatile var onStreamDead: ((String) -> Unit)? = null
    // Live mic tap when the stream carries audio (see MicTapSource); BridgeService
    // resolves this through the streamer on every SoundMonitor chunk, so stream
    // restarts re-tap automatically without rewiring.
    @Volatile var micTap: MicTapSource? = null
        private set
    // Manual base offset (deg, 0/90/180/270) from the ROTATE button. 0 = camera
    // native landscape. Corrects the base on top of the accelerometer auto value.
    @Volatile var rotationOffset = 0
    // Auto component (deg) from the accelerometer / physical orientation, set by
    // BridgeService's OrientationEventListener — keeps the stream upright as the
    // Portal is physically turned (the OS display rotation is locked).
    @Volatile var autoRotation = 0
    // elapsedRealtime of the last ENCODED video frame (RootEncoder's FpsListener fires about once a
    // second while the encoder produces frames, clients or not); 0 = none since the last start().
    // SelfHeal reads it: a wanted stream whose encoder went quiet is restarted.
    @Volatile var lastFrameElapsed = 0L
        private set
    @Volatile var startedElapsed = 0L
        private set
    // fleet (2026-11-21, review b3-07 step 1, report only): the encoder's own fps number from RootEncoder's FpsListener
    // (about once a second; -1 = none since the last start) - published in the control status / bridge memory attrs.
    @Volatile var encoderFps = -1
        private set
    /** RTSP login for the next start()/restart() (review a3-02). */
    @Volatile var authUser = ""
    @Volatile var authPassword = ""
    val authOn: Boolean get() = authUser.isNotEmpty() && authPassword.isNotEmpty()
    // fleet (2026-11-21, review b3-02): why the last start() failed (step + exception text), kept until a start works.
    // A Portal 10" logcat rolls over within a minute, so this is the only lasting record. "" = the last start worked.
    @Volatile var lastStartFailure = ""
        private set
    @Volatile var startFailures = 0
        private set
    private fun noteStartFailure(what: String) {
        startFailures++
        lastStartFailure = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + " " + what.take(160)
    }

    // Both Portal+ models ("aloha" 1st-gen, "cipher" 2nd-gen) have a front camera
    // whose usable cam (Camera 0) reports only 1280x720 + 4:3 sizes but whose true
    // FOV is ~SQUARE — so any 16:9 request comes out stretched. Encoding a square
    // surface makes the stream natively display 1:1 in every player with no aspect
    // override (verified on aloha via raw frames; cipher shares the exact camera
    // architecture). aloha encodes 720x720: the full 720 vertical lines of the
    // 1280x720 capture, same framing as the old 480x480, 2.25x the pixels.
    private val squashedFrontCam = android.os.Build.DEVICE.lowercase() in setOf("aloha", "cipher")

    // Fleet: camera to stream from. "" / "0" = Camera 0 (the processed 1280x720 feed,
    // default). Any other id (Portals: "1" = the raw 12-13 MP sensor, wider 4:3 view)
    // is EXPERIMENTAL: Meta's aiservice normally holds it for auto-framing/presence.
    // The stream is prepared at 1440x1080 and switched to that camera once running;
    // if the camera can't be opened the stream keeps running on Camera 0.
    // TESTED 2026-09-27 on aloha: camera 1 is hidden from apps without the privileged
    // android.permission.CAMERA_PRIV (only Meta's system apps have it), so openCameraId("1")
    // never reaches CameraService. Kept as an inert option (default off) for other hardware.
    @Volatile var cameraId: String = ""

    // Fleet: encoder size override (landscape WxH, before rotation), null = model default.
    // Camera 0 is Meta's virtual camera: aiservice renders its (fixed, see SmartCamera) view
    // into whatever surface size we ask for, so this only sets the output size/aspect.
    @Volatile var sizeOverride: Pair<Int, Int>? = null

    // Capture params from the last start(), reused by restart() on rotation change.
    private var baseWidth = 1280
    private var baseHeight = 720
    private var baseFps = 10
    private var baseBitrate = 1_200_000
    private var baseIFrameS = 2
    private var baseAudio = true

    /** One line for adb rtspStatus / logs: the server's clients, their progress and evictions. */
    fun rtspStatus(): String = stream?.rtspServer?.status() ?: "rtsp: status server not running"

    /** null = no PLAYing client; true = one got data within [withinMs]; false = none did (SelfHeal). */
    fun clientsReceiving(withinMs: Long): Boolean? = stream?.rtspServer?.anyReceiving(withinMs)

    /** Evicts PLAYing clients that received nothing for [olderThanMs]; returns how many. */
    fun evictStalledClients(olderThanMs: Long, why: String): Int = stream?.rtspServer?.evictStalled(olderThanMs, why) ?: 0

    fun url() = "rtsp://${BridgeService.localIp() ?: "0.0.0.0"}:$port/"

    private fun currentRotation(): Int = (((rotationOffset + autoRotation) % 360) + 360) % 360

    /**
     * fleet (2026-11-15, net diet): encoder fps / bitrate / key-frame interval come from Prefs (MQTT camera_encoder).
     * Bitrate MODE: RootEncoder 2.4.6's VideoEncoder hard-codes BITRATE_MODE_CBR whenever the codec supports it (no hook:
     * the MediaFormat is local to prepareVideoEncoder), so a 'vbr' request cannot be honoured without vendoring the
     * encoder - [effectiveMode] reports what actually runs.
     */
    fun start(width: Int, height: Int, fps: Int, bitrate: Int, withAudio: Boolean, iFrameS: Int = 2): Boolean {
        if (isStreaming) return true
        baseWidth = width; baseHeight = height; baseFps = fps; baseBitrate = bitrate; baseAudio = withAudio; baseIFrameS = iFrameS
        return runCatching {
            // Portal cameras are all front-facing; RootEncoder defaults to BACK
            // (empty here), so build the source explicitly on FRONT.
            // FleetCameraSource opens FRONT at exactly the encoder size (Camera2Source would
            // swap e.g. 960x720 for a listed 640x480 and upscale it).
            val video = FleetCameraSource(context)
            // Neither source opens the mic — critical so the RTSP stream doesn't
            // hold the capture slot and starve/garble Portal calls or fight the
            // SoundMonitor. withAudio uses MicTapSource: a copy of SoundMonitor's
            // capture (16 kHz mono, matching prepareAudio below), silence-filled
            // while the mic is yielded. Without audio, prepareAudio() is still
            // called to satisfy startStream() — an empty AAC track in the SDP.
            val audio = if (withAudio) MicTapSource().also { micTap = it }
                        else NoAudioSource()
            // Fleet RTSP server (rtspserver/): RTSP-Server 1.3.0 vendored with per-client write locks,
            // bounded per-client queues, a 12 s stalled-client watchdog and a 6-client cap. The
            // library's global send lock let ONE dead client (peer gone without FIN) freeze every
            // client for ~15 min and its 10 MB-per-client queues ended in OutOfMemoryError.
            val s = FleetRtspServerStream(context, port, this, video, audio)
            // Kill the library's per-packet logging ("BaseRtpSocket: wrote packet…",
            // ~150 lines/s with a UDP client like go2rtc attached) — it floods the
            // device log so hard that chatty prunes OUR diagnostics away.
            s.getStreamClient().setLogs(false)
            // The server puts ITS OWN address into the SDP (o=/c= and Content-Base), and clients send
            // SETUP/PLAY to that Content-Base. Left on All it picked the Portal's IPv6 ULA
            // (fd4f:...), so every client that can't route IPv6 (Frigate's laptop after it moved to
            // Ethernet, 2026-10-01) hung at SETUP: all Portal cameras at 0 fps. IPv4 only.
            s.getStreamClient().forceIpType(IpType.IPv4)
            // fleet (2026-11-21, review a3-02): RTSP login (Basic) when set; empty = open stream (old behaviour).
            val u = authUser; val pw = authPassword
            if (u.isNotEmpty() && pw.isNotEmpty()) s.rtspServer.setAuth(u, pw)
            stream = s
            lastFrameElapsed = 0L
            startedElapsed = android.os.SystemClock.elapsedRealtime()
            encoderFps = -1
            // fleet (2026-12-23): the picture-rate limit (see FrameGate); before the encoder surface is attached.
            // The encoder is configured for 30/s and slowed down by the gate (key frames by time).
            val g = FrameGate.install(s.getGlInterface())
            val encRate = if (g != null) FrameGate.FULL else fps
            if (g != null) { g.fps = fps; g.requestKey = { s.requestKeyframe() }; g.keyEveryNs = iFrameS * 1_000_000_000L }
            gate = g
            video.cameraFps = fps
            s.setFpsListener { f -> encoderFps = f; lastFrameElapsed = android.os.SystemClock.elapsedRealtime() }
            // Pass the LANDSCAPE capture dims + rotation; prepareVideo swaps the
            // ENCODER size itself for 90/270 (don't pre-swap — that double-swaps).
            // NOTE: portrait still letterboxes because the Portal front cam can only
            // capture landscape; the camera-fill is a library limitation. Fine for
            // a landscape-mounted Portal (auto-rotate keeps it landscape = no bars).
            val rot = currentRotation()
            // The squashing front cam scales its true FOV into whatever surface we ask
            // for. The two Portal+ models differ:
            //   aloha  - ~SQUARE FOV: encode 480x480 -> displays 1:1 natively, correct
            //            in any player with no override.
            //   cipher - 4:3 FOV but the cam is portrait-mounted, so making it upright
            //            (rot=90) forces the content into a 480x640 portrait buffer
            //            (the 4:3 scene squashed into 3:4). The stream is correct only
            //            when displayed at 4:3. RootEncoder can't bake that (no SAR
            //            setter; its scale modes only letterbox) so the 4:3 is applied
            //            viewer-side: HA WebRTC card adds a SAR via go2rtc's ffmpeg
            //            (#raw=-bsf:v h264_metadata=sample_aspect_ratio=16/9); VLC uses
            //            its 4:3 setting. TODO: a DIY encoder pipeline could stamp SAR.
            val corrected = squashedFrontCam && width * 9 == height * 16
            val isCipher = android.os.Build.DEVICE.equals("cipher", true)
            var fullSensor = cameraId.isNotBlank() && cameraId != "0"
            val override = sizeOverride
            fun encSize(full: Boolean): Pair<Int, Int> = when {
                full -> 1440 to 1080
                override != null -> override
                // aloha: Meta's full-field view is 16:9 (sensor landscape) squeezed into
                // the buffer; with the landscape base rot=90 these dims give a 1280x720
                // landscape stream (720x1280 when the Portal+ stands portrait).
                corrected -> if (isCipher) 640 to 480 else 720 to 1280
                else -> width to height
            }
            var (encW, encH) = encSize(fullSensor)
            // Force H.264 Constrained Baseline — WebRTC browser decoders (and most
            // RTSP camera clients) need it. RootEncoder's default is HIGH profile,
            // which WebRTC rejects → "one keyframe then freeze". Fall back to the
            // encoder default if this device can't do Constrained Baseline.
            val profile = MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline
            fun prepare(w: Int, h: Int): Boolean {
                // Level 3.1 tops out at 1280x720; bigger frames need 4.0.
                val level = if (w * h > 921_600) MediaCodecInfo.CodecProfileLevel.AVCLevel4
                            else MediaCodecInfo.CodecProfileLevel.AVCLevel31
                val br = if (w * h > 921_600) maxOf(bitrate, 3_000_000) else if (g != null) encoderBitrate(fps, bitrate) else bitrate
                if (s.prepareVideo(w, h, br, encRate, iFrameS, rot, profile, level)) return true
                Log.w(TAG, "Constrained-Baseline prepare failed at ${w}x$h; using encoder default profile")
                return s.prepareVideo(w, h, br, encRate, iFrameS, rot)
            }
            var videoOk = prepare(encW, encH)
            if (!videoOk && fullSensor) {
                Log.w(TAG, "camera $cameraId: ${encW}x$encH prepare failed; back to Camera 0")
                fullSensor = false
                encSize(false).let { encW = it.first; encH = it.second }
                videoOk = prepare(encW, encH)
            }
            if (videoOk) {
                // Fill the whole encoder frame. RootEncoder letter/pillarboxes a ROTATED camera
                // (rot 90/270 = "portrait") to the buffer's own aspect; Meta's virtual camera
                // stretches its view to any buffer, so the buffer aspect means nothing and the
                // encoder size alone must decide the picture's aspect (fleet, 2026-10-06).
                val outLandscape = if (rot == 90 || rot == 270) encH >= encW else encW >= encH
                runCatching {
                    s.getGlInterface().forceOrientation(
                        if (outLandscape) com.pedro.library.view.OrientationForced.LANDSCAPE
                        else com.pedro.library.view.OrientationForced.PORTRAIT)
                }.onFailure { Log.w(TAG, "forceOrientation failed: ${it.message}") }
            }
            // Always prepare the audio encoder — startStream() requires it even with
            // NoAudioSource (NoAudioSource just means no mic is opened, no data fed).
            // fleet (2026-11-15, net diet): 32 kbit/s (was 64). The track stays (go2rtc stalls on an empty one), but
            // Frigate takes the Portal's sound from Ava's mic stream, so this one carries silence nearly always.
            val audioOk = s.prepareAudio(16000, false, 32_000)
            if (videoOk && audioOk) {
                s.startStream()
                isStreaming = true
                if (fullSensor) {
                    // start() opened Camera 0 by facing; hop to the requested camera now
                    // that the capture surface exists. A refusal leaves Camera 0 running.
                    runCatching { video.openCameraId(cameraId) }
                        .onSuccess { Log.i(TAG, "camera $cameraId: opened for the stream") }
                        .onFailure { Log.w(TAG, "camera $cameraId: open failed (${it.message}); staying on Camera 0") }
                }
                Log.i(TAG, "RTSP streaming on ${url()} ${encW}x${encH} ${encoderLine()} mode=$EFFECTIVE_MODE rot=$rot squash=$squashedFrontCam camera=${if (fullSensor) cameraId else "0"} (audio=$withAudio)")
                lastStartFailure = ""
                true
            } else {
                Log.w(TAG, "RTSP prepare failed (video=$videoOk audio=$audioOk)")
                noteStartFailure("prepare failed (video=$videoOk audio=$audioOk)")
                runCatching { s.stopStream() }
                // fleet (2026-11-21, review b3-03): release() frees the encoders stopStream() re-prepares and the
                // camera source; dropping the object left them for the garbage collector.
                runCatching { s.release() }.onFailure { Log.w(TAG, "RTSP release after a failed prepare: ${it.message}") }
                stream = null
                false
            }
        }.getOrElse {
            Log.w(TAG, "RTSP start error: ${it.message}", it)
            noteStartFailure("start error ${it.javaClass.simpleName}: ${it.message}")
            val s = stream
            stream = null
            if (s != null) runCatching { s.stopStream() }.also { runCatching { s.release() } }
            false
        }
    }

    // Apply a new rotation by tearing the stream down and starting fresh with the
    // current rotation in prepareVideo. stopStream() interrupts RtspServer's accept
    // thread (the library leaks an uncaught InterruptedException — BridgeService's
    // crash guard swallows it); the settle delay lets that thread die and port 8554
    // release before the new server binds. Clients reconnect (resolution changes),
    // so only call on an actual orientation change, not continuously.
    fun restart(): Boolean {
        stop()
        // 350ms sometimes lost the race — the old accept thread hadn't released
        // port 8554 yet and the new bind died with EADDRINUSE (which also leaks
        // the port in-process). 700ms + the BridgeService dead-stream backoff
        // retries cover the tail.
        // fleet (2026-11-20, review b1-07): an interrupt here = the service is being destroyed (shutdownNow): no start.
        try { Thread.sleep(700) } catch (e: InterruptedException) {   // let the accept thread die + port release
            Thread.currentThread().interrupt()
            Log.i(TAG, "RTSP restart interrupted (service stopping) - not starting again")
            return false
        }
        return start(baseWidth, baseHeight, baseFps, baseBitrate, baseAudio, baseIFrameS)
    }

    /** New encoder settings for the next start()/restart() (the caller restarts a running stream). */
    fun setEncoder(fps: Int, bitrate: Int, iFrameS: Int) {
        baseFps = fps; baseBitrate = bitrate; baseIFrameS = iFrameS
    }

    private var gate: FrameGate? = null

    /** A picture-rate limit is in place, so rate and bitrate can change live. */
    val canChangeLive: Boolean get() = gate != null

    /** Machines playing the stream straight from this Portal (see FleetRtspServer.playingHosts); [onViewers] = it may have changed (main thread). */
    fun playingHosts(): Int = stream?.rtspServer?.playingHosts() ?: 0
    @Volatile var onViewers: (() -> Unit)? = null

    /**
     * fleet (2026-12-23): new picture rate / bitrate on the RUNNING stream, no restart (clients keep their session).
     * false = not possible here (not streaming, no gate, a camera that runs at its own size) - the caller restarts instead.
     */
    fun setEncoderLive(fps: Int, bitrate: Int): Boolean {
        val s = stream ?: return false
        val g = gate ?: return false
        if (!isStreaming || (cameraId.isNotBlank() && cameraId != "0")) return false
        return runCatching {
            if (fps == baseFps && bitrate == baseBitrate) return true
            s.setVideoBitrateOnFly(encoderBitrate(fps, bitrate))
            g.fps = fps
            s.requestKeyframe()   // a viewer that just opened gets its first picture at once
            baseFps = fps; baseBitrate = bitrate
            Log.i(TAG, "RTSP encoder live: ${encoderLine()}")
            true
        }.getOrElse { Log.w(TAG, "live encoder change failed: ${it.message}"); false }
    }

    /** What the running (or next) encoder uses: "fps=10 bitrate=1200000 iframe_s=2 gate=<sent>/<camera pictures> out_fps=<last second>". */
    fun encoderLine(): String = "fps=$baseFps bitrate=$baseBitrate iframe_s=$baseIFrameS gate=${gate?.let { "${it.passed}/${it.passed + it.dropped}" } ?: "none"} out_fps=$encoderFps batch_flush=${com.aeonos.portalha.rtspserver.FleetServerClient.batchFlush}"

    fun stop() {
        isStreaming = false
        micTap = null
        val s = stream
        runCatching { s?.stopStream() }
        // fleet (2026-11-21, review b3-03): stopStream() ends by preparing the encoders AGAIN (RootEncoder 2.4.6);
        // release() stops the sources and frees those codecs + the camera surface. Without it every restart left a
        // configured OMX encoder + AAC encoder waiting for the garbage collector.
        if (s != null) runCatching { s.release() }.onFailure { Log.w(TAG, "RTSP release: ${it.message}") }
        stream = null
        gate = null
        Log.i(TAG, "RTSP streaming stopped")
    }

    override fun onConnectionStarted(url: String) { Log.i(TAG, "rtsp client connecting: $url") }
    override fun onConnectionSuccess() {
        Log.i(TAG, "rtsp client connected")
        runCatching { stream?.requestKeyframe() }   // a new client waits for a key frame: now, not in up to 2 s
        onViewers?.invoke()
    }
    override fun onConnectionFailed(reason: String) {
        Log.w(TAG, "rtsp failed: $reason")
        // Only the two known-fatal signatures kill the stream; per-client
        // handshake noise must not trigger restarts of a healthy stream.
        if (isStreaming &&
            (reason.contains("Server creation failed") || reason.contains("video info is null"))) {
            onStreamDead?.invoke(reason)
        }
    }
    override fun onNewBitrate(bitrate: Long) { }
    override fun onDisconnect() { Log.i(TAG, "rtsp client disconnected"); onViewers?.invoke() }
    override fun onAuthError() { Log.w(TAG, "rtsp auth error") }
    override fun onAuthSuccess() { Log.i(TAG, "rtsp auth success") }
}
