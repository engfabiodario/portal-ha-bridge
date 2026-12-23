package com.aeonos.portalha

import android.util.Log
import com.pedro.encoder.input.gl.SurfaceManager
import com.pedro.library.view.GlStreamInterface

/**
 * fleet (2026-12-23): a picture-rate limit that really works. Meta's virtual camera ignores every requested rate (~30
 * pictures/s, always), so the pictures are dropped here, between the camera and the encoder.
 *
 * GlStreamInterface.draw() (RootEncoder 2.4.6) does, per camera picture: 1. updateTexImage + off-screen draw (hands the
 * buffer back to the camera), 2. "if (surfaceManagerEncoder.isReady())" draw + swap into the encoder. forceFpsLimit skips
 * BOTH, so the camera runs out of buffers and stops for good (the 2026-11-15 pilot). This class stands in for
 * surfaceManagerEncoder and answers "not ready" for the pictures to drop: step 1 always runs, the camera never waits.
 * The encoder never sees a dropped picture (its rate control and the time stamps use the real picture times).
 *
 * KEY FRAMES: the encoders count the key-frame interval in PICTURES (rate it was configured with x seconds). Configured
 * for 5/s while 30/s came in, every Portal sent 3 key frames a second (measured 2026-12-23: 50-89 % of all video data).
 * So the encoder is configured for 30/s and, while this gate slows it down, asked for a key frame every iframe_s here.
 */
class FrameGate : SurfaceManager() {
    /** Pictures/s handed to the encoder; 0 or >= [FULL] = every picture. Live. */
    @Volatile var fps = 0
        set(v) { field = v; nextNs = 0L }
    @Volatile var passed = 0L
        private set
    @Volatile var dropped = 0L
        private set
    @Volatile private var nextNs = 0L

    /** While pictures are dropped: ask the encoder for a key frame every [keyEveryNs] (0 = never) just before a picture. */
    @Volatile var keyEveryNs = 0L
    @Volatile var requestKey: (() -> Unit)? = null
    private var keyNs = 0L
    private var sinceKey = 0

    override fun isReady(): Boolean = super.isReady() && take(System.nanoTime())

    internal fun take(now: Long): Boolean {
        val f = fps
        if (f in 1 until FULL) {
            val step = 1_000_000_000L / f
            val due = nextNs
            // camera pictures come every ~33 ms with jitter: up to 8 ms early still counts, else 15/s would become 10/s
            if (due != 0L && now < due - EARLY_NS) { dropped++; return false }
            nextNs = if (due == 0L || now - due > step) now + step else due + step
            val k = keyEveryNs
            if (k > 0L && now - keyNs >= k - step / 2) { keyNs = now; sinceKey = 0; requestKey?.let { runCatching { it() } } }
        } else if (keyEveryNs > 0L) {
            // Every picture is sent: the encoder makes its own key frame every FULL x iframe_s pictures. A camera slower than
            // 30/s (Echo Show, a dim room: 10/s) would then get one every 6 s - ask for it by time.
            if (++sinceKey >= FULL * keyEveryNs / 1_000_000_000L) { sinceKey = 0; keyNs = now }
            else if (now - keyNs >= keyEveryNs * 14 / 10) { sinceKey = 0; keyNs = now; requestKey?.let { runCatching { it() } } }
        }
        passed++
        return true
    }

    companion object {
        const val FULL = 30
        private const val EARLY_NS = 8_000_000L

        /** Puts a gate into [gl]; null (= no limit, as before) when the library's field is not where 2.4.6 has it. */
        fun install(gl: GlStreamInterface): FrameGate? = runCatching {
            val f = GlStreamInterface::class.java.getDeclaredField("surfaceManagerEncoder")
            f.isAccessible = true
            val g = FrameGate()
            f.set(gl, g)
            check(f.get(gl) === g) { "field not replaced" }
            g
        }.onFailure { Log.w("PortalHA", "framegate: not installed (${it.javaClass.simpleName}: ${it.message}) - every picture is sent") }.getOrNull()
    }
}
