package com.aeonos.portalha

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import android.os.SystemClock
import android.util.Log
import com.pedro.encoder.input.video.Camera2ApiManager
import com.pedro.encoder.input.video.CameraCallbacks
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.library.util.sources.video.VideoSource

// Fleet: front-camera source that always captures at the camera's LARGEST listed size.
//
// RootEncoder's Camera2Source sizes the capture from the ENCODER size: a size of the same aspect
// from the camera's list (Camera2ResolutionCalculator: 960x720 -> 640x480), else the size itself,
// which the framework then rounds to the closest listed one - the Portal+ 720x720 stream was a
// 640x480 capture (the virtual camera's configureStreams says so), upscaled. Camera 0 on a Portal
// is Meta's virtual camera: aiservice renders its view stretched to fill whatever buffer it gets,
// and RootEncoder's GL stage stretches the buffer to the encoder size, so the ENCODER aspect alone
// decides the picture's aspect and a bigger buffer only adds detail.
// Same Camera2ApiManager underneath (same session/request/fps handling).
class FleetCameraSource(context: Context) : VideoSource() {

    private val camera = Camera2ApiManager(context).also { it.setCameraCallbacks(OpenLog()) }
    // fleet (2026-12-22, review b3-01): the open call got no answer in time and was given up (see start / stop).
    @Volatile private var abandoned = false
    @Volatile private var answered = false
    private var surface: Surface? = null
    @Volatile var bufferSize = "?"
        private set

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean {
        require(width % 2 == 0 && height % 2 == 0) { "width and height values must be divisible by 2" }
        return true
    }

    override fun start(surfaceTexture: SurfaceTexture) {
        this.surfaceTexture = surfaceTexture
        if (!isRunning()) {
            val big = runCatching { camera.getCameraResolutions(CameraHelper.Facing.FRONT) }.getOrNull()
                ?.maxByOrNull { it.width.toLong() * it.height }
            val bw = big?.width ?: width
            val bh = big?.height ?: height
            bufferSize = "${bw}x$bh"
            surfaceTexture.setDefaultBufferSize(bw, bh)
            surface = Surface(surfaceTexture)
            newest = this
            camera.prepareCamera(surface, fps)
            // fleet (2026-12-22, review b3-01): openCameraFacing waits WITHOUT a limit until the camera service answered (and
            // the capture session exists). No answer in OPEN_DEADLINE_MS: the library's lock is released from outside, the
            // start fails like any other failed start and the dead-stream recovery tries again with a new manager.
            val block = testBlockS; testBlockS = 0
            if (testLost) { testLost = false; loseTheAnswer() }
            val inTime = OpenGuard(OPEN_DEADLINE_MS) { abandoned = true; releaseOpenLock() }.run {
                if (block > 0) blockForTest(block)
                camera.openCameraFacing(CameraHelper.Facing.FRONT)
            }
            if (!inTime) {
                abandoned = true
                val why = "no answer to the open in ${OPEN_DEADLINE_MS / 1000} s"
                timeoutCount++
                // After a service restart the old service's call can give up while the new one streams: only the newest
                // camera writes the shared state (self-heal, the camera revive and the status line read it).
                if (newest === this) { opened = false; timeoutsInARow++; last = why; lastElapsed = SystemClock.elapsedRealtime() }
                Log.e("PortalHA", "camera: $why - given up (#$timeoutCount, $timeoutsInARow in a row${if (newest === this) "" else "; an older camera, the newer one is not touched"})")
                throw CameraOpenTimeout(why)
            }
        }
    }

    /** The lock openCameraId waits on (RootEncoder 2.4.6, private field 'semaphore'; null = the library changed). */
    private fun openLock(): java.util.concurrent.Semaphore? = runCatching {
        Camera2ApiManager::class.java.getDeclaredField("semaphore").let { it.isAccessible = true; it.get(camera) as java.util.concurrent.Semaphore }
    }.onFailure { Log.w("PortalHA", "camera: the library's open lock is not reachable: ${it.message}") }.getOrNull()

    private fun releaseOpenLock() { openLock()?.release() }

