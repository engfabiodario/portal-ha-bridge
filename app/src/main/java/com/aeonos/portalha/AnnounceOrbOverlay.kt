package com.aeonos.portalha

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

// A Valve-Portal-style ROUND aperture, full-screen overlay, shown while a voice announce is
// active. ORANGE on the transmitting Portal (interactive: tap anywhere to stop); BLUE on every
// receiving Portal (non-touchable) while it plays an announcement. A glowing layered rim, a
// swirling interior vortex, and orbiting sparks; setLevel drives the throb from the live audio.
// Look tuned on-device: opacity 84, rim 201, energy 0. SIZE: 100 filled the height and was cut off at the top and bottom of
// a 10" Portal (Fabio, 2026-12-21) - now at most ~58 % of the screen's shorter side including glow, breathing and sparks.
// A PERFECT CIRCLE since 2026-12-21 (Fabio: "right in the middle and be a perfect circle"; it was an oval 0.60 : 0.95).
// WHERE: exactly in the middle of the VISIBLE screen. The receiving orb of a CALL only ([setAside]) sits a quarter in from the left
// on a landscape screen (upper third on a portrait one), so the call page (/neo-call/wall) has the rest of the screen for the name
// and the buttons. An ANNOUNCEMENT also dims the whole screen evenly behind it and has one short line under the circle.
// The middle is computed from the real display, not from this window: with `wm overscan` (52 px, the status bar is drawn
// off-screen) the window starts 52 px above the glass, and the old orb sat 26 px too high on every 10" Portal.
class AnnounceOrbOverlay(
    private val context: Context,
    private val blue: Boolean = false,
    private val interactive: Boolean = false,
) {
    private val main = Handler(Looper.getMainLooper())
    private val wm get() = context.getSystemService(WindowManager::class.java)
    @Volatile private var view: OrbView? = null
    @Volatile var onTap: (() -> Unit)? = null

    // Sticky state: show() attaches the view in a POSTED runnable, so a setter
    // called right after show() used to land on view==null and vanish — a PTT
    // press's single setTransmitting(true) was lost and the orb stayed blue.
    // (The hands-free path masked this by re-sending state every mic frame.)
    @Volatile private var lastLive = false
    @Volatile private var lastLevel = 0
    @Volatile private var lastTransmitting = false
    @Volatile private var lastAside = false
    @Volatile private var lastCaption: String? = null
    @Volatile private var lastDot = false

    fun show() {
        if (!Settings.canDrawOverlays(context)) return
        main.post {
            if (view != null) return@post
            runCatching {
                val v = OrbView(context, blue)
                var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                if (!interactive) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    flags, PixelFormat.TRANSLUCENT)
                if (interactive) {
                    // Note the touch (screen-off timer), then let the click handling carry on.
                    v.setOnTouchListener { _, _ -> BridgeService.noteTouch(); false }
                    v.setOnClickListener { onTap?.invoke() }
                }
                // Apply any state set between show() and this post running.
                v.live = lastLive; v.level = lastLevel; v.transmitting = lastTransmitting
                v.aside = lastAside; v.caption = lastCaption; v.small = lastDot
                view = v
                wm.addView(v, lp)
            }
        }
    }

    fun setLive(live: Boolean) { lastLive = live; view?.live = live }
    fun setLevel(level: Int) { lastLevel = level; view?.level = level }
    fun setTransmitting(t: Boolean) { lastTransmitting = t; view?.transmitting = t }

    /** Call = aside, no dimming. Announcement = in the middle, the screen dimmed, [caption] under the circle.
     *  [dot] = a call with the other side's picture on the page: only a small blue dot in the top left corner, so it does not cover
     *  the picture. It is still drawn HERE, not by the page: as long as somebody is connected, this Portal shows it. */
    fun setAside(aside: Boolean, caption: String?, dot: Boolean = false) {
        lastAside = aside; lastCaption = caption; lastDot = dot
        view?.let { it.aside = aside; it.caption = caption; it.small = dot }
    }
    val isShown: Boolean get() = view != null

    fun hide() {
        main.post {
            val v = view ?: return@post
            view = null
            v.animate().alpha(0f).setDuration(200).start()
            // Not withEndAction: with the display going off the animation may never end, and the view (and its redraws) would stay.
            main.postDelayed({ runCatching { wm.removeView(v) } }, 230L)
        }
    }

    private class OrbView(context: Context, private val blue: Boolean) : View(context) {
        @Volatile var level = 0
        @Volatile var live = false
        @Volatile var transmitting = false   // this Portal holds the floor → warm toward orange
        @Volatile var aside = false
        @Volatile var small = false
        @Volatile var caption: String? = null   // set = an announcement: dimmed screen + this line under the circle
        private var smoothV = 0f
        private var warmth = 0f
        private val arc = RectF()
        private val real = Point()
        private val at = IntArray(2)
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(225, 238, 240, 243); textAlign = Paint.Align.CENTER; letterSpacing = 0.02f
        }
        // The fill's gradient, made once for a radius of 1 and scaled by a matrix (it was a new one for every picture).
        private var grad: RadialGradient? = null
        private var gradKey = -1
        private val gradM = Matrix()
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
        private val t0 = System.nanoTime()
        private val parts = Array(55) { Spark() }
        private var lastT = 0f
        private var logged = false
        private var loggedDot = false
        private val dot1 = Paint(Paint.ANTI_ALIAS_FLAG)
        // ~30 pictures a second (it was every screen refresh), only while the orb is attached AND visible.
        private val tick = object : Runnable {
            override fun run() {
                if (!isAttachedToWindow || windowVisibility != VISIBLE) return
                invalidate(); postOnAnimationDelayed(this, FRAME_MS)
            }
        }
        private fun restartTick() { removeCallbacks(tick); post(tick) }
        private class Spark {
            var a = Random.nextFloat() * 6.283f
            val rf = 0.86f + Random.nextFloat() * 0.2f
            val sp = (0.4f + Random.nextFloat() * 0.9f) * (if (Random.nextBoolean()) 1f else -1f)
            val sz = 0.5f + Random.nextFloat() * 1.6f
            val ph = Random.nextFloat() * 6f
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); restartTick() }
        override fun onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow() }
        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            if (visibility == VISIBLE) restartTick() else removeCallbacks(tick)
        }

        // Orange-base orbs are always orange; blue-base orbs warm toward orange (by [warmth])
        // when this Portal is transmitting. a = alpha fraction 0..1.
        private fun col(a: Float, o1: Int, o2: Int, o3: Int, b1: Int, b2: Int, b3: Int): Int {
            val al = (a * 255f).coerceIn(0f, 255f).toInt()
            val idle = if (blue) Color.argb(al, b1, b2, b3) else Color.argb(al, o1, o2, o3)
            if (!blue || warmth <= 0.01f) return idle
            return lerpColor(idle, Color.argb(al, o1, o2, o3), warmth)
        }
        private fun lerpColor(c1: Int, c2: Int, tt: Float): Int = Color.argb(
            (Color.alpha(c1) + (Color.alpha(c2) - Color.alpha(c1)) * tt).toInt(),
            (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * tt).toInt(),
            (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * tt).toInt(),
            (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * tt).toInt())

        override fun onDraw(canvas: Canvas) {
            if (width < 2 || height < 2) return
            // w x h = the glass itself; the window may start above / left of it (overscan), so shift by where the window is.
            @Suppress("DEPRECATION") display?.getRealSize(real)
            val w = (if (real.x > 1) real.x else width).toFloat(); val h = (if (real.y > 1) real.y else height).toFloat()
            getLocationOnScreen(at)
            canvas.save(); canvas.translate(-at[0].toFloat(), -at[1].toFloat())
            val cap = caption
            if (cap != null) canvas.drawColor(DIM)
            if (small) {
                val r = min(w, h) * 0.022f; val x = min(w, h) * 0.056f; val y = min(w, h) * 0.062f
                val p = 0.5f + 0.5f * sin((System.nanoTime() - t0) / 1e9f * 2.1f)
                dot1.color = Color.argb((40 + 50 * p).toInt(), 47, 139, 255); canvas.drawCircle(x, y, r * 1.75f, dot1)
                dot1.color = Color.argb(150, 47, 139, 255); canvas.drawCircle(x, y, r * 1.35f, dot1)
                dot1.color = Color.rgb(217, 243, 255); canvas.drawCircle(x, y, r * 1.12f, dot1)
                dot1.color = Color.rgb(63, 151, 245); canvas.drawCircle(x, y, r * 0.88f, dot1)
                canvas.restore()
                if (!loggedDot) { loggedDot = true; Log.i("PortalHA", "orb: dot at $x,$y r=$r screen=${w.toInt()}x${h.toInt()}") }
                return
            }
            val cx = if (aside && w >= h) w * 0.25f else w / 2f
            val cy = if (aside && w < h) h * 0.30f else h / 2f
            val t = (System.nanoTime() - t0) / 1e9f
            val dt = (t - lastT).coerceIn(0f, 0.1f) * 60f; lastT = t   // in 1/60 s, so the speed does not depend on the picture rate
            val maxR = min(w, h) / 2f * (if (aside) 0.52f else 0.565f)   // SIZE: outermost edge ~1.05-1.11 x maxR (rim glow + breathing)
            val OPAC = 0.84f; val RIM = 2.01f                 // opacity 84, rim 201
            val tv = if (live) level / 100f else 0f
            smoothV += (tv - smoothV) * (1f - 0.75f.pow(dt))
            warmth += ((if (transmitting) 1f else 0f) - warmth) * (1f - 0.78f.pow(dt))   // quick graceful blue<->orange
            if (!logged) {   // once per showing: where the circle really is (a Portal+ has no adb for a screenshot)
                logged = true
                Log.i("PortalHA", "orb: screen=${w.toInt()}x${h.toInt()} window=${width}x$height at ${at[0]},${at[1]} centre=$cx,$cy " +
                    "radius=${maxR * 0.95f} aside=$aside dpi=${resources.displayMetrics.xdpi}x${resources.displayMetrics.ydpi} scale=$scaleX,$scaleY")
            }
            val breathe = 1f + 0.015f * sin(t * 2.1f) + smoothV * 0.05f
            val r = maxR * 0.95f * breathe
            val bright = if (live) 1f else 0.85f
            val swirl = t * 0.5f * (if (live) 1.5f else 1f)   // energy 0 -> slow steady spin
            val rimA = min(1f, OPAC + 0.25f)

            // ---- interior vortex (its arcs all stay inside the circle: no clipping needed) ----
            val key = (warmth * 100f).toInt() * 2 + (if (live) 1 else 0)
            val g = grad.takeIf { gradKey == key } ?: RadialGradient(0f, 0f, 1f,
                intArrayOf(
                    col(0.35f * OPAC, 80, 20, 0, 0, 20, 60),
                    col(0.50f * OPAC * bright, 255, 120, 20, 30, 120, 220),
                    col(0.80f * OPAC * bright, 255, 190, 90, 120, 190, 255),
                    col(0.95f * OPAC * bright, 255, 240, 210, 220, 245, 255)),
                floatArrayOf(0f, 0.45f, 0.82f, 1f), Shader.TileMode.CLAMP).also { grad = it; gradKey = key }
            gradM.setScale(r, r); gradM.postTranslate(cx, cy); g.setLocalMatrix(gradM)
            fill.shader = g
            canvas.drawCircle(cx, cy, r, fill)
            stroke.strokeWidth = maxOf(1f, maxR * 0.012f * RIM)
            for (i in 0 until 14) {
                val f = 0.30f + i * 0.05f
                val a0 = swirl * (0.6f + f) + i * 0.9f
                val span = 1.1f + (i % 3) * 0.5f
                val al = (0.10f + 0.10f * abs(sin(t * 3f + i))) * OPAC
                stroke.color = if (i % 2 == 0) col(al, 255, 245, 220, 225, 245, 255)
                               else col(al, 255, 150, 40, 80, 170, 255)
                arc.set(cx - r * f, cy - r * f, cx + r * f, cy + r * f)
                canvas.drawArc(arc, a0 * 57.2958f, span * 57.2958f, false, stroke)
            }

            // ---- glowing layered rim ----
            drawRim(canvas, cx, cy, r, maxR * 0.05f * RIM * 1.9f, col(0.28f * bright * rimA, 255, 110, 20, 20, 110, 230))
            drawRim(canvas, cx, cy, r, maxR * 0.05f * RIM * 1.25f, col(0.50f * bright * rimA, 255, 150, 45, 45, 150, 255))
            drawRim(canvas, cx, cy, r, maxR * 0.05f * RIM * 0.7f, col(0.85f * bright * rimA, 255, 200, 110, 120, 200, 255))
            drawRim(canvas, cx, cy, r, maxR * 0.05f * RIM * 0.32f, col(1.0f * bright * rimA, 255, 248, 225, 225, 248, 255))

            // ---- orbiting rim sparks ----
            val spd = 0.004f * (if (live) 1.6f else 1f)       // energy 0 base
            for (p in parts) {
                p.a += p.sp * spd * dt
                val wob = 1f + 0.05f * sin(t * 3f + p.ph)
                val px = cx + cos(p.a) * r * p.rf * wob
                val py = cy + sin(p.a) * r * p.rf * wob
                val al = min(1f, OPAC + 0.3f) * (0.5f + 0.5f * sin(t * 6f + p.ph)) * bright
                dot.color = if (p.rf > 1.0f) col(al, 255, 240, 210, 220, 245, 255)
                            else col(al, 255, 170, 70, 90, 180, 255)
                canvas.drawCircle(px, py, p.sz * (if (live) 1.5f else 1f) * (0.6f + RIM * 0.4f), dot)
            }
            if (cap != null) {
                text.textSize = min(w, h) * 0.042f
                canvas.drawText(cap, cx, cy + min(w, h) * 0.385f, text)   // the circle ends at 0.30
            }
            canvas.restore()
        }

        private fun drawRim(canvas: Canvas, cx: Float, cy: Float, r: Float, wdt: Float, c: Int) {
            stroke.strokeWidth = maxOf(1f, wdt); stroke.color = c
            canvas.drawCircle(cx, cy, r, stroke)
        }
        private companion object {
            const val FRAME_MS = 26L                              // + the wait for the next refresh = ~30 a second
            val DIM = Color.argb(219, 5, 7, 11)                   // the same everywhere, the page is still faintly there
        }
    }
}