    /** Closing can block as long as the camera service does: never on the camera thread once the open was given up. */
    private fun closeAbandoned() {
        Thread({
            if (!answered) runCatching { openLock()?.tryAcquire(LATE_ANSWER_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
            runCatching { camera.closeCamera() }.onFailure { Log.w("PortalHA", "camera: closing the given-up open failed: ${it.message}") }
            Log.i("PortalHA", "camera: the given-up open is closed (answered=$answered)")
        }, "portal-ha-camera-cleanup").also { it.isDaemon = true; it.start() }
    }

    // Tests (control/set camera_test:lost | block:<s>, one shot): the answer of the next open is taken away / the next open
    // blocks like a hung camera service.
    private fun loseTheAnswer() {
        val l = openLock() ?: return
        Thread({ l.acquireUninterruptibly() }, "portal-ha-camera-test").also { it.isDaemon = true; it.start() }
        SystemClock.sleep(100)
        Log.w("PortalHA", "camera: TEST - the answer of this open gets lost")
    }
    private fun blockForTest(s: Int) {
        Log.w("PortalHA", "camera: TEST - this open blocks for $s s")
        SystemClock.sleep(s * 1000L)       // not interruptible, like the real call
    }

    override fun stop() {
        // fleet (2026-11-21, review b3-03): always close. A refused open (cover / background 'Open failed: 3') leaves
        // isRunning false but the library's 'Camera2ApiManager Id = 0' thread alive; closeCamera() is null-safe.
        if (abandoned) { closeAbandoned(); return }
        runCatching { camera.closeCamera() }.onFailure { Log.w("PortalHA", "camera: close failed: ${it.message}") }
    }

    override fun release() {
        runCatching { surface?.release() }
        surface = null
    }

    override fun isRunning(): Boolean = !abandoned && camera.isRunning

    class CameraOpenTimeout(why: String) : IllegalStateException(why)

    private inner class OpenLog : CameraCallbacks {
        override fun onCameraChanged(facing: CameraHelper.Facing) = Unit
        override fun onCameraOpened() {
            answered = true
            if (abandoned) { Log.w("PortalHA", "camera: a late answer to a given-up open"); return }
            if (newest !== this@FleetCameraSource) { Log.w("PortalHA", "camera: an older camera opened late - the newer one counts"); return }
            opened = true; openCount++; timeoutsInARow = 0; last = "opened"; lastElapsed = SystemClock.elapsedRealtime()
            Log.i("PortalHA", "camera: opened (front, open #$openCount)")
        }
        override fun onCameraDisconnected() {
            answered = true
            if (abandoned || newest !== this@FleetCameraSource) return
            opened = false; timeoutsInARow = 0; last = "disconnected"; lastElapsed = SystemClock.elapsedRealtime()
            Log.i("PortalHA", "camera: disconnected")
        }
        override fun onCameraError(error: String) {
            answered = true
            if (abandoned || newest !== this@FleetCameraSource) return
            opened = false; refusedCount++; timeoutsInARow = 0; last = "refused: $error"; lastElapsed = SystemClock.elapsedRealtime()
            Log.w("PortalHA", "camera: open refused / error: $error (refusal #$refusedCount)")
        }
    }

    companion object {
        /**
         * fleet (2026-11-09, audit bridge-code.m0): ONE log line per camera open result (tag PortalHA, 'camera: ...').
         * RootEncoder's Camera2ApiManager swallows an open refusal (onError 3 = CAMERA_DISABLED: Android refused
         * the camera to a process without a visible activity) and the stream still reports 'streaming', so the
         * result was never recorded. [last] / [lastElapsed] feed self-heal's stream check and the camera revive.
         */
        @Volatile var last = "unknown"
            private set
        @Volatile var lastElapsed = 0L
            private set
        @Volatile var opened = false
            private set
        @Volatile var openCount = 0
            private set
        @Volatile var refusedCount = 0
            private set
        /** The source started last; an older one that ends late no longer writes [last] / [opened]. */
        @Volatile private var newest: FleetCameraSource? = null
        /** Opens the camera service never answered: all / since its last answer. */
        @Volatile var timeoutCount = 0
            private set
        @Volatile var timeoutsInARow = 0
            private set
        const val OPEN_DEADLINE_MS = 30_000L
        private const val LATE_ANSWER_MS = 60_000L
        @Volatile var testLost = false
        @Volatile var testBlockS = 0
        fun status(): String = "camera: last='$last' ${if (lastElapsed == 0L) "never" else "${(SystemClock.elapsedRealtime() - lastElapsed) / 1000}s ago"} opened=$openCount refused=$refusedCount timeouts=$timeoutCount"
    }

    /** Experimental camera hop (see RtspStreamer.cameraId). */
    fun openCameraId(id: String) {
        if (isRunning()) stop()
        camera.openCameraId(id)
    }
}
