package com.aeonos.portalha

import android.app.*
import android.content.*
import android.graphics.PixelFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import org.eclipse.paho.client.mqttv3.*
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class BridgeService : Service() {

    companion object {
        private const val TAG = "PortalHA"
        private const val CHANNEL = "portal_ha_bridge"
        private const val NOTIF_ID = 1
        private const val MOTION_CLEAR_MS = 5_000L
        // How long a loud sound keeps "enhanced presence" present after the noise
        // stops (people make only intermittent sound, so we bridge the gaps).
        private const val SOUND_PRESENCE_HOLD_MS = 60_000L
        // Android 10+ denies the mic to a background-started assistant, so on wake we
        // bring it to the foreground and wait this long before broadcasting, giving its
        // activity time to resume so its mic-open succeeds. The screen is handed back
        // the instant the assistant grabs the mic, so this is the main lever on how long
        // the assistant is visible — trim with care (too low = assistant hears silence).
        // Measured on the omni: mic-grab lands ~220ms after the broadcast, activity
        // resume ~300-500ms after launch; 300ms keeps the grab just past the resume.
        // If the assistant ever comes up deaf, raise this first (600 was rock solid).
        private const val WAKE_FOREGROUND_MS = 300L
        // Alexa/falcon on A10: our mic must be RELEASED and falcon fully foreground before
        // we fire LISTEN, or falcon captures nothing ("sorry, something went wrong"). Give
        // its activity a longer, safe window to resume + the mic slot to actually free.
        private const val ALEXA_FOREGROUND_MS = 800L
        // Barge-in LISTEN needs only the mic slot to free (falcon is already foreground and
        // resumed), so a much shorter settle than ALEXA_FOREGROUND_MS. Raise if barge-in
        // ever yields "sorry, something went wrong".
        private const val ALEXA_BARGE_LISTEN_MS = 300L
        // Falcon warm-up kick after our app (re)starts: wait for the dashboard to settle,
        // then hold falcon foreground behind the cover just long enough for its voice
        // session to re-establish (its activity launch IS the provisioner's "kick").
        private const val FALCON_WARMUP_DELAY_MS = 12_000L
        private const val FALCON_WARMUP_HOLD_MS = 2_500L
        // How long to keep falcon's output muted around the warm-up turn: long enough to
        // cover the abort, our retry, and any "sorry…" it speaks in between.
        private const val FALCON_WARMUP_MUTE_MS = 9_000L
        // ★KEEP-WARM. Measured 2026-08-02/03: falcon's upload session goes stale after
        // roughly a minute idle — a turn 25 s after the last one is clean, one 100 s later
        // aborts. The abort costs the user their WORDS (the retry recovers falcon's
        // session, but by the time a fresh listen window opens the command has been
        // spoken and thrown away), so it has to be PREVENTED, not recovered from.
        // A deaf, muted LISTEN on this interval keeps the session alive so the real turn
        // captures first time. Gated on presence so an empty room costs nothing.
        private const val ALEXA_KEEPWARM_MS = 45_000L
        private const val ALEXA_KEEPWARM_MUTE_MS = 6_000L
        private const val ALEXA_KEEPWARM_SKIP_MS = 20_000L
        // How long the dashboard snapshot stays up over a keep-warm — long enough to
        // outlast Alexa's listening bar, short enough that a live dashboard barely blinks.
        private const val ALEXA_KEEPWARM_COVER_MS = 7_000L
        // Cold-abort detection: when falcon's SIMActivity has to be COLD-CREATED (first turn
        // after its activity died, e.g. after our app restarts), its first capture opens
        // while the uid is still policy-silenced — the server gets dead air and kills the
        // turn ~200-400ms after LISTEN ("something went wrong"). A TURN_DONE this soon after
        // our LISTEN can't be a real answer, so treat it as the race and re-fire LISTEN once:
        // the activity is warm by then, and the retry also cuts the error speech short.
        private const val ALEXA_COLD_ABORT_WINDOW_MS = 1_500L
        // ★MEASURED ROOT CAUSE (2026-08-01, falcon's own logs during a cold abort):
        //   SPCH-AP_AudioRecorder: Start reading from the audio stream
        //   SPCH-SIM_StreamWriterRunnable: amazon.speech.audio.AudioStreamReader$OverrunException
        //   SPCH-SIM_SimStateMachine: Got ErrorEvent in ListenState -> errorCode GENERIC
        // The mic opens FINE (no silencing race — that earlier theory was wrong, and a
        // 2.5 s pre-LISTEN settle did NOT prevent it). What fails is falcon's UPLOAD of
        // the first utterance: its shm audio buffer overruns while the recognize stream
        // is still being established, so it kills the turn ~200-400 ms in.
        // Nothing on our side can pre-warm that, so we absorb it with a retry LISTEN.
        // ★DO NOT SHORTEN THIS. Measured on-device 2026-08-01: at 80 ms the retry cuts
        // her error speech to "sorr—" but falcon is still tearing the aborted turn down
        // and DROPS the LISTEN — the turn then dies silently, which is far worse than a
        // brief error sound. At 900 ms the retry is accepted and the turn recovers
        // (verified: capture opens, full listen window, clean end). The audible cost is
        // ~290 ms of "sorry, s—" and that is the right trade.
        private const val ALEXA_COLD_RETRY_MS = 900L
        private const val ALEXA_COLD_RETRY2_MS = 1_400L
        private const val ALEXA_COLD_MAX_RETRIES = 2
        // Keep the mute a little past the retry LISTEN so the tail of the apology can't
        // leak through; her real answer arrives seconds later, well clear of this.
        private const val ALEXA_ABORT_MUTE_TAIL_MS = 500L
        // Grace for our logcat reader to surface falcon's ErrorEvent after TURN_DONE.
        private const val ALEXA_ERROR_CHECK_MS = 400L
        // The assistant must sit at baseline (no recording) continuously for this long
        // before we call the conversation done — rides over inter-turn mic releases.
        private const val WAKE_RECLAIM_DEBOUNCE_MS = 2_500L
        // After Alexa finishes a turn AND stops speaking, hold this long before reclaiming —
        // long enough for a multi-turn follow-up (ExpectSpeech) to reopen the mic. The hold
        // is playback-aware: while her voice is audible (see assistantSpeaking()) the
        // countdown doesn't run at all, so a long answer ("tell me a story") can't strand
        // her mid-conversation; the grace starts when the speaker actually goes quiet.
        private const val ALEXA_DIALOG_GRACE_MS = 4_000L
        @Volatile private var crashGuardInstalled = false

        // RTSP self-heal: how long after a (re)start to verify the camera actually
        // opened, how long to ignore our own torn-down camera's freed event, and
        // the foreground auto-retry cap per failure chain (backoff 1s→30s; a
        // return to the app always arms one more try via ensureCamera).
        private const val RTSP_HEALTH_CHECK_MS = 4_000L
        private const val RTSP_OWN_STOP_IGNORE_MS = 3_000L
        private const val RTSP_RECOVER_MAX_ATTEMPTS = 6
        private const val DASHBOARD_RETURN_MS = 90_000L
        // Camera revive (audit bridge-code.0): first check 90 s after the trigger, then every 4 min without an end.
        private const val CAMERA_REVIVE_FIRST_MS = 90_000L
        // fleet (2026-11-20, review b1-05): with the screen OFF the quick dashboard attempts all skip, so the revive goes early.
        private const val CAMERA_REVIVE_DARK_MS = 15_000L
        // Command-thread watchdog (review b1-01): stack dump + self-heal 'failing' after this long in one task.
        private const val CMD_STUCK_DUMP_MS = 90_000L
        private const val CAMERA_REVIVE_REPEAT_MS = 4 * 60_000L
        private const val CAMERA_REVIVE_SLOW_MS = 15 * 60_000L
        // MQTT publisher (audit bridge-code.3).
        private const val PUB_WAIT_MS = 5_000L
        private const val PUB_QUEUE_MAX = 1000
        private const val PIPELINE_WINDOW = 32
        // Publisher thread window with burst_pipeline on (review b1-02).
        private const val PUB_WINDOW = 16

        // ── Telling "the user left" apart from "an app barged in" ─────────────────────
        // Android reports the two IDENTICALLY. Measured with an Alexa announcement
        // (2026-08-28): falcon starts its AriaActivity without FLAG_ACTIVITY_NO_USER_ACTION,
        // so the framework logs `am_pause_activity … userLeaving=true` and calls
        // onUserLeaveHint on us exactly as a real Home press would. Taking that at face value
        // switched auto-return off for the whole announcement.
        // The discriminator is a touch: a person going elsewhere has just tapped or pressed
        // something on OUR panel; an app putting itself in front has not. Backed up by a real
        // Home press, which also broadcasts CLOSE_SYSTEM_DIALOGS reason=homekey.
        private const val USER_LEAVE_TOUCH_MS = 5_000L
        // First check after an untouched steal. Deliberately short: the cost of being in the
        // background is not cosmetic (see noteForegroundStolen).
        private const val STOLEN_RETURN_GRACE_MS = 600L
        // Poll fast. This runs ONLY while something has the front off us, and the interval is
        // pure added latency — at 2 s it was contributing more delay than the hold below.
        private const val STOLEN_RETURN_POLL_MS = 400L
        // How long the intruder must stay quiet before we take the screen back. The thing this
        // has to clear is falcon re-asserting AriaActivity (a second START with
        // REORDER_TO_FRONT) shortly AFTER its announcement audio ends — measured across four
        // real announcements at 455 / 580 / 449 / 419 ms. 1.2 s is a little over twice the
        // worst of those, and lands the return ~1.5 s after she stops talking.
        private const val STOLEN_QUIET_MS = 1_200L
        // ★Ping-pong insurance. Once in testing, falcon took the front back ~0.5 s after we
        // returned — the hold above cannot prevent that, because the assert came after a
        // legitimately quiet gap. So each steal that arrives hard on the heels of our own
        // return lengthens the next hold instead of trading flips with it. Bounded, and reset
        // by any steal that isn't part of a flap.
        private const val STOLEN_REFLAP_MS = 3_000L
        private const val STOLEN_QUIET_STEP_MS = 1_000L
        private const val STOLEN_FLAP_MAX = 3
        // Something that genuinely owns the screen this long isn't a stray announcement.
        // Stop chasing it; a screen-on reclaim or the user will sort it out.
        private const val STOLEN_RETURN_MAX_MS = 120_000L

        // What "shorten the OS screen timeout" sets it to. One minute is what the field report
        // used; long enough not to fight anything, short enough that the OS stops waiting.
        private const val OS_TIMEOUT_SHORT_MS = 60_000

        // Settings.Secure screensaver keys — @hide, so referenced by name.
        private const val DREAM_COMPONENTS = "screensaver_components"
        private const val DREAM_DEFAULT = "screensaver_default_component"

        // Never rewrite the screensaver slot more often than this — bounds a two-app tug-of-war
        // to a slow alternation rather than a hot loop on a Settings key.
        private const val DREAM_RECLAIM_MIN_MS = 5_000L

        // How long after screen-on to keep the wake covered. Long enough for the dashboard to be
        // resumed and drawn, short enough not to feel like a slow wake.
        private const val SLEEP_COVER_REVEAL_MS = 700L

        // Navigate: a timed return is put off while the page is being used - until nobody has
        // touched the screen for this long - rather than pulled out from under a finger.
        private const val NAV_RETURN_TOUCH_GRACE_MS = 15_000L
        // Second look for photos shortly after a navigate woke the screen, in case a slideshow
        // tick raced the hold (it is checked on another thread).
        private const val NAV_PHOTO_RECHECK_MS = 1_500L

        private const val ACTION_SET_CAMERA = "com.aeonos.portalha.SET_CAMERA"
        private const val EXTRA_CAMERA_ON = "camera_on"
        private const val ACTION_SET_ROTATION = "com.aeonos.portalha.SET_ROTATION"
        private const val EXTRA_ROTATION = "rotation"
        private const val ACTION_ENSURE_CAMERA = "com.aeonos.portalha.ENSURE_CAMERA"
        private const val ACTION_BOOTED = "com.aeonos.portalha.BOOTED"
        private const val ACTION_REVIVE = "com.aeonos.portalha.REVIVE"
        private const val HA_STATUS_TOPIC = "homeassistant/status"          // HA's MQTT birth / last will
        // MQTT link (fleet 2026-10-08): reconnect backoff, connect timeout, keepalive, offline-on-stop wait.
        private const val MQTT_BACKOFF_MIN_MS = 5_000L
        private const val MQTT_BACKOFF_MAX_MS = 15_000L
        private const val MQTT_CONNECT_TIMEOUT_S = 10
        private const val MQTT_KEEPALIVE_S = 30
        private const val MQTT_OFFLINE_PUBLISH_WAIT_MS = 1_500L
        private const val REPUBLISH_AFTER_CONNECT_MS = 20_000L
        // fleet (2026-11-20, review b1-08): a full state re-publish at most this often (later HA births are folded into one).
        private const val REPUBLISH_MIN_GAP_MS = 60_000L
        // Main review 11-20: an HA birth (HA restarted / its MQTT client reconnected = it may have lost states) waits only
        // this long behind the previous burst; the 60 s gap stays for every other request.
        private const val REPUBLISH_BIRTH_GAP_MS = 10_000L
        // fleet (2026-11-20, review b1-03): reconnect within 0-1 s after a session that ran at least 10 s.
        private const val MQTT_SHORT_SESSION_MS = 10_000L
        private const val MQTT_QUICK_RETRY_MAX_MS = 1_000L
        private const val ACTION_APPLY_DISPLAY = "com.aeonos.portalha.APPLY_DISPLAY"
        private const val ACTION_APPLY_MEDIA = "com.aeonos.portalha.APPLY_MEDIA"

        // When to put the dashboard up after a boot, and it has to be several tries over a good
        // minute. Measured on a real reboot: the system starts HOME at +0s, we win the front at
        // +28s, the launcher launches us at +31s and then puts ITSELF back at +35s. Whoever
        // asserts last wins, so we simply have to still be asserting after the launcher has
        // finished. This is also what makes the behaviour independent of which launcher is
        // installed — we never rely on its "launch an app at boot" setting, which on Immortal
        // is self-defeating anyway.
        private val BOOT_FRONT_DELAYS_MS = longArrayOf(4_000L, 12_000L, 25_000L, 45_000L, 70_000L)
        // After a sticky restart (process death). Each attempt is a no-op once the dashboard is back.
        private val RESTART_FRONT_DELAYS_MS = longArrayOf(5_000L, 15_000L, 40_000L, 90_000L)
        // Window owners that don't mean "someone chose another app": the home launcher, system UI,
        // Ava's parked keep-alive sliver.
        private val RESTART_FRONT_NEUTRAL_PKGS = setOf(
            "com.immortal.launcher", "com.android.systemui", "android", "com.example.ava",
        )
        private const val ACTION_APPLY_INTERCOM = "com.aeonos.portalha.APPLY_INTERCOM"
        private const val ACTION_TWOWAY_TEST = "com.aeonos.portalha.TWOWAY_TEST"
        private const val EXTRA_TWOWAY_ON = "two_way_on"
        // Live-switch the wake handoff cover style for A/B testing, e.g.:
        //   adb shell am startservice -n com.aeonos.portalha/.BridgeService \
        //     -a com.aeonos.portalha.SET_COVER --es cover snapshot
        private const val ACTION_SET_COVER = "com.aeonos.portalha.SET_COVER"
        private const val EXTRA_COVER = "cover"
        // Reply-channel silence timeout now lives in Prefs.twoWayIdleSecs (slider);
        // the idle check reads it live so slider moves apply to an open channel.

        // Opt-in daily update check: evaluated on an hourly tick (cheap), fires
        // when the persisted due time passes and the screen is on.
        private const val UPDATE_TICK_MS = 3_600_000L
        private const val WIFI_SIGNAL_TICK_MS = 60_000L
        private const val DESKTOP_NIGHT_HOUR = 23
        private const val DESKTOP_FRONT_GRACE_MS = 5_000L
        private const val WIFI_SIGNAL_REFRESH_MS = 600_000L

        // Live reference to the running service so the dashboard UI + the PTT
        // overlay can query peers and drive the intercom directly (low latency,
        // no intent round-trip). Cleared on destroy.
        @Volatile private var instance: BridgeService? = null

        fun intercomPeers(): List<Intercom.Peer> = instance?.intercom?.onlinePeers() ?: emptyList()
        fun intercomBusyName(): String? = instance?.intercom?.busySpeakerName()
        fun intercomTalking(): Boolean = instance?.intercom?.isTalking() == true
        // Whether this Portal can SEND announcements (false when Alexa holds the mic).
        fun intercomCanTransmit(): Boolean = instance?.intercom?.canTransmit() ?: true
        // Returns true if talking actually started (false = busy / no mic / not ready).
        fun intercomStartTalk(target: String?): Boolean = instance?.intercom?.startTalk(target) == true
        fun intercomStopTalk() { instance?.intercom?.stopTalk() }

        // Experimental hands-free 2-way test engine — driven by the temporary toggle in
        // Intercom settings while we verify whether echo behaves on the hardware.
        fun setTwoWayEnabled(context: Context, on: Boolean) =
            context.startForegroundService(Intent(context, BridgeService::class.java)
                .setAction(ACTION_TWOWAY_TEST).putExtra(EXTRA_TWOWAY_ON, on))

        // Fire the assistant hand-off on demand (e.g. the HA dashboard voice button via
        // HaExternalBridge). Reuses the wake flow: brings the assistant up, yields the mic,
        // reclaims it when done. No-op if the service isn't running.
        fun requestAssist(@Suppress("UNUSED_PARAMETER") context: Context) { instance?.fireWakeHandoff() }

        // The YouTube cast screen closed (user long-pressed out, or it died) —
        // sync the DIAL app state so the phone offers a fresh launch next time.
        fun castScreenClosed() { instance?.dialServer?.appRunning = false }

        // YouTube screen (TvAppActivity): its showing / mode / playing / video changed -> HA binary sensor.
        fun youtubeStateChanged() {
            val svc = instance ?: return
            svc.commandExecutor.submit { runCatching { svc.prefs?.let { svc.publishYoutubeState(it) } } }
        }

        // The YouTube screen came to the front (created, or back from a pause): the keep-alive parks Ava
        // next to it (allowed, see keepAliveHost.parkBlocker) and its corner cover now copies that screen.
        fun youtubeInFront() { instance?.keepAlive?.onFrontScreenChanged("youtube in front") }

        // Watch together: the page engine's report / a member's pad play-pause / the screen closing.
        fun watchReport(json: String) { instance?.watch?.onPageReport(json) }
        fun watchPadToggle(): Boolean { val w = instance?.watch ?: return false; if (!w.active) return false; w.padToggle(); return true }
        fun watchScreenClosed() { instance?.watch?.onScreenClosed() }
        fun watchMembers(): List<Pair<String, String>> = instance?.watch?.members() ?: emptyList()
        fun watchSelf(): String = instance?.watch?.let { WatchTogether.slugOf(instance?.prefs?.deviceName ?: "") } ?: ""
        fun watchStartRequest(video: String, portals: List<String>) { instance?.watch?.startRequest(video, portals) }
        fun watchSessionMembers(): List<Pair<String, String>> = instance?.watch?.sessionMembers() ?: emptyList()
        fun watchCloseRequest(portals: List<String>) { instance?.watch?.closeRequest(portals) }

        // The YouTube screen's content moved (a pad key, the pad shown/hidden): re-copy the corner cover.
        fun youtubeFrontChanged() { instance?.keepAlive?.refreshCoverSoon() }

        // Re-evaluate the PTT overlays after a pref/config change.
        fun applyIntercomOverlay(context: Context) =
            context.startForegroundService(Intent(context, BridgeService::class.java)
                .setAction(ACTION_APPLY_INTERCOM))

        // Repaint the floating buttons live (e.g. the transparency slider moved).
        fun intercomOverlayRefresh() { instance?.intercomOverlays?.forEach { it.refresh() } }

        // The dashboard drives overlay visibility — the floating buttons show only
        // while the Portal HA Bridge dashboard is in front, not over other apps.
        @Volatile private var dashboardForeground = false

        // True while the user is deliberately using another app (see
        // DashboardActivity.onUserLeaveHint). Every path that pulls the dashboard to the front
        // must check it, or a Portal being used as a tablet — Netflix, a browser — has the
        // dashboard thrown over the top mid-programme. Cleared the moment the dashboard is
        // genuinely front again, so an actual launcher steal after that still self-heals.
        @Volatile private var userLeftDashboard = false

        // Called from DashboardActivity.onUserLeaveHint — which fires both when someone
        // deliberately walks away from the panel AND when an app launches itself over us.
        // See USER_LEAVE_TOUCH_MS for why those are indistinguishable and how we separate them.
        fun noteUserLeftDashboard() {
            val svc = instance
            val now = System.currentTimeMillis()
            val touchAge = if (svc == null || svc.lastInputMs == 0L) -1L else now - svc.lastInputMs
            val homeAge = if (svc == null || svc.lastHomeKeyMs == 0L) -1L else now - svc.lastHomeKeyMs
            // With no service there is nothing to return the dashboard anyway, so fall back to
            // the cautious reading: assume the person meant it.
            val deliberate = svc == null ||
                touchAge in 0..USER_LEAVE_TOUCH_MS ||
                homeAge in 0..USER_LEAVE_TOUCH_MS
            // Not deliberate: leave userLeftDashboard alone and say nothing more. The pause that
            // follows this hint is what arms the watchdog (see setDashboardForeground), so that
            // one path covers both a steal that bothers to send a hint and one that doesn't.
            if (!deliberate) {
                Log.i(TAG, "dashboard: leave hint with no touch behind it (touch ${touchAge}ms ago) — treating as a steal, not a choice")
                return
            }
            if (!userLeftDashboard) Log.i(TAG, "dashboard: user switched to another app (touch ${touchAge}ms ago, home key ${homeAge}ms ago) — auto-return disabled until they come back")
            userLeftDashboard = true
        }

        fun setDashboardForeground(fg: Boolean) {
            dashboardForeground = fg
            // Assistant keep-alive (Android 9+): a resume may have covered the parked assistant, and
            // the corner cover follows the dashboard (see AvaKeepAlive).
            if (fg) instance?.keepAlive?.onDashboardResumed() else instance?.keepAlive?.onDashboardPaused()
            if (fg) instance?.avaMic?.onDashboardResumed()
            if (fg) { instance?.onDashboardFrontInDesktop(); userLeftDashboard = false; instance?.clearForegroundSteal() }
            // We just lost the front and nothing marked it a deliberate departure. That covers
            // both shapes of steal: an app that sends a leave hint (an Alexa announcement — see
            // noteUserLeftDashboard) and one that sends none at all (a launcher asserting HOME
            // from the background, which pauses us with no hint whatsoever — measured).
            else if (!userLeftDashboard) instance?.noteForegroundStolen()
            instance?.reconcileIntercomOverlays()
        }

        // A touch or key reached the dashboard — restart the photo-frame countdown.
        fun noteUserInteraction() { instance?.lastInteractionMs = System.currentTimeMillis() }

        // Fleet (Portal TV): a remote key while the photos are on screen drives the photos instead of the
        // hidden dashboard (ScreensaverOverlay.onRemoteKey). False = not for the photos, deliver it normally.
        fun screensaverRemoteKey(keyCode: Int): Boolean =
            runCatching { instance?.screensaver?.onRemoteKey(keyCode) ?: false }.getOrDefault(false)

        // Real input only — see DashboardActivity.dispatchTouchEvent for why this can't just
        // read lastInteractionMs. Starts at 0 so a freshly started service correctly believes
        // nobody has touched anything yet.
        fun noteUserInput() { instance?.lastInputMs = System.currentTimeMillis() }

        // A person touched one of OUR windows: the dashboard, the cast screen, a settings screen
        // or one of our overlays (photos, now playing, talk buttons, the reply orb). That is
        // activity for the on-device screen-off timer. It used to be reset only by presence,
        // wakes and HA commands, so the screen could go dark under someone's finger while they
        // were using the dashboard. Called for every touch event, so it must stay this cheap.
        fun noteTouch() {
            lastTouchElapsedMs = SystemClock.elapsedRealtime()
            instance?.lastActivityMs = System.currentTimeMillis()
        }

        // When any of our windows was last touched, on the monotonic elapsedRealtime clock
        // (0 = never). Lets a timed navigate wait for someone to finish using the page, and the
        // knock detector tell a knock on the frame from a tap on the screen.
        @Volatile private var lastTouchElapsedMs = 0L

        // The foreground app changed (reported by ScreenAccessibility). Used to auto-return the
        // dashboard after the Meta Calls flow — see checkCallReturn.
        fun noteForegroundPackage(pkg: String) { instance?.onForegroundPackage(pkg) }

        // The Meta calling flow: its launcher (reached by the HA Calls button), the contacts /
        // dialer UI, and Messenger (the in-call screen). Leaving the dashboard for any of THESE
        // arms the timed return; leaving for anything else is left strictly alone.
        private val CALL_RETURN_PKGS = setOf(
            "com.facebook.alohaapps.launcher",
            "com.facebook.alohaapps.contacts",
            "com.facebook.aloha.app.messenger",
        )
        private const val META_LAUNCHER_PKG = "com.facebook.alohaapps.launcher"
        // How long after the launcher appears to inject the dismiss tap — long enough for its
        // photo home to be drawn and accept the touch, short enough not to be seen as a pause.

        fun start(context: Context) =
            context.startForegroundService(Intent(context, BridgeService::class.java))

        /** True between onCreate and onDestroy of the service in THIS process. */
        @Volatile var serviceAlive = false
            private set

        /**
         * fleet (2026-10-05): the app process can come back WITHOUT this service - Android re-spawns
         * it for our dream (BlankDreamService) or the accessibility service after a crash, and a
         * crashed sticky service is not always restarted (Dining Room / Upstairs Hallway: process
         * alive, no MQTT, no camera, launcher on screen for hours). Any of our components that
         * Android starts on its own calls this: no service in this process = start it, and treat
         * it like a sticky restart (dashboard back when nothing else is in front).
         */
        fun revive(context: Context, why: String) {
            if (serviceAlive) return
            Log.w(TAG, "revive: Bridge service not running in this process ($why) - starting it")
            runCatching {
                context.startForegroundService(Intent(context, BridgeService::class.java).setAction(ACTION_REVIVE))
            }.onFailure { Log.w(TAG, "revive: start failed: ${it.message}") }
        }

        fun startFromBoot(context: Context) =
            context.startForegroundService(Intent(context, BridgeService::class.java)
                .setAction(ACTION_BOOTED))

        fun stop(context: Context) =
            context.stopService(Intent(context, BridgeService::class.java))

        // In-app camera on/off button — same code path as the HA MQTT command.
        fun setCamera(context: Context, on: Boolean) =
            context.startForegroundService(Intent(context, BridgeService::class.java)
                .setAction(ACTION_SET_CAMERA).putExtra(EXTRA_CAMERA_ON, on))

        // Apply a new stream rotation to the live camera without a restart.
        fun setRotation(context: Context, degrees: Int) =
            context.startForegroundService(Intent(context, BridgeService::class.java)
                .setAction(ACTION_SET_ROTATION).putExtra(EXTRA_ROTATION, degrees))

        // Re-acquire the camera if it should be on but was evicted (e.g. another
        // app grabbed it while we were backgrounded). Called on activity resume.
        fun ensureCamera(context: Context) =
            context.startForegroundService(Intent(context, BridgeService::class.java)
                .setAction(ACTION_ENSURE_CAMERA))

        // Re-read presence/screen-timeout prefs and resync (monitor + HA states)
        // without a full service restart. Called from the display settings page.
        fun applyDisplaySettings(context: Context) =
            context.startForegroundService(Intent(context, BridgeService::class.java)
                .setAction(ACTION_APPLY_DISPLAY))

        // Start/stop the speaker roles (DLNA, Sendspin) to match the prefs, without a service
        // restart. Called from the system settings page's MUSIC switches.
        // The Music screen's server field: reconnect the synced player to the new address.
        fun applySendspinServer() {
            val svc = instance ?: return
            Handler(Looper.getMainLooper()).post { svc.restartSendspin() }
        }

        fun applyMediaSettings(context: Context) =
            context.startForegroundService(Intent(context, BridgeService::class.java)
                .setAction(ACTION_APPLY_MEDIA))

        // Latest 0–100 ambient sound level (or -1) — for calibrating the enhanced-
        // presence threshold live in settings.
        fun currentSoundLevel(): Int = instance?.lastSoundLevel ?: -1

        // Latest RAW temperature reading (offset not applied), or null — lets the
        // Sensors screen show what the sensor sees while you set the offset.
        fun currentRawTemp(): Float? = instance?.sensorBridge?.rawTemperature()

        // Latest combined presence (face OR sound), or null if unknown / presence
        // detection is off. Read by the Jarvis tool-provider's get_presence tool.
        fun currentPresence(): Boolean? = instance?.lastPublishedPresence

        fun localIp(): String? = try {
            NetworkInterface.getNetworkInterfaces()
                .asSequence()
                .flatMap { it.inetAddresses.asSequence() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
        } catch (_: Exception) { null }
    }

    private val running = AtomicBoolean(false)
    // fleet (2026-11-20, review b1-07): set first thing in onDestroy - a late task of this instance never starts a stream.
    @Volatile private var destroyed = false

    /**
     * fleet (2026-11-20, review b1-01): a single-thread executor that knows WHAT it runs and since when - every task
     * (MQTT commands and the camera start / stop / restart work alike), so the command-thread watchdog sees a camera call
     * that never returns too. A submit after shutdown (a delayed lambda of a destroyed service) is logged and dropped
     * instead of throwing RejectedExecutionException on the main thread (= app crash, review b1-07).
     */
    private class WatchedExecutor(private val name: String) {
        @Volatile var thread: Thread? = null
            private set
        @Volatile var busySince = 0L      // elapsedRealtime the running task started; 0 = idle
            private set
        @Volatile var busyLabel = ""
            private set
        private val ex = Executors.newSingleThreadExecutor { r -> Thread(r, name).also { it.isDaemon = true; thread = it } }

        fun submit(label: String = "internal task", task: () -> Unit): java.util.concurrent.Future<*>? = try {
            ex.submit(Runnable {
                busyLabel = label; busySince = android.os.SystemClock.elapsedRealtime()
                try { task() } finally { busySince = 0L }
            })
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "$name: '$label' dropped - the executor is stopped"); null
        }

        fun busyMs(): Long = busySince.let { if (it == 0L) 0L else android.os.SystemClock.elapsedRealtime() - it }
        fun shutdownNow() { ex.shutdownNow() }
        fun awaitTermination(ms: Long): Boolean =
            runCatching { ex.awaitTermination(ms, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    // Paho's callback thread must never block: a synchronous publish() from inside
    // messageArrived deadlocks the client — QoS 0 token completion is dispatched by
    // that same callback thread. All inbound commands run on this executor instead.
    private val commandExecutor = WatchedExecutor("portal-ha-cmd")
    // fleet (2026-11-20, review b1-01): control/set and selfheal/set always run here, so 'status' and 'restart_service'
    // still answer while the command thread hangs (restart_stream hands its camera work to the command thread).
    private val controlExecutor = WatchedExecutor("portal-ha-control")
    @Volatile private var mqtt: MqttClient? = null
    @Volatile private var mqttThread: Thread? = null
    @Volatile private var prefs: Prefs? = null

    // Screen + audio
    private var screenReceiver: BroadcastReceiver? = null
    private var audioReceiver: BroadcastReceiver? = null
    private var alexaTurnDoneReceiver: BroadcastReceiver? = null
    private var debugWakeReceiver: BroadcastReceiver? = null
    private var debugCallReceiver: BroadcastReceiver? = null
    private var debugAudioReceiver: BroadcastReceiver? = null
    private var debugUpdateReceiver: BroadcastReceiver? = null
    private var debugOwwReceiver: BroadcastReceiver? = null
    private var debugScreenReceiver: BroadcastReceiver? = null
    private var debugScreensaverReceiver: BroadcastReceiver? = null
    private var debugConfigReceiver: BroadcastReceiver? = null
    private var debugCallReturnReceiver: BroadcastReceiver? = null
    private var debugTapReceiver: BroadcastReceiver? = null
    private var debugNavigateReceiver: BroadcastReceiver? = null
    private var sensorBridge: SensorBridge? = null
    private var soundMonitor: SoundMonitor? = null
    private var dialServer: DialServer? = null
    private var dlnaRenderer: DlnaRenderer? = null
    private var nowPlayingOverlay: NowPlayingOverlay? = null
    private var sendspinPlayer: SendspinPlayer? = null
    // Music-Assistant-truth poller (see MaControl.poll): owns the overlay whenever HA can tell us
    // what's really playing, because the DLNA renderer goes blind under MA's flow mode.
    @Volatile private var maPollRunning = false
    @Volatile private var maDriving = false
    @Volatile private var maTrackKey = ""
    @Volatile private var maPlaying = false
    @Volatile private var maPosBaseMs = 0
    @Volatile private var maPosBaseAt = 0L
    @Volatile private var maPosStamp = ""
    @Volatile private var maDurationMs = 0
    @Volatile private var maIdlePolls = 0
    // Sendspin now-playing: pushed to us, so no polling and no separate artwork fetch.
    @Volatile private var sendspinDriving = false
    @Volatile private var ssTrackKey = ""
    @Volatile private var ssPlaying = false
    @Volatile private var ssPosBaseMs = 0
    @Volatile private var ssPosBaseAt = 0L
    @Volatile private var ssDurationMs = 0
    @Volatile private var ssProgressSeq = -1
    @Volatile private var ssLastTrack: SendspinPlayer.Track? = null
    // True while a call / Alexa turn / the intercom owns the speaker and the screen.
    @Volatile private var systemAudioActive = false
    @Volatile private var dlnaTrackKey = ""     // "title|artist" of the track the overlay shows
    private var twoWay: TwoWayEngine? = null
    private var twoWayOrb: AnnounceOrbOverlay? = null
    @Volatile private var twoWayChannelOpen = false
    @Volatile private var lastTwoWayActivityMs = 0L
    private var wakeDetector: WakeWordDetector? = null
    private var startedWakePhrase: String? = null   // phrase the live recognizer was built with
    private var voiceAnnounce: VoiceAnnounce? = null
    @Volatile private var bridgeIntercomOff = false   // review b1-09 (toggle intercom_off), set in onCreate
    private var receiveOrb: AnnounceOrbOverlay? = null

    // Portal-to-Portal intercom (audio-only push-to-announce) + optional overlays.
    private var intercom: Intercom? = null
    private val intercomOverlays = mutableListOf<IntercomOverlay>()
    private var deleteTarget: DeleteTargetOverlay? = null
    private var movingCount = 0                 // talk buttons currently in move mode
    private var shownOverlaySignature: String? = null   // config the live overlays were built from
    @Volatile private var lastVolumePercent = -1
    @Volatile private var lastVolumeMuted = false
    @Volatile private var lastBrightnessPercent = -1

    // Camera
    private var cameraStream: CameraStream? = null
    private var rtspStreamer: RtspStreamer? = null
    // Fleet: Meta smart-camera framing (fixed full field instead of the AI cameraman's zoom).
    private var smartCamera: SmartCamera? = null
    private val mediaKeepAlive = MediaKeepAlive()
    private var cameraOverlay: View? = null
    private val motionDetector = MotionDetector()
    @Volatile private var cameraActive = false
    @Volatile private var lastMotionMs = 0L
    @Volatile private var motionPublished = false

    // Recover the RTSP stream when a Portal CALL grabs Camera 0 and later frees it.
    // The call yanks the camera surface (stream goes dead, "Broken pipe") but our
    // isStreaming stays true. When OUR front camera becomes available again while
    // we still think we're streaming, that means we lost it → restart to recover.
    private var frontCameraId: String? = null
    @Volatile private var rtspNeedsRestart = false
    // Whether ANYONE currently holds Camera 0 (availability callback state). While
    // RTSP streams it should be us; "streaming" with the camera free = dead stream.
    @Volatile private var frontCamInUse = false
    @Volatile private var lastRtspStartMs = 0L
    @Volatile private var lastRtspDeadMs = 0L
    @Volatile private var rtspRecoverAttempts = 0
    private val cameraAvailabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            if (cameraId != frontCameraId) return
            frontCamInUse = false
            // Our front camera went free while we still think we're streaming → a
            // call took it. DON'T restart here: we're backgrounded (call just ended)
            // and Android blocks opening the camera from the background. Flag it and
            // recover on the next return to the app (ensureCamera → foreground).
            // Freed events within a few seconds of our own (re)start are the close
            // of the stream we just tore down arriving late — those must NOT set the
            // flag (they faked a "call took the camera" and cascaded restarts).
            if (rtspStreamer?.isStreaming == true &&
                System.currentTimeMillis() - lastRtspStartMs > RTSP_OWN_STOP_IGNORE_MS) {
                Log.i(TAG, "camera $cameraId freed while streaming — stream dead")
                onRtspStreamDead("camera taken")
            }
        }
        override fun onCameraUnavailable(cameraId: String) {
            if (cameraId == frontCameraId) frontCamInUse = true
        }
    }

    // Stranded-dashboard auto-return. A launcher self-promotion (observed on the
    // omni: com.immortal.launcher takes the front on its own) backgrounds the app
    // and A10 evicts our camera. On a Portal whose presence keeps the screen on,
    // no activity resume ever comes — the stream stayed dead for hours until a
    // human or HA intervened. When the stream is flagged dead while we're not in
    // front, bring the dashboard back after a grace period, unless the Portal is
    // genuinely mid-something (call, cast, Alexa turn/playback — then re-check).
    // Screen off is left alone: the next screen-on resume heals by itself.
    private val dashboardReturn = Runnable {
        val p = prefs
        when {
            !rtspNeedsRestart || dashboardForeground -> {}   // healed or already back
            p == null || !p.cameraServiceEnabled || !p.cameraOn || !p.streamEnabled -> {}
            // Screen dark: don't act (never wake the room), but KEEP polling — a
            // screen-on resumes the LAUNCHER when it stole the front, not us, so
            // dropping here left the stream dead until a human intervened.
            !screenOn -> scheduleDashboardReturn()
            // ★The user is in another app on purpose. Recovery is for a stranded panel, not for
            // overriding someone watching Netflix — and the camera can't open from the
            // background anyway, so returning would not even heal the stream. Keep polling so
            // this resumes working the moment they come back and something really does steal it.
            userLeftDashboard -> scheduleDashboardReturn()
            inCall || micYieldedForWake || TvAppActivity.isShowing() || falconPlaying() ->
                scheduleDashboardReturn()                    // busy — check again later
            else -> {
                Log.i(TAG, "stream dead in background — returning dashboard to front")
                bringDashboardToFront()                      // resume → ensureCamera recovers
            }
        }
    }
    private fun scheduleDashboardReturn() {
        wakeHandler.removeCallbacks(dashboardReturn)
        wakeHandler.postDelayed(dashboardReturn, DASHBOARD_RETURN_MS)
    }

    // ── An app took the front and nobody asked it to ───────────────────────────────
    // Set by noteUserLeftDashboard when the departure had no touch behind it. The known
    // culprits are an Alexa announcement (falcon's AriaActivity, rendered black when the
    // announcement has no visual) and a launcher firing its own HOME intent.
    //
    // ★Why this is worth chasing rather than tolerating: on Android 10 a uid that is not
    // foreground has its recorder SILENCED — measured during an announcement as
    // "AudioPolicyService … onUidForeground() silencing for 10130 -> 0" the instant falcon's
    // card appeared, and back to 1 only when it closed itself 34.7 s later. For that whole
    // window our AudioRecord was fed digital silence, so the wake word could not fire and the
    // Portal could not hear "alexa" at all. Nobody can opt out either: even falcon fails the
    // check for Meta's RECORD_AUDIO_PRIVILEGED. Being foreground IS the microphone, so
    // returning the dashboard is what makes the Portal able to listen again — not decoration.
    //
    // We still wait for the intruder to finish, because interrupting an announcement to fix
    // an announcement would be silly. See STOLEN_QUIET_MS for why "finished" needs a hold.
    @Volatile private var foregroundStolenMs = 0L
    @Volatile private var stolenQuietSinceMs = 0L
    @Volatile private var stolenLogged = false
    // When we last took the screen back, and how many steals in a row have landed right on top
    // of one of those returns — see STOLEN_REFLAP_MS.
    @Volatile private var stolenReturnedMs = 0L
    @Volatile private var stolenFlaps = 0
    // Set by the CLOSE_SYSTEM_DIALOGS receiver; only a genuine Home press produces it, which
    // covers the one deliberate departure that reaches us without touching our window first.
    @Volatile private var lastHomeKeyMs = 0L

    // Last REAL touch or key on the dashboard (dispatchTouchEvent/dispatchKeyEvent), as opposed
    // to lastInteractionMs, which Android also stamps on the way out of the activity.
    @Volatile private var lastInputMs = 0L

    // ── Auto-return from the Meta Calls flow ───────────────────────────────────────
    // The current foreground package (from ScreenAccessibility) and, while we are sitting in a
    // calling app with no call, when that idle stretch began. bringDashboardToFront fires once
    // it has lasted callReturnMinutes. A call in progress, or moving to any non-calling app,
    // resets the arm — so a real call is never interrupted and an app the user actually chose
    // (a browser, Netflix) is never overridden.
    @Volatile private var foregroundPkg: String? = null
    @Volatile private var callReturnArmedMs = 0L
    // Test hook: DEBUG_CALL_RETURN --ei secs N overrides the minutes pref with N seconds so the
    // return can be exercised without waiting three minutes. 0 = use the pref.
    @Volatile private var callReturnDebugSecs = 0

    private fun onForegroundPackage(pkg: String) {
        if (pkg == foregroundPkg) return
        val prev = foregroundPkg
        foregroundPkg = pkg
        // Re-evaluate immediately so leaving a calling app (or a call starting) resets the arm
        // without waiting for the next 15 s tick. Routed through timeoutHandler so every
        // checkCallReturn runs on the one thread — no race on callReturnArmedMs with the tick.
        timeoutHandler.post { runCatching { checkCallReturn() } }
        // Meta's launcher just came to the front (we only ever reach it via the Calls button —
        // Home is Immortal). It opens on its photo home, which takes one tap to reveal the Calls
        // tiles; inject that tap so the user lands straight on the tiles. Only on the transition
        // INTO the launcher, so we never tap twice or interfere once they're on the tiles.
        if (pkg == META_LAUNCHER_PKG && prev != META_LAUNCHER_PKG &&
            prefs?.autoDismissCallScreensaver == true) {
            scheduleCallScreensaverTap()
        }
    }

    // One tap, a beat after the launcher home is up, to clear its idle "dream" face (clock on a
    // dark/photo background) and land on the Calls tiles. ★The spot must be SCREEN CENTRE:
    // verified on-device that a top-of-screen tap does NOT dismiss the cold dream face (it just
    // sat on the clock), while a centre tap does. Centre is also safe if the home ever comes up
    // already past the dream — it falls in the empty gap between the favourites row and the
    // app-shortcuts card, so it launches nothing.
    // Dismiss the launcher's idle "dream" face (clock on a photo/abstract background) with a
    // centre tap so we land on the Calls tiles. ★It has to be a RETRY BURST, not one tap:
    // verified on-device that a COLD launcher only accepts the dismiss once it has finished
    // loading — an early tap is swallowed (the face just sits there), while the same tap lands
    // cleanly several seconds later. A warm launcher dismisses on the first tap. So we tap
    // centre repeatedly over a window; once the tiles are up every further centre tap falls in
    // the empty gap between the favourites row and the app-shortcuts card and launches nothing,
    // and the foregroundPkg guard stops the burst the moment the launcher is no longer in front.
    private val callTapDelaysMs = longArrayOf(900, 2000, 3500, 5500, 8000, 11000)

    private fun scheduleCallScreensaverTap() {
        callTapDelaysMs.forEachIndexed { i, d -> tapLauncherCentre(d, "${i + 1}/${callTapDelaysMs.size}") }
    }

    private fun tapLauncherCentre(delayMs: Long, which: String) {
        wakeHandler.postDelayed({
            if (foregroundPkg != META_LAUNCHER_PKG) return@postDelayed   // left the launcher — stop
            val svc = ScreenAccessibility.instance ?: run {
                Log.w(TAG, "calls: no accessibility service to dismiss the launcher screensaver")
                return@postDelayed
            }
            Log.i(TAG, "calls: dismissing launcher dream face — centre tap $which")
            svc.tapFraction(0.5f, 0.5f)
        }, delayMs)
    }

    // A voice/video call is live. Reuses the same signal HA sees (USAGE_VOICE_COMMUNICATION
    // playback from another uid — falcon/Messenger), plus the audio mode for the ring/connect
    // window before any audio is flowing. Either one means "do not pull the screen away".
    private fun callInProgress(): Boolean {
        if (inCall) return true
        val am = getSystemService(AudioManager::class.java) ?: return false
        val mode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        return mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_IN_CALL
    }

    // Come back to the dashboard a set time after the user went to make a call and then left the
    // calling app idle. Runs on the 15 s tick and whenever the foreground app changes.
    private fun checkCallReturn() {
        val p = prefs ?: return
        val windowMs = if (callReturnDebugSecs > 0) callReturnDebugSecs * 1000L
            else p.callReturnMinutes * 60_000L
        if (windowMs <= 0L) { callReturnArmedMs = 0L; return }        // feature off
        if (dashboardForeground) { callReturnArmedMs = 0L; return }   // already home
        val fg = foregroundPkg
        // Not in the calling flow — the user is on the home screen or in some other app they
        // chose. Leave it entirely alone (this is the "don't yank Netflix" rule).
        if (fg == null || fg !in CALL_RETURN_PKGS) { callReturnArmedMs = 0L; return }
        // Mid-call (or ringing/connecting): hold, and restart the idle countdown so the return
        // only ever happens well after the call is over.
        if (callInProgress()) { callReturnArmedMs = 0L; return }
        val now = System.currentTimeMillis()
        if (callReturnArmedMs == 0L) {
            callReturnArmedMs = now
            Log.i(TAG, "calls: in ${fg} with no call — will return to dashboard in ${windowMs / 1000}s if it stays idle")
            return
        }
        if (now - callReturnArmedMs < windowMs) return
        Log.i(TAG, "calls: calling app idle ${(now - callReturnArmedMs) / 1000}s — returning to dashboard")
        callReturnArmedMs = 0L
        bringDashboardToFront()
    }

    // How many of OUR activities are resumed. Process-wide via the Application callbacks, so it
    // covers every settings screen without each one having to report in.
    @Volatile private var ourActivitiesResumed = 0
    // Of those, the ones that are a real screen other than the dashboard (settings, the cast
    // receiver, the update prompt) - the keep-alive never parks over one of them.
    @Volatile private var otherScreensResumed = 0
    @Volatile private var otherScreenSinceMs = 0L
    private val ourActivityWatch = object : android.app.Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(a: android.app.Activity) {
            ourActivitiesResumed++
            if (a !is DashboardActivity && a !is AvaKeepAliveActivity && a !is TvAppActivity) {
                // fleet (2026-11-22 pm): when a screen came up - the idle close counts from here too (b5-08 fix).
                if (otherScreensResumed == 0) otherScreenSinceMs = SystemClock.elapsedRealtime()
                otherScreensResumed++
            }
            // Settings screens and the like have no touch hook of their own; the dashboard and the
            // cast screen do (dispatchTouchEvent), so they're left alone.
            if (a !is DashboardActivity && a !is TvAppActivity) runCatching { noteTouchesOn(a.window) }
        }
        override fun onActivityPaused(a: android.app.Activity) {
            if (ourActivitiesResumed > 0) ourActivitiesResumed--
            if (a !is DashboardActivity && a !is AvaKeepAliveActivity && a !is TvAppActivity && otherScreensResumed > 0) otherScreensResumed--
        }
        override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
        override fun onActivityStarted(a: android.app.Activity) {}
        override fun onActivityStopped(a: android.app.Activity) {}
        override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
        override fun onActivityDestroyed(a: android.app.Activity) {}
    }

    // Route a window's touches past noteTouch() on their way in. Wrapping the Window.Callback
    // covers every screen in one place instead of an override in each settings activity; the
    // wrapper forwards everything else untouched, and is only ever applied once per window.
    private fun noteTouchesOn(w: android.view.Window?) {
        val cb = w?.callback ?: return
        if (cb is TouchNotingCallback) return
        w.callback = TouchNotingCallback(cb)
    }

    private class TouchNotingCallback(private val inner: android.view.Window.Callback) :
        android.view.Window.Callback by inner {
        override fun dispatchTouchEvent(event: android.view.MotionEvent?): Boolean {
            BridgeService.noteTouch()
            return inner.dispatchTouchEvent(event)
        }
    }

    private fun noteForegroundStolen() {
        if (foregroundStolenMs != 0L) return          // already watching this one
        // The screen going to sleep pauses the dashboard too, and that is not a steal — without
        // this every single sleep would arm a watch and log about it. Nothing is lost: a steal
        // that happens in the dark is picked up by reclaimForeground() on the next screen-on.
        if (!screenOn) return
        val now = System.currentTimeMillis()
        // Straight back on top of our own return: whatever this is wants the screen more than
        // the quiet hold can tell. Give it longer each time rather than trading flips.
        stolenFlaps = if (stolenReturnedMs != 0L && now - stolenReturnedMs <= STOLEN_REFLAP_MS)
            minOf(stolenFlaps + 1, STOLEN_FLAP_MAX) else 0
        if (stolenFlaps > 0) {
            Log.i(TAG, "dashboard: taken again ${now - stolenReturnedMs}ms after we came back — waiting ${stolenQuietHoldMs()}ms for quiet this time")
        }
        foregroundStolenMs = now
        stolenQuietSinceMs = 0L
        // Deliberately silent. The screen going off pauses us BEFORE ACTION_SCREEN_OFF arrives
        // (measured — the guard above misses it), so arming is not yet evidence of anything;
        // the first poll says whether this is a real steal, and logs there.
        stolenLogged = false
        wakeHandler.removeCallbacks(stolenReturn)
        wakeHandler.postDelayed(stolenReturn, STOLEN_RETURN_GRACE_MS)
    }

    /** Quiet the intruder must hold, stretched while it keeps grabbing the front straight back. */
    private fun stolenQuietHoldMs(): Long =
        STOLEN_QUIET_MS + stolenFlaps * STOLEN_QUIET_STEP_MS

    private fun clearForegroundSteal() {
        if (foregroundStolenMs == 0L) return
        foregroundStolenMs = 0L
        stolenQuietSinceMs = 0L
        wakeHandler.removeCallbacks(stolenReturn)
    }

    private val stolenReturn = object : Runnable {
        override fun run() {
            val started = foregroundStolenMs
            if (started == 0L) return
            // Back on our own — whatever it was let go, or a screen-on reclaim beat us to it.
            // Must CLEAR, not just return: leaving the timestamp set would make every later
            // steal a no-op at the "already watching this one" guard.
            if (dashboardForeground) { clearForegroundSteal(); return }
            val now = System.currentTimeMillis()
            if (now - started >= STOLEN_RETURN_MAX_MS) {
                Log.i(TAG, "dashboard: whatever took the front is still busy after ${STOLEN_RETURN_MAX_MS / 1000}s — leaving it be")
                clearForegroundSteal()
                return
            }
            // One of our OWN screens is up — settings, the cast receiver. Nothing was stolen,
            // and dragging the dashboard over a settings page the user is reading would be its
            // own bug. Checked here rather than at arming time because the outgoing pause
            // arrives before the incoming resume, so the count is briefly zero in between.
            if (ourActivitiesResumed > 0) {
                Log.i(TAG, "dashboard: another of our own screens is up ($ourActivitiesResumed) — nothing was stolen")
                clearForegroundSteal(); return
            }
            // Screen dark: there is no black screen to fix and no reason to light the room.
            // The screen-on reclaimForeground() covers this now that a steal no longer marks
            // the departure deliberate, so hand it over rather than poll in the dark.
            if (!screenOn) { clearForegroundSteal(); return }
            // Past the cancels, so this really is something sitting on top of us uninvited.
            if (!stolenLogged) {
                stolenLogged = true
                Log.i(TAG, "dashboard: lost the front with nobody asking — returning once it goes quiet")
            }
            // Otherwise the usual "is the Portal mid-something real" list, plus Alexa's own
            // voice and mic so an announcement is never cut off half-spoken.
            val busy = inCall || TvAppActivity.isShowing() || micYieldedForWake ||
                assistantSpeaking() || assistantRecording() || falconPlaying()
            if (busy) {
                stolenQuietSinceMs = 0L
                wakeHandler.postDelayed(this, STOLEN_RETURN_POLL_MS)
                return
            }
            if (stolenQuietSinceMs == 0L) stolenQuietSinceMs = now
            if (now - stolenQuietSinceMs < stolenQuietHoldMs()) {
                wakeHandler.postDelayed(this, STOLEN_RETURN_POLL_MS)
                return
            }
            Log.i(TAG, "dashboard: front was taken ${now - started}ms ago and has been quiet ${now - stolenQuietSinceMs}ms — coming back")
            stolenReturnedMs = now
            clearForegroundSteal()
            bringDashboardToFront()
        }
    }

    // start()/startStream() report success even when Android refused the camera
    // (A10 blocks opening from the background) — the encoder then never produces
    // video and clients get "video info is null" forever. Verify a few seconds
    // after every (re)start that Camera 0 is actually held; if not, the stream is
    // dead and must be flagged for recovery.
    private val rtspHealthCheck = Runnable {
        if (rtspStreamer?.isStreaming == true && !frontCamInUse) {
            Log.w(TAG, "rtsp health check: streaming but camera 0 never opened")
            onRtspStreamDead("camera not open")
        }
    }

    // Call after every RTSP (re)start attempt.
    // "WxH" (even, 160..1920 x 160..1440) -> pair; anything else -> null (model default).
    private fun parseStreamSize(s: String): Pair<Int, Int>? {
        val m = Regex("^(\\d{3,4})x(\\d{3,4})$").find(s.trim().lowercase()) ?: return null
        val w = m.groupValues[1].toInt(); val h = m.groupValues[2].toInt()
        if (w % 2 != 0 || h % 2 != 0 || w !in 160..1920 || h !in 160..1440) return null
        return w to h
    }

    private fun cameraViewTopic(deviceId: String) = "portal/$deviceId/config/camera_view/set"
    // Remote display density (DisplayDensity, fleet 2026-10-22): '<dpi>', '<dpi>!', 'reset', 'status'. MQTT/adb only.
    private fun displayDensityTopic(deviceId: String) = "portal/$deviceId/config/display_density/set"
    private fun displayDensityStatusTopic(deviceId: String) = "portal/$deviceId/config/display_density/status"

    private fun handleDisplayDensityCommand(payload: String, p: Prefs) {
        val line = DisplayDensity.handle(this, payload)
        if (line.isEmpty()) return
        publishRaw(displayDensityStatusTopic(p.deviceId), line, 0, retained = false)
        // A new density re-lays out every window: let the keep-alive re-measure its sliver / cover / guard.
        if (line.contains("applied live") || line.contains("cleared live")) {
            wakeHandler.postDelayed({ runCatching { keepAlive?.selfHealRepark() } }, 6_000L)
            wakeHandler.postDelayed({ Log.i(TAG, DisplayDensity.status(this)) }, 8_000L)
        }
    }

    private fun cameraViewStatus(p: Prefs): String =
        "cameraview: size=${p.streamSize.ifEmpty { "default" }} " +
            (smartCamera?.status() ?: "smartcamera: unavailable (no aiservice)")

    // Fleet camera view (MQTT portal/<id>/config/camera_view/set, not an HA entity; or DEBUG_CONFIG
    // --es cameraView): "wide" (fixed full field, default) | "auto" (Meta AI framing) |
    // "fixed:x,y,scale" | "size:WxH" ("size:" = model default; restarts the stream) | "status".
    private fun handleCameraViewCommand(payload: String, p: Prefs) {
        val cmd = payload.trim()
        val lc = cmd.lowercase()
        when {
            lc == "wide" || lc == "auto" -> {
                p.smartCamera = lc
                smartCamera?.configure(lc)
            }
            lc.startsWith("fixed") -> {
                val v = lc.substringAfter(":", "").split(',').mapNotNull { it.trim().toFloatOrNull() }
                if (v.size == 3) { p.smartCameraX = v[0]; p.smartCameraY = v[1]; p.smartCameraScale = v[2] }
                p.smartCamera = "fixed"
                smartCamera?.configure("fixed", p.smartCameraX, p.smartCameraY, p.smartCameraScale)
            }
            lc.startsWith("size") -> {
                val raw = lc.substringAfter(":", "").trim()
                val size = parseStreamSize(raw)
                val newVal = if (size != null) "${size.first}x${size.second}" else ""
                if (raw.isNotEmpty() && size == null) Log.w(TAG, "cameraview: bad size '$raw' (WxH, even) - using the default")
                if (newVal != p.streamSize) {
                    p.streamSize = newVal
                    commandExecutor.submit {
                        rtspStreamer?.let {
                            it.sizeOverride = parseStreamSize(p.streamSize)
                            if (it.isStreaming) restartStream(it, "camera view size")
                        }
                    }
                }
            }
            lc != "status" -> Log.w(TAG, "cameraview: unknown command '$cmd'")
        }
        Log.i(TAG, cameraViewStatus(p))
    }

    // ── Camera encoder (fleet 2026-11-15, net diet) ─────────────────────────────
    // MQTT portal/<id>/config/camera_encoder/set (not an HA entity; or DEBUG_CONFIG --es cameraEncoder):
    //   JSON, any subset: {"fps":10,"bitrate":1200000,"iframe_s":2,"mode":"cbr"|"vbr"}  -> persisted, ONE stream restart
    //   "status" -> reply only;  "reset" -> the defaults (10 fps, 1.2 Mbit/s, 2 s, vbr requested, both toggles off)
    //   fleet (2026-12-23): fps is a REAL limit now (FrameGate) and fps / bitrate change live, without a stream restart
    //   (iframe_s: one restart). "boost_s": 1..600 with fps / bitrate = only for that long (never below the stored values,
    //   not stored); 0 ends it. The laptop's live-rate service renews it while somebody watches in Home Assistant / Frigate.
    //   A second machine that plays the stream straight from the Portal (video call) gets 30 pictures/s by itself.
    //   Opt-in toggle, default false = old behaviour:
    //     "batch_flush": true|false  RTSP TCP: flush when the queue drains instead of per packet - live, no restart
    // Reply (not retained) on portal/<id>/config/camera_encoder/status. Ranges: fps 5..30, bitrate 100000..6000000,
    // iframe_s 1..10. 'vbr' is stored but RootEncoder 2.4.6 configures CBR whenever the codec supports it: the reply
    // names the effective mode.
    // fleet (2026-11-21, review a3-02): RTSP login. Payload JSON {"user":"..","password":".."} | "off" | "status".
    // Reply on .../rtsp_auth/status: 'rtspauth: on user=<u>' / 'off' (never the password). One stream restart on change.
    private fun rtspAuthTopic(deviceId: String) = "portal/$deviceId/config/rtsp_auth/set"
    private fun rtspAuthStatusTopic(deviceId: String) = "portal/$deviceId/config/rtsp_auth/status"
    private fun rtspAuthLine(p: Prefs, note: String) =
        "rtspauth: ${if (p.rtspUser.isNotEmpty() && p.rtspPassword.isNotEmpty()) "on user=${p.rtspUser}" else "off"} " +
            "running=${rtspStreamer?.let { if (it.authOn) "login" else "open" } ?: "none"}${if (note.isNotEmpty()) " | $note" else ""}"

    private fun handleRtspAuthCommand(payload: String, p: Prefs) {
        val cmd = payload.trim()
        var note = ""; var changed = false
        when {
            cmd.equals("status", true) || cmd.isEmpty() -> {}
            cmd.equals("off", true) -> { changed = p.rtspUser.isNotEmpty() || p.rtspPassword.isNotEmpty(); p.rtspUser = ""; p.rtspPassword = ""; note = "login removed" }
            cmd.startsWith("{") -> {
                val o = runCatching { org.json.JSONObject(cmd) }.getOrNull()
                val u = o?.optString("user", "")?.trim() ?: ""; val pw = o?.optString("password", "") ?: ""
                if (u.isEmpty() || pw.length < 12 || u.contains(':')) note = "refused: needs user (no ':') + password (12+ chars)"
                else { changed = u != p.rtspUser || pw != p.rtspPassword; p.rtspUser = u; p.rtspPassword = pw; note = if (changed) "login set" else "unchanged" }
            }
            else -> note = "refused: JSON {user,password} | off | status"
        }
        if (changed) {
            commandExecutor.submit {
                rtspStreamer?.let {
                    it.authUser = p.rtspUser; it.authPassword = p.rtspPassword
                    if (it.isStreaming) restartStream(it, "rtsp login changed")
                }
                val line = rtspAuthLine(p, "$note (stream restarted once)")
                Log.i(TAG, line)
                publishRaw(rtspAuthStatusTopic(p.deviceId), line, 0, retained = false)
            }
        } else {
            val line = rtspAuthLine(p, note)
            Log.i(TAG, line)
            publishRaw(rtspAuthStatusTopic(p.deviceId), line, 0, retained = false)
        }
    }

    // fleet (2026-11-22, Main / speed agent): portal/<id>/photos/hold, payload = seconds (1..300) or 0/off. While it runs the
    // photo screensaver does not start (idle timer, wake-to-photos); HA refreshes it every 30 s while the wall's camera
    // counts a person / dog, so it ends by itself ~90 s after the last refresh. Not retained. Already-shown photos stay.
    @Volatile private var photoHoldUntilMs = 0L
    private fun photoHoldTopic(deviceId: String) = "portal/$deviceId/photos/hold"
    private fun handlePhotoHold(payload: String) {
        val v = payload.trim().lowercase()
        val s = if (v == "off") 0 else v.toIntOrNull()?.coerceIn(0, 300) ?: return
        val before = photoHoldUntilMs
        photoHoldUntilMs = if (s == 0) 0L else System.currentTimeMillis() + s * 1000L
        if ((before > System.currentTimeMillis()) != (photoHoldUntilMs > System.currentTimeMillis()))
            Log.i(TAG, "screensaver: photo hold ${if (s == 0) "ended" else "for $s s (someone in view)"}")
    }

    private fun cameraEncoderTopic(deviceId: String) = "portal/$deviceId/config/camera_encoder/set"
    private fun cameraEncoderStatusTopic(deviceId: String) = "portal/$deviceId/config/camera_encoder/status"
    @Volatile private var boostUntilMs = 0L
    private var boostFps = 0
    private var boostBitrate = 0
    private val boostOn get() = boostUntilMs > android.os.SystemClock.elapsedRealtime()
    @Volatile private var viewerBoost = false
    private val viewerOff = Runnable { viewerBoost = false; commandExecutor.submit { prefs?.let { applyEncoderNow(it) } } }
    /** Main thread: a client started or stopped playing. */
    private fun onRtspViewers() {
        val more = (rtspStreamer?.playingHosts() ?: 0) > 1
        if (more) {
            wakeHandler.removeCallbacks(viewerOff)
            if (!viewerBoost) { viewerBoost = true; commandExecutor.submit { prefs?.let { applyEncoderNow(it) } } }
        } else if (viewerBoost) { wakeHandler.removeCallbacks(viewerOff); wakeHandler.postDelayed(viewerOff, 5_000L) }
    }
    private val boostEnd = Runnable { commandExecutor.submit { prefs?.let { applyEncoderNow(it) } } }
    private fun encFps(p: Prefs) = p.streamFps.coerceIn(5, 30).let { if (boostOn) maxOf(it, boostFps) else it }.let { if (viewerBoost) maxOf(it, 30) else it }
    private fun encBitrate(p: Prefs) = p.streamBitrate.coerceIn(100_000, 6_000_000).let { if (boostOn) maxOf(it, boostBitrate) else it }.let { if (viewerBoost) maxOf(it, 1_800_000) else it }

    /** Command executor only. Live when the device can, else one stream restart. Returns how. */
    private fun applyEncoderNow(p: Prefs, restart: Boolean = false): String {
        val r = rtspStreamer ?: return "stored"
        if (!restart && r.setEncoderLive(encFps(p), encBitrate(p))) return "live"
        r.setEncoder(encFps(p), encBitrate(p), encIFrame(p))
        if (!r.isStreaming) return "stored"
        restartStream(r, "camera encoder")
        return "stream restarted once"
    }
    private fun encIFrame(p: Prefs) = p.streamIFrameS.coerceIn(1, 10)

    private fun cameraEncoderStatus(p: Prefs, note: String = ""): String =
        "cameraencoder: fps=${encFps(p)} bitrate=${encBitrate(p)} iframe_s=${encIFrame(p)} mode=${p.streamBitrateMode} " +
            "batch_flush=${p.rtspBatchFlush} live=${rtspStreamer?.canChangeLive} viewers=${rtspStreamer?.playingHosts() ?: 0} " +
            (if (boostOn) "boost=${(boostUntilMs - android.os.SystemClock.elapsedRealtime()) / 1000}s " else "") +
            "effective_mode=${RtspStreamer.EFFECTIVE_MODE} running=${rtspStreamer?.let { if (it.isStreaming) it.encoderLine() else "stopped" } ?: "none"}" +
            if (note.isNotEmpty()) " | $note" else ""

    private fun handleCameraEncoderCommand(payload: String, p: Prefs) {
        val cmd = payload.trim()
        var note = ""
        var changed = false
        var restart = false
        when {
            cmd.equals("status", true) || cmd.isEmpty() -> {}
            cmd.equals("reset", true) -> {
                restart = p.streamIFrameS != 2
                changed = p.streamFps != 10 || p.streamBitrate != 1_200_000 || p.streamIFrameS != 2
                p.streamFps = 10; p.streamBitrate = 1_200_000; p.streamIFrameS = 2; p.streamBitrateMode = "vbr"
                p.rtspBatchFlush = false
                com.aeonos.portalha.rtspserver.FleetServerClient.batchFlush = false
                note = "reset to the defaults"
            }
            cmd.startsWith("{") -> {
                val o = runCatching { org.json.JSONObject(cmd) }.getOrNull()
                if (o == null) note = "refused: not valid JSON"
                else if (o.has("boost_s")) {
                    val sec = o.optInt("boost_s", -1); val f = o.optInt("fps", 0); val b = o.optInt("bitrate", 0)
                    if (sec !in 0..600 || f !in 0..30 || b !in 0..6_000_000) note = "refused: boost_s 0..600, fps 0..30, bitrate 0..6000000"
                    else if (rtspStreamer?.canChangeLive != true) note = "refused: no picture-rate limit in place (camera off?)"
                    else {
                        boostFps = f; boostBitrate = b
                        boostUntilMs = if (sec == 0) 0L else android.os.SystemClock.elapsedRealtime() + sec * 1000L
                        wakeHandler.removeCallbacks(boostEnd)
                        if (sec > 0) wakeHandler.postDelayed(boostEnd, sec * 1000L + 50L)
                        changed = true; note = if (sec > 0) "boost for $sec s" else "boost ended"
                    }
                } else {
                    val bad = mutableListOf<String>()
                    var fps = p.streamFps; var br = p.streamBitrate; var ifr = p.streamIFrameS; var mode = p.streamBitrateMode
                    var batch = p.rtspBatchFlush
                    fun flag(k: String, cur: Boolean): Boolean {
                        val v = o.opt(k)
                        return when (v) { is Boolean -> v; "true", "on", "ON" -> true; "false", "off", "OFF" -> false
                            else -> { bad += "$k (true|false)"; cur } }
                    }
                    if (o.has("fps_cap")) bad += "fps_cap (removed 2026-12-23: fps is a real limit now)"
                    if (o.has("batch_flush")) batch = flag("batch_flush", batch)
                    if (o.has("fps")) o.optInt("fps", -1).let { if (it in 5..30) fps = it else bad += "fps (5..30)" }
                    if (o.has("bitrate")) o.optInt("bitrate", -1).let { if (it in 100_000..6_000_000) br = it else bad += "bitrate (100000..6000000)" }
                    if (o.has("iframe_s")) o.optInt("iframe_s", -1).let { if (it in 1..10) ifr = it else bad += "iframe_s (1..10)" }
                    if (o.has("mode")) o.optString("mode").lowercase().let { if (it == "cbr" || it == "vbr") mode = it else bad += "mode (cbr|vbr)" }
                    if (bad.isNotEmpty()) note = "refused: bad ${bad.joinToString(", ")} - nothing changed"
                    else {
                        changed = fps != p.streamFps || br != p.streamBitrate || ifr != p.streamIFrameS
                        restart = ifr != p.streamIFrameS
                        if (batch != p.rtspBatchFlush) {   // live, no restart
                            p.rtspBatchFlush = batch
                            com.aeonos.portalha.rtspserver.FleetServerClient.batchFlush = batch
                            if (!changed) note = "batch_flush=$batch applied live"
                        }
                        p.streamFps = fps; p.streamBitrate = br; p.streamIFrameS = ifr; p.streamBitrateMode = mode
                        if (changed) note = "applied" else if (note.isEmpty()) note = "unchanged"
                    }
                }
            }
            else -> note = "refused: unknown command (JSON | status | reset)"
        }
        if (changed) {
            commandExecutor.submit {
                val how = applyEncoderNow(p, restart)
                val line = cameraEncoderStatus(p, "$note ($how)")
                Log.i(TAG, line)
                publishRaw(cameraEncoderStatusTopic(p.deviceId), line, 0, retained = false)
            }
            return
        }
        val line = cameraEncoderStatus(p, note)
        Log.i(TAG, line)
        publishRaw(cameraEncoderStatusTopic(p.deviceId), line, 0, retained = false)
    }

    private fun noteRtspStarted() {
        smartCamera?.reassert("stream start")   // the virtual camera was (re)attached
        lastRtspStartMs = System.currentTimeMillis()
        wakeHandler.removeCallbacks(rtspHealthCheck)
        wakeHandler.postDelayed(rtspHealthCheck, RTSP_HEALTH_CHECK_MS)
    }

    // fleet (2026-11-20, review b1-06): the ONE way to restart a running stream (command executor only). restart() returns
    // false when the encoder could not be prepared / started - the stream is then STOPPED, and every check that heals a
    // dead stream (health check, dead-stream callbacks) only acts while it runs, so nothing brought it back and HA kept
    // showing the camera ON. Now: camera OFF in HA, flagged, and the dead-stream recovery armed (1-30 s backoff with the
    // dashboard in front, the camera revive in the background); the start that heals it publishes ON again.
    private val rtspRestartFails = java.util.concurrent.atomic.AtomicLong()
    private fun restartStream(r: RtspStreamer, why: String): Boolean {
        if (r.restart()) {
            // review b1-07: a restart that was stuck past onDestroy must not keep Camera 0 + port 8554 for a dead instance.
            if (destroyed) { Log.w(TAG, "rtsp: restart finished after the service stopped - stopping it"); r.stop(); return false }
            noteRtspStarted(); return true
        }
        if (destroyed) return false   // interrupted by onDestroy: the next instance publishes the camera state
        rtspRestartFails.incrementAndGet()
        cameraActive = false
        prefs?.let { publishRaw(HaDiscovery.cameraStateTopic(it.deviceId), "OFF", 1, retained = true) }
        Log.w(TAG, "rtsp: restart FAILED ($why) - stream stopped, camera OFF in HA, recovery armed (fails=${rtspRestartFails.get()})")
        if (!destroyed) wakeHandler.post { if (!destroyed) onRtspStreamDead("restart failed ($why)") }
        return false
    }

    // A dead stream never healed itself before: isStreaming stayed true so both
    // ensureCamera and applyCameraState treated it as running. Central sink for
    // all dead-stream signals (camera never opened, EADDRINUSE server bind loss,
    // clients starving on "video info is null"): flag for the foreground-return
    // recovery, and when the dashboard is already front retry here with backoff.
    private fun onRtspStreamDead(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastRtspDeadMs > 60_000L) rtspRecoverAttempts = 0   // new failure chain
        lastRtspDeadMs = now
        rtspNeedsRestart = true
        // A lost server socket (EADDRINUSE) needs no foreground to rebind — always
        // retry those. Camera-open failures DO need the app in front, so don't
        // spin on them in the background; ensureCamera recovers on the next
        // return to the app (the HA "Show Dashboard" button is enough).
        val bindFailure = reason.contains("Server creation failed")
        if (!bindFailure && !dashboardForeground) {
            Log.w(TAG, "rtsp stream dead ($reason) while backgrounded — will recover on return to app")
            scheduleDashboardReturn()
            if (!reviveScheduled) scheduleCameraRevive(firstReviveDelay(), "stream dead in background: $reason")
            return
        }
        if (rtspRecoverAttempts >= RTSP_RECOVER_MAX_ATTEMPTS) {
            Log.w(TAG, "rtsp stream dead ($reason) — retry cap hit, waiting for return to app")
            return
        }
        val backoff = (1000L shl rtspRecoverAttempts).coerceAtMost(30_000L)
        rtspRecoverAttempts++
        Log.w(TAG, "rtsp stream dead ($reason) — auto-restart #$rtspRecoverAttempts in ${backoff}ms")
        wakeHandler.postDelayed({
            commandExecutor.submit("rtsp dead-stream retry") {
                if (destroyed) return@submit
                val p = prefs ?: return@submit
                val r = rtspStreamer ?: return@submit
                if (p.cameraServiceEnabled && p.cameraOn && rtspNeedsRestart) {
                    rtspNeedsRestart = false
                    // review b1-06: a stream a failed restart left stopped is started again here (applyCameraState).
                    if (r.isStreaming) restartStream(r, "dead-stream retry #$rtspRecoverAttempts")
                    else if (p.streamEnabled) {
                        applyCameraState(p)
                        // Start failed too: next step of the same backoff (onRtspStreamDead keeps its attempt cap).
                        if (rtspStreamer?.isStreaming != true && !destroyed)
                            wakeHandler.post { if (!destroyed) onRtspStreamDead("start failed after a failed restart") }
                    }
                }
            }
        }, backoff)
    }

    // Accelerometer auto-rotate. The Portal locks its OS display rotation, but the
    // accelerometer still tracks gravity, so OrientationEventListener tells us
    // landscape vs portrait. Debounced (each change triggers one restart() — which
    // blips clients), and only acts while streaming.
    @Volatile private var lastDeviceOrientation = -1   // committed snapped angle
    @Volatile private var pendingDeviceOrientation = -1
    // Both Portal+ models have a FIXED camera that does NOT pivot with the screen, so
    // auto-rotate (accelerometer) is wrong for them — it kept changing rotation as the
    // screen turned. Disable it; use the persisted streamRotation (default 0 for aloha =
    // upright, 90 for cipher). The manual ROTATE button still adjusts it. Other models
    // (e.g. the 10" Portal) keep the accelerometer auto-rotate.
    private val isAloha = android.os.Build.DEVICE.equals("aloha", true)
    private val isCipher = android.os.Build.DEVICE.equals("cipher", true)
    // Fleet 2026-11-16: the Echo Show 8 (crown) camera is fixed too - the accelerometer path set its stream to 90 deg on
    // some starts and 0 on others (11-16: both Shows sideways after a reinstall). Fixed = streamRotation only (Shows: 90).
    // Fleet 2026-11-21: the Portal TV (ripley) too - it stands still on the TV; the accelerometer committed auto=90 on top
    // of its streamRotation 90 after the 21:39 install (stream 180 = picture sideways, Frigate ffmpeg reconnect loop).
    private val isFixedCamera = isCipher || android.os.Build.DEVICE.equals("crown", true) || android.os.Build.DEVICE.equals("ripley", true)
    private val orientationApply = Runnable { commitDeviceOrientation() }
    // Fleet (aloha): stream rotation = streamRotation (landscape base) + the DISPLAY rotation.
    // The Portal+ camera sits in the pivoting screen, so a portrait screen (display rotation 1)
    // needs the stream turned too (Office, 2026-10-03: faces arrived sideways in Frigate).
    // aloha encodes 720x720, so the output size never changes - only the picture turns.
    // Debounced; one RTSP restart (= a normal reconnect for Frigate) per settled change.
    private val displayRotateApply = Runnable { commitDisplayRotation("display change") }
    private var displayRotationListener: android.hardware.display.DisplayManager.DisplayListener? = null
    @Volatile private var lastDisplayRotation = -1
    private val orientationListener by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(deg: Int) {
                if (deg == ORIENTATION_UNKNOWN) return
                val snapped = when {
                    deg >= 315 || deg < 45 -> 0
                    deg < 135 -> 90
                    deg < 225 -> 180
                    else -> 270
                }
                onDeviceOrientation(snapped)
            }
        }
    }

    // Portal presence (logcat heartbeat) + on-device screen-off timer
    private var presenceMonitor: PresenceMonitor? = null
    // Enhanced presence: combine Meta's face detection (facePresent) with recent
    // ambient-sound activity (lastSoundActivityMs) so a person in a dark room still
    // registers. lastPublishedPresence dedupes the combined output (null = unsent).
    @Volatile private var facePresent = false
    @Volatile private var lastSoundActivityMs = 0L
    @Volatile private var lastPublishedPresence: Boolean? = null
    @Volatile private var presenceUnsent = false   // fleet: the last presence value never reached the broker
    @Volatile private var lastSoundLevel = -1   // for the live readout in settings
    @Volatile private var screenOn = true
    @Volatile private var lastActivityMs = System.currentTimeMillis()
    private val timeoutThread = HandlerThread("portal-ha-timeout").also { it.start() }
    private val timeoutHandler = Handler(timeoutThread.looper)
    private val timeoutRunnable = object : Runnable {
        override fun run() {
            checkScreenTimeout()
            runCatching { closeIdleBridgeScreen() }
            runCatching { reconcileWebPause("tick") }
            runCatching { checkCommandThread() }
            runCatching { checkScreensaver() }.onFailure { Log.w(TAG, "screensaver check: ${it.message}") }
            runCatching { checkCallReturn() }.onFailure { Log.w(TAG, "call-return check: ${it.message}") }
            timeoutHandler.postDelayed(this, 15_000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceAlive = true
        // fleet: record uncaught crashes + judge how the previous run ended (CrashRecorder), BEFORE the
        // RTSP guard so the guard still swallows its library exception without it being recorded.
        CrashRecorder.install(this)
        CrashRecorder.onServiceStart(this)
        // fleet (2026-11-21, review b2-05): a restart_process backup alarm still pending = Android's sticky restart was first.
        runCatching {
            PendingIntent.getForegroundService(this, RESTART_PROCESS_ALARM_RC,
                Intent(this, BridgeService::class.java).setAction(ACTION_REVIVE),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)?.let { pi ->
                getSystemService(AlarmManager::class.java)?.cancel(pi); pi.cancel()
                Log.i(TAG, "restart: restart_process backup alarm cancelled (the service is back)")
            }
        }
        WifiTrace.start(this)   // fleet 2026-10-23: Wi-Fi stack log lines -> files/wifi/wifi-trace.txt (Fleet Agent readable)
        installRtspCrashGuard()
        createChannel()
        startForeground(NOTIF_ID, notification("Starting…"))
        runCatching { application.registerActivityLifecycleCallbacks(ourActivityWatch) }

        val p = Prefs(this).also { prefs = it }
        ScreenControl.enableAccessibility(this)
        sensorBridge = SensorBridge(this, ::publishRaw) { lastTouchElapsedMs }.also { it.start(p) }
        sensorBridge?.knockBlocker = { when { desktopMode -> "desktop mode"; inCall || ringing -> "a call"; else -> null } }
        sensorBridge?.rawSensors = p.toggle("raw_sensors")
        soundMonitor = SoundMonitor(this) { level ->
            lastSoundLevel = level
            prefs?.let { p ->
                publishRaw(HaDiscovery.soundStateTopic(p.deviceId), level.toString(), 0)
                // Enhanced presence: loud-enough sound counts as activity.
                if (p.enhancedPresenceEnabled && p.presenceEnabled && level >= p.presenceSoundThreshold)
                    lastSoundActivityMs = System.currentTimeMillis()
                recomputePresence(p)
            }
        }
        // Coexist with an external voice assistant: release the mic. Our own wake word
        // (wakeDetector) needs the mic, so the two are mutually exclusive — wake wins.
        val coexist = p.coexistVoiceAssistant && !p.wakeWordEnabled && !p.alexaWakeEnabled
        // fleet (2026-11-20, review b1-09, toggle intercom_off, default OFF): on a wall where Ava owns the mic (coexist),
        // with no talk buttons and 2-way off, the Bridge's own intercom / 2-way / voice announce are not built - no ~1 s
        // mic probe at every start, no intercom subscriptions or retained presence, no Alexa TURN_DONE receiver. Read at
        // service start only. The house Call / Text bar uses Ava, not these.
        bridgeIntercomOff = p.toggle("intercom_off") && coexist && !p.intercomOverlayEnabled && !p.twoWayExperimental
        if (bridgeIntercomOff) Log.i(TAG, "intercom: off (toggle intercom_off, coexist) - no Bridge intercom, 2-way, voice announce, mic probe")
        intercom = if (bridgeIntercomOff) null else Intercom(this, p.deviceId, { prefs?.deviceName ?: "Portal" }, { localIp() }, ::publishBytes)
            .also {
                it.attachSoundMonitor(if (coexist) null else soundMonitor)
                it.setOnDemandCapture(coexist)
                val ro = AnnounceOrbOverlay(this, blue = true, interactive = false)
                receiveOrb = ro
                // fleet: a call = the circle on the left beside the call page's name and buttons; everything else = an
                // announcement: in the middle of the dimmed screen (Fabio, 2026-12-21).
                fun aim() { val call = intercom?.rxCall == true; ro.setAside(call, if (call) null else "Announcement", dot = call && intercom?.rxVideo == true) }
                it.onReceiveStart = {
                    ScreenControl.wake(this); lastActivityMs = System.currentTimeMillis()
                    // An announcement plays on STREAM_MUSIC and boosts that stream to the
                    // configured intercom level — which drags our music UP with it, since it's on
                    // the same stream. Mute the music for the announcement (and pause DLNA, which
                    // is standalone so has nothing to stay in step with).
                    intercomReceiving = true
                    sendspinPlayer?.muteForSystem(true)
                    dlnaRenderer?.pauseForSystem()
                    if (twoWayChannelOpen) { twoWayOrb?.setLive(true); lastTwoWayActivityMs = System.currentTimeMillis() }
                    else { aim(); ro.show(); ro.setLive(true) }
                }
                it.onReceiveLevel = { lvl ->
                    if (twoWayChannelOpen) { twoWayOrb?.setLevel(lvl); lastTwoWayActivityMs = System.currentTimeMillis() }
                    else { aim(); if (!ro.isShown) ro.show(); ro.setLevel(lvl) }   // hidden by a gap in the frames = back
                }
                // An announcement's circle goes right after its last word; a call keeps it over a short gap.
                it.onReceiveTail = { if (!twoWayChannelOpen && intercom?.rxCall == false) ro.hide() }
                it.onReceiveEnd = {
                    intercomReceiving = false
                    sendspinPlayer?.muteForSystem(false)
                    dlnaRenderer?.resumeAfterSystem()
                    if (!twoWayChannelOpen) ro.hide()
                }
                it.onTwoWayChannel = { open, _ -> onTwoWayChannelChanged(open) }
                it.suppressPlayback = { inCall }   // never talk over a live Meta call
            }
        // On-device "hey jarvis": fed the warm mic, fires the assistant wake handoff.
        // "<phrase> announce" instead triggers a hands-free intercom broadcast.
        voiceAnnounce = if (bridgeIntercomOff) null else VoiceAnnounce({ soundMonitor }, { intercom }, orb = AnnounceOrbOverlay(this, blue = false, interactive = true), onDone = {
            wakeDetector?.pauseMatching(3_000L)   // end tone / room echo can't re-trigger
        })
        wakeDetector = WakeWordDetector(this,
            onWake = { fireWakeHandoff() },
            onAnnounce = { startVoiceAnnounce() },
            onAlexaWake = { fireAlexaHandoff() },
            onAlexaStop = { fireAlexaStop() },
        ).also {
            it.phrase = if (p.wakeWordEnabled) p.wakePhrase else ""
            it.alexaPhrase = if (p.alexaWakeEnabled) p.alexaWakePhrase else ""
            it.verifyEnabled = p.wakeVerifyEnabled
            it.verifyThreshold = p.wakeVerifyThreshold / 100f
        }
        soundMonitor?.wakeSink = { buf, n -> wakeDetector?.feed(buf, n) }
        // RTSP audio tap: resolved through the streamer on every chunk, so stream
        // restarts re-tap automatically. No-op (null micTap) when audio is off.
        soundMonitor?.streamSink = { buf, n -> rtspStreamer?.micTap?.feed(buf, n) }
        twoWay = if (bridgeIntercomOff) null else TwoWayEngine(this, { intercom }, { talking ->
            lastTwoWayActivityMs = System.currentTimeMillis()
            twoWayOrb?.setTransmitting(talking)   // my orb warms blue→orange while I hold the floor
            Log.i(TAG, "2way: talking=$talking")
        })
        intercom?.twoWayEnabled = p.twoWayExperimental
        instance = this

        // Measure mic capability first (it owns the mic briefly), then start the
        // sound sensor + the PTT overlay once we know whether this Portal can send.
        intercom?.probeTransmitCapability()   // ~1.1s, owns the mic while measuring
        Handler(Looper.getMainLooper()).postDelayed({
            if (!coexist) soundMonitor?.start()   // coexist = leave the mic for the assistant
            if (p.wakeWordEnabled || p.alexaWakeEnabled) { wakeDetector?.start(); startedWakePhrase = wakeSig(p) }
            // Start watching falcon's connection state on boot so the Alexa handoff can gate on
            // it (falcon takes a while to reconnect after a reboot — see FalconReadiness).
            if (p.alexaWakeEnabled && falconReadiness == null) falconReadiness = FalconReadiness().also { it.start() }
            // Warm falcon up so the FIRST "alexa" after our restart doesn't land on a stale
            // session ("something went wrong"). NOTE this onCreate path — not reconcileWake —
            // is what runs at boot; reconcileWake only fires on a settings APPLY.
            if (p.alexaWakeEnabled) { scheduleFalconWarmup(); startAlexaKeepWarm() }
            reconcileIntercomOverlays()
            // Daily auto update check (opt-in): first evaluation 2 min after boot,
            // then hourly — maybeAutoUpdateCheck gates on the persisted due time.
            wakeHandler.postDelayed(autoUpdateTick, 120_000L)
            timeoutHandler.postDelayed(wifiSignalTick, WIFI_SIGNAL_TICK_MS)
        }, 1_500L)

        if (p.cameraServiceEnabled) {
            // Overlay keeps the process "visible" so Camera 0 opens from the
            // service. The actual owner (RTSP streamer or motion CameraStream)
            // is decided by applyCameraState on the camera-restore path.
            showCameraOverlay()
        }

        registerScreenReceiver()
        registerAudioReceiver()
        ensureNetworkCallback()
        wakeHandler.post { applyTopSwipe() }
        // Stops Portal's launcher from idle-kicking us to the home screen.
        mediaKeepAlive.start(this)

        // YouTube cast receiver (DIAL): off unless dialEnabled (fleet 2026-11-15) - see startDial().
        if (p.dialEnabled) startDial() else Log.i(TAG, "cast: DIAL receiver off (DEBUG_CONFIG --ez dialEnabled true to enable)")

        // DLNA MediaRenderer: makes the Portal a speaker in Music Assistant (and any DLNA
        // controller). Modelled on DialServer; playback yields to calls/Alexa via audio focus.
        if (p.dlnaEnabled) startDlna()

        // Sendspin: joins Music Assistant as a synchronised multi-room player. Experimental.
        if (p.sendspinEnabled) startSendspin()

        startCallWatch()

        screenOn = getSystemService(PowerManager::class.java).isInteractive
        lastActivityMs = System.currentTimeMillis()
        // Android 9+: keep the external voice assistant (Ava) able to hear - see AvaKeepAlive.
        // Started here, before any photo/sleep overlay exists, so its corner cover sits below them.
        // A timed setup pause survives a restart (an update mid-setup), clamped so it still ends.
        val kaPause = AvaKeepAlive.clampPauseUntil(p.keepAlivePausedUntil)
        if (kaPause != p.keepAlivePausedUntil) p.keepAlivePausedUntil = kaPause
        keepAlive = AvaKeepAlive(this, keepAliveHost).also { it.start(p.avaKeepAlive, p.keepAlivePackage, kaPause) }
        // Android 11+ (Echo Show): the assistant's background-started service gets no microphone - see AvaMicStarter.
        avaMic = AvaMicStarter(this) { dashboardForeground }.also { it.start() }
        selfHeal = SelfHeal(this, selfHealHost).also { it.start(p.selfHeal) }
        bridgeMemory = BridgeMemory(this) { state, attrs -> publishBridgeMemory(state, attrs) }.also { it.start() }
        wakeHandler.postDelayed(musicLinkTick, 30_000L)   // review b6-06 / b6-08
        smartCamera = SmartCamera(this).takeIf { it.available() }?.also { sc ->
            sc.mode = p.smartCamera; sc.cropX = p.smartCameraX; sc.cropY = p.smartCameraY; sc.cropScale = p.smartCameraScale
            sc.start()   // "auto" = no connection (the tick only acts in wide/fixed)
            Log.i(TAG, "smart camera: ${p.smartCamera} (crop ${p.smartCameraX},${p.smartCameraY},${p.smartCameraScale})")
        }
        reconcilePresence(p)
        reconcileDreamSlot(p)
        startDreamWatch()          // and take it back whenever the launcher grabs it
        reconcileOsTimeout(p)
        timeoutHandler.post(timeoutRunnable)

        if (p.cameraServiceEnabled && isAloha) {
            registerDisplayRotationWatch()
            Log.i(TAG, "orientation: aloha stream follows the display rotation (auto=${p.streamAutoRotate}, base=${p.streamRotation})")
        } else if (p.cameraServiceEnabled && isFixedCamera) {
            Log.i(TAG, "orientation auto-rotate disabled (fixed camera on ${android.os.Build.DEVICE}; uses streamRotation=${p.streamRotation})")
        } else if (p.cameraServiceEnabled && orientationListener.canDetectOrientation()) {
            orientationListener.enable()
            Log.i(TAG, "orientation auto-rotate enabled (accelerometer)")
        } else if (p.cameraServiceEnabled) {
            Log.w(TAG, "orientation auto-rotate unavailable: no usable accelerometer")
        }

        if (p.cameraServiceEnabled) registerCameraAvailability()
    }

    private fun registerCameraAvailability() {
        runCatching {
            val cm = getSystemService(CameraManager::class.java)
            frontCameraId = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            }
            cm.registerAvailabilityCallback(cameraAvailabilityCallback, Handler(Looper.getMainLooper()))
            Log.i(TAG, "camera-availability watch on (front camera id=$frontCameraId)")
        }.onFailure { Log.w(TAG, "camera-availability register failed: ${it.message}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running.compareAndSet(false, true)) {
            mqttThread = Thread(::mqttLoop, "portal-ha-mqtt").also { it.isDaemon = true; it.start() }
        }
        if (intent?.action == ACTION_SET_CAMERA) {
            val on = intent.getBooleanExtra(EXTRA_CAMERA_ON, false)
            val p = prefs ?: Prefs(this).also { prefs = it }
            commandExecutor.submit {
                runCatching { handleCameraCommand(if (on) "ON" else "OFF", p) }
                    .onFailure { Log.w(TAG, "in-app camera toggle failed: ${it.message}") }
            }
        }
        if (intent?.action == ACTION_SET_ROTATION) {
            val deg = intent.getIntExtra(EXTRA_ROTATION, 0)
            commandExecutor.submit {
                cameraStream?.rotation = deg                    // motion path (live)
                rtspStreamer?.let { it.rotationOffset = deg; if (it.isStreaming) restartStream(it, "manual rotation") }
                Log.i(TAG, "manual rotation offset set to $deg deg")
            }
        }
        if (intent?.action == ACTION_ENSURE_CAMERA) {
            val p = prefs ?: Prefs(this).also { prefs = it }
            commandExecutor.submit {
                runCatching {
                    Log.i(TAG, "ensureCamera: serviceEnabled=${p.cameraServiceEnabled} cameraOn=${p.cameraOn} rtsp=${rtspStreamer?.isStreaming} needsRestart=$rtspNeedsRestart motionCam=${cameraStream?.isActive}")
                    if (p.cameraServiceEnabled && p.cameraOn) {
                        val r = rtspStreamer
                        if (rtspNeedsRestart && r != null && r.isStreaming) {
                            // A call took the camera and freed it; we're foreground
                            // now so the camera can reopen — restart to recover.
                            rtspNeedsRestart = false
                            Log.i(TAG, "ensureCamera: recovering dead stream — restart")
                            restartStream(r, "ensureCamera")
                        } else {
                            applyCameraState(p)
                        }
                    }
                }.onFailure { Log.w(TAG, "ensureCamera failed: ${it.message}") }
            }
        }
        if (intent?.action == ACTION_SET_COVER) {
            val style = intent.getStringExtra(EXTRA_COVER) ?: "whoosh"
            (prefs ?: Prefs(this).also { prefs = it }).wakeCoverStyle = style
            Log.i(TAG, "wake: cover style set to '$style'")
        }
        // START_STICKY restart: the app process died (the RTSP OutOfMemoryError of 2026-10-01) and
        // Android restarted only this service, with a null intent. Nothing brought the dashboard
        // back (Office 19:19: no resumed activity, no camera, RTSP not listening until it was
        // started by hand), so do what the boot path does - our own DashboardActivity only.
        if (intent == null || intent.action == ACTION_REVIVE) scheduleRestartFront()
        if (!cameraRestoreScheduled) { cameraRestoreScheduled = true; scheduleCameraRestoreOnStart() }
        if (intent?.action == ACTION_BOOTED) {
            val p = prefs ?: Prefs(this).also { prefs = it }
            if (p.startOnBoot) {
                Log.i(TAG, "boot: bringing the dashboard to the front")
                BOOT_FRONT_DELAYS_MS.forEach { d ->
                    wakeHandler.postDelayed({
                        // ★Clear the "user went elsewhere" flag first. A launcher starting its
                        // own home screen fires onUserLeaveHint on us exactly as a real Home
                        // press does (measured: Immortal does this ~35s into a boot), which
                        // would otherwise switch the guard on and abandon the boot recovery
                        // half-finished. Nobody has deliberately chosen another app seconds
                        // after a power cut, so within this window the flag means nothing.
                        userLeftDashboard = false
                        // Still yield to a call or a cast — those are real.
                        if (!inCall && !TvAppActivity.isShowing()) bringDashboardToFront()
                    }, d)
                }
            }
        }

        if (intent?.action == ACTION_APPLY_INTERCOM) {
            prefs ?: Prefs(this).also { prefs = it }
            hideIntercomOverlays()          // rebuild from the (possibly edited) config
            reconcileIntercomOverlays()
        }
        if (intent?.action == ACTION_TWOWAY_TEST) {
            // Enable/disable 2-way mode. A broadcast announce then auto-opens the reply
            // channel (see Intercom.stopTalk); disabling also closes any open channel.
            val on = intent.getBooleanExtra(EXTRA_TWOWAY_ON, false)
            intercom?.twoWayEnabled = on
            if (!on) intercom?.closeTwoWayChannel()
            Log.i(TAG, "2way: enabled=$on")
        }
        if (intent?.action == ACTION_APPLY_MEDIA) {
            val p = prefs ?: Prefs(this).also { prefs = it }
            commandExecutor.submit {
                runCatching {
                    if (p.dlnaEnabled) startDlna() else stopDlna()
                    if (p.sendspinEnabled) startSendspin() else stopSendspin()
                    publishDlnaState(p)
                }.onFailure { Log.w(TAG, "apply media settings failed: ${it.message}") }
            }
            return START_STICKY
        }

        if (intent?.action == ACTION_APPLY_DISPLAY) {
            val p = prefs ?: Prefs(this).also { prefs = it }
            commandExecutor.submit {
                runCatching {
                    applyCoexist(p)
                    reconcileWake(p)
                    reconcilePresence(p)
                    publishDisplayDiscovery(p)
                    publishDisplayStates(p)
                    if (sensorBridge?.hasTemperature == true) {
                        publishRaw(HaDiscovery.tempOffsetStateTopic(p.deviceId), "%.1f".format(p.tempOffset), 1, retained = true)
                        sensorBridge?.republishTemperature()
                    }
                    reconcileDreamSlot(p)
        reconcileOsTimeout(p)
                    lastActivityMs = System.currentTimeMillis()  // give the new timeout a fresh start
                }.onFailure { Log.w(TAG, "applyDisplaySettings failed: ${it.message}") }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        // fleet (2026-11-20, review b1-07): first - a late task / timer of this instance never starts a stream or submits
        // to the stopped executors, and every timer still queued on the main-thread handler (dashboardReturn re-posts
        // itself every 90 s, a pending dead-stream retry) is dropped. Posts made further down still run.
        destroyed = true
        // fleet (2026-11-21, review b2-09): a navigate page / desktop mode must not outlive this instance - the new one
        // starts with navPath empty and desktopMode off, so nothing would send the wall home or end the desktop
        // (launcher in front, screen wake lock + static userLeftDashboard blocking the camera revive).
        runCatching { if (navPath.isNotEmpty()) { Log.i(TAG, "navigate: service stopping - back home from $navPath"); navPath = ""; DashboardActivity.navigate(null) } }
        runCatching { if (desktopMode) endDesktopNow("service stopping") }
        runCatching { releaseDesktopScreen() }
        wakeHandler.removeCallbacksAndMessages(null)
        serviceAlive = false
        running.set(false)
        runCatching { keepAlive?.stop() }; keepAlive = null
        runCatching { avaMic?.stop() }; avaMic = null
        runCatching { selfHeal?.stop() }; selfHeal = null
        runCatching { bridgeMemory?.stop() }; bridgeMemory = null
        runCatching { WifiTrace.stop() }
        runCatching { smartCamera?.stop() }; smartCamera = null
        runCatching { screensaver.hide() }
        runCatching { desktopButton.hide() }
        runCatching { topSwipe.hide() }
        runCatching { sleepCover.hide() }   // never outlive the service holding the screen black
        dreamObserver?.let { runCatching { contentResolver.unregisterContentObserver(it) } }
        dreamObserver = null
        commandExecutor.shutdownNow()
        controlExecutor.shutdownNow()
        // fleet: a clean stop tells HA right away (the broker drops the last will on a clean DISCONNECT).
        publishOfflineBeforeStop()
        mqtt?.let { disconnectBounded(it, 1_000L) }
        wakeMqttLoop()
        synchronized(backoffWake) { backoffWake.notifyAll() }   // the old loop ends now, not after its backoff
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        audioReceiver?.let { runCatching { unregisterReceiver(it) } }
        alexaTurnDoneReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugWakeReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugCallReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugAudioReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugUpdateReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugOwwReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugScreenReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugCallReturnReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugTapReceiver?.let { runCatching { unregisterReceiver(it) } }
        debugNavigateReceiver?.let { runCatching { unregisterReceiver(it) } }
        wakeHandler.removeCallbacks(navReturn)
        sensorBridge?.stop()
        soundMonitor?.stop()
        wakeDetector?.stop()
        falconReadiness?.stop(); falconReadiness = null
        twoWay?.stop(); twoWayOrb?.hide()
        stopDial()
        stopDlna()
        stopSendspin()
        wakeHandler.removeCallbacks(reclaimTimeout); wakeHandler.removeCallbacks(reclaimDebounce)
        wakeHandler.removeCallbacks(stolenReturn); foregroundStolenMs = 0L
        runCatching { application.unregisterActivityLifecycleCallbacks(ourActivityWatch) }
        micYieldedForWake = false
        wakeCoverView?.let { runCatching { getSystemService(WindowManager::class.java).removeView(it) }; wakeCoverView = null }
        wakeRecordingCallback?.let { cb ->
            runCatching { getSystemService(AudioManager::class.java)?.unregisterAudioRecordingCallback(cb) }
            wakeRecordingCallback = null
        }
        wakePlaybackCallback?.let { cb ->
            runCatching { getSystemService(AudioManager::class.java)?.unregisterAudioPlaybackCallback(cb) }
            wakePlaybackCallback = null
        }
        callWatchCallback?.let { cb ->
            runCatching { getSystemService(AudioManager::class.java)?.unregisterAudioPlaybackCallback(cb) }
            callWatchCallback = null
        }
        wakeHandler.removeCallbacks(autoUpdateTick)
        timeoutHandler.removeCallbacks(wifiSignalTick)
        wakeHandler.removeCallbacks(cameraRevive); wakeHandler.removeCallbacks(cameraReviveVerify)
        runCatching { wifiPerfLock?.let { if (it.isHeld) it.release() } }; wifiPerfLock = null
        pubThread?.interrupt()
        wakeHandler.removeCallbacks(alexaKeepWarm)
        unmuteAlexaOutput()   // never leave the Portal muted if we stop mid-warm-up
        intercom?.release()
        hideIntercomOverlays()
        instance = null
        cameraStream?.release()
        // review b1-07: a camera task still in flight (a restart between its stop and start) must end before the stop,
        // or it starts a stream after it and keeps Camera 0 + port 8554 for this dead instance ('Server creation failed'
        // for the next one). shutdownNow() above interrupted it; wait up to 3 s, then stop - and stop again in case it
        // was still starting when the wait ran out.
        if (!commandExecutor.awaitTermination(3_000L)) Log.w(TAG, "onDestroy: the command thread did not end within 3 s")
        rtspStreamer?.stop()
        runCatching { orientationListener.disable() }
        displayRotationListener?.let { l ->
            runCatching { getSystemService(android.hardware.display.DisplayManager::class.java).unregisterDisplayListener(l) }
            displayRotationListener = null
        }
        timeoutHandler.removeCallbacks(displayRotateApply)
        runCatching { getSystemService(CameraManager::class.java).unregisterAvailabilityCallback(cameraAvailabilityCallback) }
        mediaKeepAlive.stop()
        netCallback?.let { cb -> runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        netCallback = null
        fastExecutor.shutdownNow()
        presenceMonitor?.release()
        timeoutHandler.removeCallbacks(timeoutRunnable)
        timeoutThread.quitSafely()
        hideCameraOverlay()
        rtspStreamer?.let { if (it.isStreaming) { Log.w(TAG, "onDestroy: a late stream start - stopping it again"); it.stop() } }
        CrashRecorder.onServiceStop()   // heartbeat clean=true: this run ended normally
        super.onDestroy()
    }

    // ── Camera construction ───────────────────────────────────────────────────

    // Motion-detection camera path (RTSP streaming uses its own RtspStreamer).
    private fun buildCameraStream(p: Prefs) = CameraStream(this).apply {
        rotation = p.streamRotation
        onFrame = { jpeg ->
            if (p.motionEnabled && motionDetector.detect(jpeg, p.motionSensitivity)) {
                lastMotionMs = System.currentTimeMillis()
                if (!motionPublished) {
                    motionPublished = true
                    publishRaw(HaDiscovery.motionStateTopic(p.deviceId), "ON", 0)
                }
            }
        }
        onStateChange = { active ->
            cameraActive = active
            publishRaw(HaDiscovery.cameraStateTopic(p.deviceId),
                if (active) "ON" else "OFF", 1, retained = true)
        }
    }

    // ── Broadcast receivers ───────────────────────────────────────────────────

    private fun registerScreenReceiver() {
        screenReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        screenOn = true
                        reconcileWebPause("screen on")
                        lastActivityMs = System.currentTimeMillis()  // restart the off-timer
                        publishState("ON"); reclaimForeground()
                        keepAlive?.onScreen(true)
                        // Wake straight to the photos when asked. Revealed BEFORE the cover
                        // drops, so the hand-off is one composited step and the dashboard is
                        // never glimpsed on the way past.
                        // ...unless a dismiss hold is running: HA just asked for the dashboard (a
                        // camera pop-up, a navigate), and the wake that request caused must not
                        // put the photos straight back over it. A prestaged frame then stays
                        // concealed (and untouchable) until the slideshow timer brings it up.
                        val held = System.currentTimeMillis() < maxOf(screensaverHoldUntilMs, photoHoldUntilMs)
                        prefs?.let { pp ->
                            if (pp.screensaverEnabled && pp.screensaverOnWake &&
                                pp.screensaverUrl.isNotBlank() && !userLeftDashboard) {
                                if (held) {
                                    Log.i(TAG, "screensaver: wake-to-photos skipped — dismiss hold for " +
                                        "${(screensaverHoldUntilMs - System.currentTimeMillis()) / 1000}s more")
                                    return@let
                                }
                                screensaver.show(pp.screensaverUrl) { exitScreensaver() }
                                nowPlayingOverlay?.bringToFront()   // photos go under the music
                                raiseTalkButtons()
                            }
                        }
                        // Reveal only once the dashboard has had time to be resumed and drawn;
                        // dropping the cover on the ACTION_SCREEN_ON tick would show the very
                        // frame it exists to hide. Removal is idempotent and self-limiting.
                        wakeHandler.postDelayed({ sleepCover.hide() }, SLEEP_COVER_REVEAL_MS)
                        // The camera can die silently while the screen is dark (launcher
                        // steal + eviction, events lost to log pruning) — with the flag
                        // never set, ensureCamera would no-op on a dead stream. Verify.
                        if (rtspStreamer?.isStreaming == true) {
                            wakeHandler.removeCallbacks(rtspHealthCheck)
                            wakeHandler.postDelayed(rtspHealthCheck, RTSP_HEALTH_CHECK_MS)
                        }
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false; publishState("OFF")
                        reconcileWebPause("screen off")
                        if (desktopMode) endDesktopNow("screen off")   // the camera must never stay off overnight
                        keepAlive?.onScreen(false)
                        // Put the cover up NOW, while the panel is dark, so it is already
                        // composited before the screen lights again. Skipped when the user is
                        // deliberately in another app — there is no flash to hide then, and
                        // blacking out their app for a moment would be its own annoyance.
                        if (!userLeftDashboard) sleepCover.show()
                        // Either park the photos out of sight but LOADED, so a wake can show
                        // them instantly, or tear them down entirely. Prestaging is what makes
                        // "wake to photos" usable — otherwise the first thing you see walking up
                        // to the Portal is ImmichFrame's blank shell booting.
                        val p = prefs
                        if (p != null && p.screensaverEnabled && p.screensaverPrestage &&
                            p.screensaverUrl.isNotBlank() && !userLeftDashboard) {
                            screensaver.prestage(p.screensaverUrl) { exitScreensaver() }
                        } else screensaver.hide()
                    }
                    // A real Home press, and nothing else, broadcasts this with reason=homekey
                    // (recents counts too — also a deliberate departure). It is the only way
                    // that particular choice reaches us, because the system consumes the
                    // gesture itself and no touch is ever dispatched to our window.
                    Intent.ACTION_CLOSE_SYSTEM_DIALOGS -> {
                        val reason = intent.getStringExtra("reason")
                        if (reason == "homekey" || reason == "recentapps") {
                            lastHomeKeyMs = System.currentTimeMillis()
                        }
                    }
                }
            }
        }
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
        })
    }

    // While the screen is off, Portal's launcher (com.facebook.alohaapps.launcher)
    // asserts HOME behind the dark screen, so we wake to the launcher instead of
    // the dashboard. Bring our dashboard back to the front on screen-on. Our
    // ── DLNA / Music Assistant speaker ──────────────────────────────────────────

    /**
     * One now-playing overlay, shared by both speaker roles. Whichever transport is actually
     * playing supplies the details; the controls always go out to Music Assistant, which owns
     * the queue either way.
     */
    private fun ensureNowPlayingOverlay(): NowPlayingOverlay {
        nowPlayingOverlay?.let { return it }
        return NowPlayingOverlay(
            this,
            // Sendspin carries transport on its own controller channel, aimed at this player;
            // the DLNA path has to go through HA because a DLNA renderer doesn't own the queue.
            onPrev = { if (sendspinDriving) sendspinPlayer?.previous() else MaControl.previous(this) },
            onNext = { if (sendspinDriving) sendspinPlayer?.next() else MaControl.next(this) },
            onPlayPause = {
                when {
                    sendspinDriving -> sendspinPlayer?.playPause(ssPlaying)
                    maDriving -> MaControl.playPause(this)
                    else -> dlnaRenderer?.playPauseToggle()
                }
            },
            onStop = { if (sendspinDriving) sendspinPlayer?.stopPlayback() else dlnaRenderer?.stopFromUi() },
            onSetVolume = { pct ->
                if (sendspinDriving) sendspinPlayer?.setVolume(pct) else dlnaRenderer?.setVolumeFromUi(pct)
            },
            // Scrubbing the progress bar. Re-anchor the position clock straight away so the lyric
            // highlight lands on the new spot instead of drifting back until the server catches up.
            onSeek = { ms ->
                when {
                    sendspinDriving -> {
                        sendspinPlayer?.seekTo(ms)
                        ssPosBaseMs = ms; ssPosBaseAt = SystemClock.elapsedRealtime()
                    }
                    maDriving -> {
                        MaControl.seek(this, ms)
                        maPosBaseMs = ms; maPosBaseAt = SystemClock.elapsedRealtime()
                    }
                }
            },
            onClose = {
                nowPlayingOverlay?.hide()
                // Opt-in (Settings → Music): Close normally just puts the screen away and leaves
                // the music playing, which is usually what you want on a shared speaker.
                if (prefs?.closeStopsPlayback == true) {
                    if (sendspinDriving) sendspinPlayer?.stopPlayback() else dlnaRenderer?.stopFromUi()
                }
            },
            positionProvider = {
                when {
                    // Sendspin hands us a per-track progress snapshot; count on from it locally.
                    sendspinDriving ->
                        if (ssPlaying) (ssPosBaseMs + (SystemClock.elapsedRealtime() - ssPosBaseAt)).toInt()
                        else ssPosBaseMs
                    maDriving ->
                        if (maPlaying) (maPosBaseMs + (SystemClock.elapsedRealtime() - maPosBaseAt)).toInt()
                        else maPosBaseMs
                    else -> dlnaRenderer?.trackPositionMs() ?: 0
                }
            },
            durationProvider = {
                when {
                    sendspinDriving -> ssDurationMs
                    maDriving -> maDurationMs
                    else -> dlnaRenderer?.trackDurationMs() ?: 0
                }
            },
        ).also { nowPlayingOverlay = it }
    }

    private fun startDlna() {
        if (dlnaRenderer != null) return
        ensureNowPlayingOverlay()
        startMaPoll()
        dlnaRenderer = DlnaRenderer(this, friendlyName = { prefs?.deviceName ?: "Portal" }).apply {
            listener = object : DlnaRenderer.Listener {
                override fun onRendererStateChanged(state: String, np: DlnaRenderer.NowPlaying?) =
                    onDlnaState(state, np)
                override fun onRendererVolumeChanged(volumePct: Int) {
                    nowPlayingOverlay?.setVolume(volumePct)
                }
            }
            start()
        }
    }

    // ── Sendspin (synchronised multi-room) ──────────────────────────────────────

    /** The value somebody set by control/set; null = the model's default (SendspinDelay). */
    private fun keptSendspinDelay(): Int? = getSharedPreferences("portal_ha", MODE_PRIVATE).let { if (it.contains(SendspinDelay.KEY)) it.getInt(SendspinDelay.KEY, 0) else null }

    private fun startSendspin() {
        if (sendspinPlayer != null) return
        Log.i(TAG, "sendspin: starting synced player as '${prefs?.deviceName}'")
        ensureNowPlayingOverlay()
        SendspinAudioPlayer.extraDelayUs = SendspinDelay.effective(keptSendspinDelay(), android.os.Build.DEVICE) * 1000L
        sendspinPlayer = SendspinPlayer(this, deviceName = { prefs?.deviceName ?: "Portal" },
                serverUrl = { prefs?.sendspinServerUrl ?: "" },
                clientId = { prefs?.deviceId?.let { "portal-ha-bridge-$it" } ?: "" },
                wantArtwork = { prefs?.nowPlayingOverlayEnabled == true }).apply {
            onTrack = { t -> onSendspinTrack(t) }
            onArtwork = { bytes -> nowPlayingOverlay?.setArtwork(bytes) }
            // review b6-06: a link change is published a few seconds later (debounced), the tick catches the rest.
            onLinkChange = { wakeHandler.removeCallbacks(musicLinkSoon); wakeHandler.postDelayed(musicLinkSoon, 3_000L) }
            start()
        }
        wakeHandler.post { publishMusicLink(force = true) }
    }

    // ── Music link sensor + mute watchdog (fleet 2026-11-22, review b6-06 / b6-08) ──────────────────────────────────
    // sensor.<slug>_music_link: off / idle / connecting / streaming / down, attributes = drops, sync error, underruns,
    // trims, pads, buffer, rtt / clock offset, codec, mute + focus. Published on a change (3 s debounce, the 60 s tick
    // for playing <-> idle) and every 10 min; with every connect burst. The tick also runs the music mute watchdog.
    @Volatile private var intercomReceiving = false
    private var musicLinkLast = ""
    private var musicLinkLastMs = 0L
    private val musicLinkSoon = Runnable { publishMusicLink(force = false) }
    private val musicLinkTick = object : Runnable {
        override fun run() {
            if (destroyed) return
            runCatching { sendspinPlayer?.muteWatchdog(busy = inCall || ringing || systemAudioActive || callOwnsScreen || intercomReceiving) }
            runCatching { publishMusicLink(force = false) }
            wakeHandler.postDelayed(this, 60_000L)
        }
    }

    private fun publishMusicLink(force: Boolean) {
        val p = prefs ?: return
        val sp = sendspinPlayer
        val state = if (!p.sendspinEnabled || sp == null) "off" else sp.linkClass()
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && state == musicLinkLast && now - musicLinkLastMs < SelfHeal.HEARTBEAT_MS) return
        val attrs = sp?.linkAttributesJson() ?: "{}"
        if (!publishRawSent(HaDiscovery.musicLinkAttributesTopic(p.deviceId), attrs, 1, retained = true)) return
        publishRaw(HaDiscovery.musicLinkStateTopic(p.deviceId), state, 1, retained = true)
        if (state != musicLinkLast) Log.i(TAG, "music: link $musicLinkLast -> $state")
        musicLinkLast = state; musicLinkLastMs = now
    }

    /**
     * Put the intercom talk buttons back on top. The now-playing screen is full-screen and gets
     * added after them, so it buries them — and they must stay reachable whatever is on screen.
     * Posted to the main looper so it lands AFTER the overlay's own addView, which is itself
     * posted; raising first would just let the overlay cover them again.
     */
    private fun raiseTalkButtons() {
        Handler(Looper.getMainLooper()).post {
            intercomOverlays.forEach { runCatching { it.bringToFront() } }
        }
    }

    /** Dashboard WebView pause (DashboardActivity.setCovered): screen off or the photos on top. */
    private fun reconcileWebPause(why: String) {
        val covered = !screenOn || screensaver.isShowing
        DashboardActivity.setCovered(covered, if (covered) (if (!screenOn) "screen off" else "photos") else why)
    }

    // YouTube cast receiver: DIAL discovery makes this Portal show up in the cast menu of any YouTube app on the LAN; a
    // cast launches TvAppActivity. fleet (2026-11-15, net diet): OFF by default (pref dialEnabled) - nobody casts from a
    // phone, and the receiver held a multicast lock forever (every LAN multicast frame woke the CPU) and answered every
    // SSDP search. YouTube via HA / watch together (MQTT) do not need it.
    private fun startDial() {
        if (dialServer != null) return
        dialServer = DialServer(
            this,
            friendlyName = { prefs?.deviceName ?: "Portal" },
            onLaunch = { query ->
                Handler(Looper.getMainLooper()).post {
                    if (inCall) {
                        // Don't punt a live call into PiP for a YouTube cast.
                        Log.i(TAG, "cast: launch refused — Portal is on a call")
                        return@post
                    }
                    ScreenControl.wake(this)                       // cast-to-wake
                    lastActivityMs = System.currentTimeMillis()
                    runCatching { TvAppActivity.launch(this, query) }
                        .onFailure { Log.w(TAG, "cast: launch failed: ${it.message}") }
                }
            },
            onStopApp = { TvAppActivity.close() }
        ).also { it.start() }
    }

    private fun stopDial() {
        dialServer?.stop(); dialServer = null
    }

    /** Reconnect the synced player on new server settings, if it's running. */
    fun restartSendspin() {
        if (sendspinPlayer == null) return
        stopSendspin()
        if (prefs?.sendspinEnabled == true) startSendspin()
    }

    private fun stopSendspin() {
        sendspinPlayer?.stop(); sendspinPlayer = null
        sendspinDriving = false; ssTrackKey = ""
        // The overlay is shared with the DLNA speaker — only tear it down if nothing else wants it.
        if (dlnaRenderer == null) { nowPlayingOverlay?.hide(); nowPlayingOverlay = null }
        else nowPlayingOverlay?.hide()
    }

    /** Sendspin pushed new track details — drive the overlay straight off them. */
    private fun onSendspinTrack(t: SendspinPlayer.Track?) {
        ssLastTrack = t
        val overlayOn = prefs?.nowPlayingOverlayEnabled == true
        // Don't climb back over the Alexa bar / intercom orb mid-turn; reclaim re-shows us.
        if (systemAudioActive) { sendspinDriving = t != null; return }
        if (t == null || !overlayOn || inCall || ringing) {
            if (ssTrackKey.isNotEmpty()) { nowPlayingOverlay?.hide(); ssTrackKey = "" }
            sendspinDriving = t != null
            return
        }
        // Sendspin is authoritative while it's playing, so the DLNA/HA path stands down.
        sendspinDriving = true
        ssPlaying = t.playing
        ssDurationMs = t.durationMs
        // Most state messages carry no progress; re-anchoring on those would keep dragging the
        // clock back to a stale snapshot and leave the lyrics trailing the music.
        if (t.progressSeq != ssProgressSeq) {
            ssProgressSeq = t.progressSeq
            ssPosBaseMs = t.positionMs
            ssPosBaseAt = SystemClock.elapsedRealtime()
        }

        val key = "${t.title}|${t.artist}"
        if (key != ssTrackKey) {
            ssTrackKey = key
            Log.i(TAG, "sendspin: now playing '${t.title}' by '${t.artist}' " +
                "pos=${t.positionMs}ms dur=${t.durationMs}ms")
            // artUri is blank: the artwork arrives as bytes on its own channel.
            nowPlayingOverlay?.show(t.title, t.artist, t.album, "", t.playing, 50)
            raiseTalkButtons()
            nowPlayingOverlay?.setLyrics(null)
            thread(isDaemon = true, name = "sendspin-lyrics") {
                val res = Lyrics.fetch(t.artist, t.title, t.album, t.durationMs / 1000)
                val lines = res?.synced
                Log.i(TAG, "sendspin: lyrics for '${t.title}' — " +
                    if (lines.isNullOrEmpty()) "none synced (plain=${res?.plain != null})"
                    else "${lines.size} lines, last at ${lines.last().atMs}ms of ${t.durationMs}ms")
                if (ssTrackKey == key) nowPlayingOverlay?.setLyrics(res)
            }
        } else if (nowPlayingOverlay?.isShowing != true) {
            // ★Same track, but the window is gone — hidden for a call, say. update() only writes
            // into views that no longer exist, and show() is otherwise reached only on a track
            // CHANGE, so without this the screen never came back after a call: the music resumed
            // and the now-playing screen stayed dead until the next song.
            nowPlayingOverlay?.show(t.title, t.artist, t.album, "", t.playing, 50)
        } else {
            nowPlayingOverlay?.update(t.title, t.artist, t.album, "", t.playing)
        }
    }

    private fun stopDlna() {
        maPollRunning = false; maDriving = false; maTrackKey = ""
        dlnaRenderer?.stop(); dlnaRenderer = null
        dlnaTrackKey = ""
        // ★The overlay is SHARED with the Sendspin player. Nulling it here regardless meant that
        // switching the DLNA speaker off destroyed the object Sendspin shows through, and every
        // later show() became a silent no-op on a null — music with no now-playing screen, until
        // the app happened to restart.
        if (sendspinPlayer == null) { nowPlayingOverlay?.hide(); nowPlayingOverlay = null }
        else nowPlayingOverlay?.hide()
    }

    // ── Music Assistant state poller ────────────────────────────────────────────
    // Asks HA what this Portal's MA player is actually playing. Under flow mode the renderer
    // only ever hears about the first track of the queue, so this is the only reliable source
    // of the current title/artist/art/position.

    private fun startMaPoll() {
        if (maPollRunning) return
        maPollRunning = true
        thread(isDaemon = true, name = "ma-poll") {
            while (maPollRunning) {
                runCatching { pollMaOnce() }
                    .onFailure { Log.i("PortalHA", "dlna: MA poll failed: ${it.message}") }
                Thread.sleep(3000)
            }
        }
    }

    private fun pollMaOnce() {
        // Sendspin pushes the real thing — don't let the poller fight it for the overlay.
        if (sendspinDriving) return
        val s = MaControl.poll(this)
        if (s == null) {
            // HA not configured / entity not resolvable → leave the overlay to the DLNA path.
            if (maDriving) { maDriving = false; maTrackKey = "" }
            return
        }
        if (!maDriving) Log.i("PortalHA", "dlna: MA state polling is driving the overlay")
        maDriving = true
        maPlaying = s.playing
        maDurationMs = s.durationMs
        // Re-anchor the clock only when HA actually re-reports the position (track change, seek,
        // pause/resume) — otherwise keep counting on the local monotonic clock. Rebasing on every
        // poll would make the progress twitch with network latency, and it keeps us independent
        // of any clock skew between the Portal and HA.
        if (s.positionStamp != maPosStamp || !s.playing) {
            maPosStamp = s.positionStamp
            maPosBaseMs = s.positionMs
            maPosBaseAt = SystemClock.elapsedRealtime()
        }

        val overlayOn = prefs?.nowPlayingOverlayEnabled == true
        if (!overlayOn || inCall || ringing) {      // deliberate: switch off / call → hide at once
            if (maTrackKey.isNotEmpty()) {
                Log.i("PortalHA", "dlna: overlay hide (overlayOn=$overlayOn inCall=$inCall)")
                nowPlayingOverlay?.hide(); maTrackKey = ""
            }
            maIdlePolls = 0
            return
        }
        if (!s.active) {
            // MA dips to a blank/idle state for a moment between tracks; tearing the overlay down
            // on a single such poll is what made the lyrics view vanish mid-song. Need it to be
            // genuinely idle for a few polls running before we believe it.
            maIdlePolls++
            if (maIdlePolls >= 3 && maTrackKey.isNotEmpty()) {
                Log.i("PortalHA", "dlna: overlay hide (idle, state=${s.state})")
                nowPlayingOverlay?.hide(); maTrackKey = ""
            }
            return
        }
        maIdlePolls = 0
        val key = "${s.title}|${s.artist}"
        if (key != maTrackKey) {
            maTrackKey = key
            maPosStamp = s.positionStamp
            maPosBaseMs = s.positionMs
            maPosBaseAt = SystemClock.elapsedRealtime()
            Log.i("PortalHA", "dlna: MA now playing '${s.title}' by '${s.artist}' " +
                "pos=${s.positionMs}ms dur=${s.durationMs}ms")
            nowPlayingOverlay?.show(s.title, s.artist, s.album, s.artUrl, s.playing,
                dlnaRenderer?.volumePct() ?: 50)
            raiseTalkButtons()
            nowPlayingOverlay?.setLyrics(null)          // clear stale lyrics while fetching
            thread(isDaemon = true, name = "ma-lyrics") {
                val res = Lyrics.fetch(s.artist, s.title, s.album, s.durationMs / 1000)
                if (maTrackKey == key) nowPlayingOverlay?.setLyrics(res)
            }
        } else if (nowPlayingOverlay?.isShowing != true) {
            // Same track but the window is gone (hidden for a call) — update() would write into
            // views that no longer exist; only show() rebuilds it. See onSendspinTrack.
            nowPlayingOverlay?.show(s.title, s.artist, s.album, s.artUrl, s.playing,
                dlnaRenderer?.volumePct() ?: 50)
        } else {
            nowPlayingOverlay?.update(s.title, s.artist, s.album, s.artUrl, s.playing)
        }
    }

    // Renderer transport/track changes → drive the now-playing overlay + lyrics. Fires on the
    // renderer's play thread; all overlay methods post to the main thread themselves.
    private fun onDlnaState(state: String, np: DlnaRenderer.NowPlaying?) {
        if (maDriving) return        // HA/MA polling owns the overlay — its track info is correct
        val overlayOn = prefs?.nowPlayingOverlayEnabled == true
        val active = (state == "PLAYING" || state == "PAUSED_PLAYBACK" || state == "TRANSITIONING") && np != null
        if (!overlayOn || !active || inCall || ringing) {
            if (state == "STOPPED" || state == "NO_MEDIA_PRESENT" || !overlayOn || inCall || ringing)
                nowPlayingOverlay?.hide()
            if (state == "STOPPED" || state == "NO_MEDIA_PRESENT") dlnaTrackKey = ""
            return
        }
        np!!
        val playing = state == "PLAYING"
        val key = "${np.title}|${np.artist}"
        Log.i("PortalHA", "dlna: onState $state title=${np.title} keyChanged=${key != dlnaTrackKey}")
        if (key != dlnaTrackKey) {
            dlnaTrackKey = key
            nowPlayingOverlay?.show(np.title, np.artist, np.album, np.artUri, playing, dlnaRenderer?.volumePct() ?: 50)
            raiseTalkButtons()
            nowPlayingOverlay?.setLyrics(null)              // clear stale lyrics while fetching
            thread(isDaemon = true, name = "dlna-lyrics") {
                val res = Lyrics.fetch(np.artist, np.title, np.album, np.durationSec)
                if (dlnaTrackKey == key) nowPlayingOverlay?.setLyrics(res)   // still the same track
            }
        } else if (nowPlayingOverlay?.isShowing != true) {
            nowPlayingOverlay?.show(np.title, np.artist, np.album, np.artUri, playing,
                dlnaRenderer?.volumePct() ?: 50)
        } else {
            nowPlayingOverlay?.update(np.title, np.artist, np.album, np.artUri, playing)
        }
    }

    // SYSTEM_ALERT_WINDOW permission exempts this from background-start limits.
    // DashboardActivity is singleTask, so this reuses the existing instance.
    private fun reclaimForeground() {
        // Never shove the dashboard over a call — it would PiP it. Ringing counts: pushing the
        // dashboard forward while the phone is ringing is what shrank the incoming-call UI into
        // a picture-in-picture tile instead of leaving it full screen.
        if (inCall || ringing) return
        // Nor over an app the user deliberately opened: waking the screen is not a request to
        // abandon whatever they were watching.
        if (userLeftDashboard || desktopMode) return
        // Nor over our own YouTube screen (it closes itself when the screen goes off).
        if (TvAppActivity.isShowing()) return
        runCatching {
            startActivity(Intent(this, DashboardActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            })
        }.onFailure { Log.w(TAG, "reclaimForeground failed: ${it.message}") }
        keepAlive?.onDashboardStarted("dashboard reclaimed")   // the start just covered a parked assistant
    }

    private fun registerAudioReceiver() {
        audioReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val p = prefs ?: return
                when (intent.action) {
                    AudioManager.ACTION_MICROPHONE_MUTE_CHANGED -> publishMicState(p)
                    "android.media.VOLUME_CHANGED_ACTION" -> {
                        val vol = currentVolumePercent()
                        if (vol != lastVolumePercent) {
                            lastVolumePercent = vol
                            publishRaw(HaDiscovery.volumeStateTopic(p.deviceId), vol.toString(), 1, retained = true)   // fleet: kept, or HA reads an old value after its restart
                        }
                    }
                    "android.media.STREAM_MUTE_CHANGED_ACTION" -> publishVolumeMuteState(p)
                }
            }
        }
        registerReceiver(audioReceiver, IntentFilter().apply {
            addAction(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED)
            addAction("android.media.VOLUME_CHANGED_ACTION")
            addAction("android.media.STREAM_MUTE_CHANGED_ACTION")
        })

        // falcon fires TURN_DONE at the end of EACH turn. But a turn can be one step of a
        // MULTI-TURN dialog — Alexa asks a follow-up ("what's the reminder?") and reopens the
        // mic herself, no wake word. If we reclaim (and return the screen) on the FIRST
        // TURN_DONE, falcon backgrounds → its reopened capture is silenced on A10 → she never
        // hears the answer. So on TURN_DONE we DON'T reclaim immediately: we start a grace
        // window, keeping falcon foreground (behind the cover) + our mic yielded. A follow-up
        // fires another TURN_DONE which resets the timer; we reclaim only once she's truly done.
        alexaTurnDoneReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (wakeIsAlexa && micYieldedForWake) {
                    wakeHandler.removeCallbacks(reclaimDebounce)
                    val sinceListen = System.currentTimeMillis() - lastListenAtMs
                    if (sinceListen in 1..ALEXA_COLD_ABORT_WINDOW_MS &&
                            alexaColdRetries < ALEXA_COLD_MAX_RETRIES) {
                        retryFailedAlexaTurn("TURN_DONE ${sinceListen}ms after LISTEN")
                        return   // hold the yield; the retried turn drives the state from here
                    }
                    // Slower failures look identical to a real turn from timing alone
                    // (measured: an abort 2.7 s in, error speech starting where a genuine
                    // answer would). falcon logs its own ErrorEvent, so ask it instead —
                    // after a beat, because our logcat reader can lag TURN_DONE slightly.
                    if (alexaColdRetries < ALEXA_COLD_MAX_RETRIES) {
                        val listenAt = lastListenAtMs
                        wakeHandler.postDelayed({
                            val errored = (falconReadiness?.lastErrorMs ?: 0L) > listenAt
                            if (errored && micYieldedForWake && wakeIsAlexa &&
                                    lastListenAtMs == listenAt &&           // no newer turn started
                                    alexaColdRetries < ALEXA_COLD_MAX_RETRIES) {
                                retryFailedAlexaTurn("falcon ErrorEvent")
                            }
                        }, ALEXA_ERROR_CHECK_MS)
                    }
                    if (assistantSpeaking()) {
                        // TURN_DONE can arrive while the response audio is still playing
                        // (long answers, stories) — hold; the playback callback starts the
                        // grace once she actually stops talking.
                        wakeSpeakingSeen = true
                        Log.i(TAG, "wake: falcon TURN_DONE but Alexa still speaking -> holding")
                    } else {
                        Log.i(TAG, "wake: falcon TURN_DONE -> grace (${ALEXA_DIALOG_GRACE_MS}ms) for a possible follow-up")
                        wakeHandler.postDelayed(reclaimDebounce, ALEXA_DIALOG_GRACE_MS)
                    }
                }
            }
        }
        if (!bridgeIntercomOff) runCatching {   // review b1-09: never needed on a coexist wall (Alexa wake is off there)
            registerReceiver(alexaTurnDoneReceiver, IntentFilter().apply {
                addAction("com.amazon.alexa.multimodal.falcon.TURN_DONE")
            })
        }

        // Debug: fire the Alexa handoff from adb (no voice needed) — reproduces/verifies
        // cold-start turn failures from the desk. Falcon just listens to the room and ends
        // the turn if nothing is said.
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_ALEXA_WAKE
        debugWakeReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                Log.i(TAG, "wake: DEBUG_ALEXA_WAKE -> fireAlexaHandoff")
                fireAlexaHandoff()
            }
        }
        runCatching {
            registerReceiver(debugWakeReceiver, IntentFilter("com.aeonos.portalha.DEBUG_ALEXA_WAKE"))
        }

        // Debug: toggle experimental RTSP audio from adb (restarts the stream):
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_STREAM_AUDIO --ez on true
        debugAudioReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val on = intent.getBooleanExtra("on", true)
                val p = prefs ?: return
                p.streamAudioEnabled = on
                Log.i(TAG, "camera: DEBUG_STREAM_AUDIO -> $on (restarting stream)")
                commandExecutor.submit {
                    if (rtspStreamer?.isStreaming == true) {
                        rtspStreamer?.stop()
                        runCatching { Thread.sleep(700) }   // port release, as in restart()
                    }
                    applyCameraState(p)
                }
            }
        }
        runCatching {
            registerReceiver(debugAudioReceiver, IntentFilter("com.aeonos.portalha.DEBUG_STREAM_AUDIO"))
        }

        // Debug: exercise the auto-update prompt from adb. With extras, show the
        // dialog with that content (pure UI smoke test); without extras, run a REAL
        // check right now, bypassing the toggle and schedule (prompts only if GitHub
        // actually has a newer, un-skipped version):
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_UPDATE_PROMPT [--es version 9.9 --es notes "…"]
        debugUpdateReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val v = intent.getStringExtra("version")
                if (v == null) {
                    Log.i(TAG, "update: DEBUG_UPDATE_PROMPT -> forcing real check now")
                    maybeAutoUpdateCheck(force = true)
                    return
                }
                startActivity(Intent(this@BridgeService, UpdatePromptActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(UpdatePromptActivity.EXTRA_VERSION, v)
                    .putExtra(UpdatePromptActivity.EXTRA_NOTES, intent.getStringExtra("notes") ?: "")
                    .putExtra(UpdatePromptActivity.EXTRA_APK_URL, intent.getStringExtra("apkUrl") ?: ""))
            }
        }
        runCatching {
            registerReceiver(debugUpdateReceiver, IntentFilter("com.aeonos.portalha.DEBUG_UPDATE_PROMPT"))
        }

        // Debug: score the last ~2.4s of mic audio with the openWakeWord verifiers, so a
        // room's noise floor and a real utterance can be compared when picking a threshold:
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_OWW_SCORE
        // With --es file <path>, scores that WAV instead of the mic buffer (offline harness).
        debugOwwReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val file = intent.getStringExtra("file")
                Thread({
                    if (file != null) wakeDetector?.debugScoreFile(file) else wakeDetector?.debugScore()
                }, "portal-ha-oww-debug").also { it.isDaemon = true }.start()
            }
        }
        runCatching {
            registerReceiver(debugOwwReceiver, IntentFilter("com.aeonos.portalha.DEBUG_OWW_SCORE"))
        }

        // Debug: configure and drive the photo screensaver without typing a URL on the panel.
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_SCREENSAVER --es url http://host:8355
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_SCREENSAVER --es action show|hide
        // "show" bypasses the idle and presence gates so a cold check doesn't mean standing in
        // front of the Portal for two minutes; everything else about the overlay is unchanged.
        debugScreensaverReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val p = prefs ?: return
                intent.getStringExtra("url")?.let {
                    p.screensaverUrl = it
                    p.screensaverEnabled = true
                    Log.i(TAG, "screensaver: url set to '$it' (enabled)")
                }
                when (intent.getStringExtra("action")) {
                    "show" -> {
                        screensaver.show(p.screensaverUrl) { exitScreensaver() }
                        nowPlayingOverlay?.bringToFront(); raiseTalkButtons()
                    }
                    "hide" -> exitScreensaver()
                }
            }
        }
        runCatching {
            registerReceiver(debugScreensaverReceiver, IntentFilter("com.aeonos.portalha.DEBUG_SCREENSAVER"))
        }

        // Debug: fill in the connection settings from adb, so a freshly provisioned Portal
        // doesn't have to be typed into by hand on a touchscreen:
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_CONFIG \
        //     --es name Portal-Go --es broker 192.168.0.39 --ei port 1883 \
        //     --es user mqttuser --es haUrl http://192.168.0.39:8123
        //     --es sendspinUrl ws://192.168.0.39:8927/sendspin   (empty string = back to mDNS)
        //     --es deviceId 0123456789abcdef   (keep the HA device across a re-signed reinstall)
        //     --es cameraId 1   (stream the raw sensor, experimental; empty string = Camera 0)
        //     --es dashboardPath /dashboard-kitchen   (kiosk home on haUrl's HA; empty string = haUrl)
        // ★Deliberately NO password: it would sit in shell history and the device log. That one
        // stays a typed-in-person field.
        debugConfigReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val p = prefs ?: return
                // Assistant keep-alive (AvaKeepAlive, Android 9+):
                //   --ez avaKeepAlive false|true   the switch (HA "Ava Keep-Alive"); true also ends a pause
                //   --ei keepAlivePauseMinutes N   timed pause for setup scripts driving the assistant's
                //                                  own UI (Setup-Ava): off now, back on BY ITSELF after N
                //                                  minutes (max 30); 0 ends it now. The switch is untouched.
                //                                  (--el / --es are accepted too.)
                //   --es keepAlivePackage com.example.ava
                //   --ez keepAliveStatus true      (logs one "keepalive: status ..." line)
                //   --es toggle <name>:on|off     reliability toggles (fast_reconnect, fast_lane); 'list' logs them
                intent.getStringExtra("toggle")?.let { t ->
                    Log.i(TAG, "config: " + if (t.trim() == "list") togglesLine(p) else applyToggle(t, p))
                }
                //   --ez webviewPause true|false  pause the dashboard WebView while not seen (default true)
                if (intent.hasExtra("webviewPause")) {
                    p.webviewPauseHidden = intent.getBooleanExtra("webviewPause", true)
                    reconcileWebPause("pref")
                    Log.i(TAG, "config: webview pause while hidden ${p.webviewPauseHidden} - ${DashboardActivity.webPauseStatus()}")
                }
                //   --ez dialEnabled true|false   YouTube phone-cast (DIAL) receiver (fleet default off)
                if (intent.hasExtra("dialEnabled")) {
                    val on = intent.getBooleanExtra("dialEnabled", false)
                    p.dialEnabled = on
                    if (on) startDial() else stopDial()
                    Log.i(TAG, "config: DIAL cast receiver ${if (on) "ON" else "OFF"}")
                }
                if (intent.hasExtra("avaKeepAlive")) {
                    val on = intent.getBooleanExtra("avaKeepAlive", true)
                    p.avaKeepAlive = on
                    if (on && p.keepAlivePausedUntil != 0L) { p.keepAlivePausedUntil = 0L; keepAlive?.pauseUntil(0L) }
                    keepAlive?.setEnabled(on)
                    publishAvaKeepAliveState(p)
                    Log.i(TAG, "config: ava keep-alive ${if (on) "ON" else "OFF"}")
                }
                //   --ei settingsUnlockMinutes N               review x10-02: settings screens unlocked N min (0 = lock again)
                if (intent.hasExtra("settingsUnlockMinutes")) {
                    @Suppress("DEPRECATION")
                    val n = when (val v = intent.extras?.get("settingsUnlockMinutes")) { is Number -> v.toInt(); is String -> v.trim().toIntOrNull() ?: 0; else -> 0 }
                    SettingsLock.unlock(this@BridgeService, n)
                }
                if (intent.hasExtra("keepAlivePauseMinutes")) {
                    @Suppress("DEPRECATION")
                    val n = when (val v = intent.extras?.get("keepAlivePauseMinutes")) {
                        is Number -> v.toLong()
                        is String -> v.trim().toLongOrNull() ?: 0L
                        else -> 0L
                    }.coerceIn(0L, AvaKeepAlive.MAX_PAUSE_MINUTES.toLong())
                    val until = if (n > 0L) System.currentTimeMillis() + n * 60_000L else 0L
                    p.keepAlivePausedUntil = until
                    keepAlive?.pauseUntil(until)
                    Log.i(TAG, if (n > 0L) "config: ava keep-alive paused for $n min (switch ${if (p.avaKeepAlive) "on" else "off"})"
                               else "config: ava keep-alive pause ended")
                }
                intent.getStringExtra("keepAlivePackage")?.let {
                    p.keepAlivePackage = it
                    keepAlive?.setPackage(p.keepAlivePackage)
                }
                if (intent.getBooleanExtra("keepAliveStatus", false)) {
                    Log.i(TAG, keepAlive?.status() ?: "keepalive: status n/a (service starting)")
                }
                // Soft self-heal (SelfHeal):
                //   --ez selfHeal true|false                   the switch (HA "Self Heal")
                //   --es selfHealTest mqtt|stream|webview|none fake that check failing until its action fired once
                //   --ez selfHealTick true                     run one check now (counts as a tick)
                //   --ez selfHealStatus true                   logs one "status ..." line (tag SelfHeal) + the crash recorder line
                //   --es selfHealTest lan                      fake the lan check failing (Android 9: real WifiManager.reconnect())
                //   --es lanProbe host[:port]                  the lan check's second target ('' = broker /24 .1:80)
                if (intent.hasExtra("selfHeal")) {
                    val on = intent.getBooleanExtra("selfHeal", true)
                    p.selfHeal = on
                    selfHeal?.setEnabled(on)
                    publishSelfHealSwitchState(p)
                }
                intent.getStringExtra("selfHealTest")?.let { selfHeal?.setTest(it) }
                intent.getStringExtra("lanProbe")?.let { v ->
                    p.lanProbe = v
                    Log.i("SelfHeal", "config: lan probe = ${lanProbeTarget(p)?.let { "${it.first}:${it.second}" } ?: "none"}")
                }
                if (intent.getBooleanExtra("selfHealTick", false)) selfHeal?.tickNow()
                // Stream rotation (fleet):
                //   --ei streamRotation 0|90|180|270   the landscape base (= the Rotate Stream button)
                //   --ez streamAutoRotate true|false   aloha: add the display rotation on top (default true)
                //   --ei streamAutoRotateSign 1|-1     direction of that delta (calibration)
                //   --ez rotationStatus true           logs one "rotation: status ..." line
                if (intent.hasExtra("streamRotation") || intent.hasExtra("streamAutoRotate") || intent.hasExtra("streamAutoRotateSign")) {
                    if (intent.hasExtra("streamRotation"))
                        p.streamRotation = ((intent.getIntExtra("streamRotation", 0) / 90 * 90) % 360 + 360) % 360
                    if (intent.hasExtra("streamAutoRotate")) p.streamAutoRotate = intent.getBooleanExtra("streamAutoRotate", true)
                    if (intent.hasExtra("streamAutoRotateSign")) p.streamAutoRotateSign = intent.getIntExtra("streamAutoRotateSign", 1)
                    commandExecutor.submit {
                        cameraStream?.rotation = p.streamRotation
                        rtspStreamer?.let { r ->
                            val auto = if (isAloha) displayAutoRotation(p) else r.autoRotation
                            if (r.rotationOffset != p.streamRotation || r.autoRotation != auto) {
                                r.rotationOffset = p.streamRotation; r.autoRotation = auto
                                if (r.isStreaming) restartStream(r, "config rotation")
                            }
                        }
                        Log.i(TAG, "config: " + rotationStatus())
                    }
                }
                if (intent.getBooleanExtra("rotationStatus", false)) Log.i(TAG, rotationStatus())
                // Camera view (fleet, SmartCamera.kt): --es cameraView wide|auto|fixed:x,y,scale|size:WxH|status
                intent.getStringExtra("cameraView")?.let { v -> handleCameraViewCommand(v, p) }
                // --es cameraEncoder '{"fps":10,"bitrate":1200000,"iframe_s":2,"mode":"vbr"}' | status | reset
                intent.getStringExtra("cameraEncoder")?.let { v -> handleCameraEncoderCommand(v, p) }
                // --es displayDensity <dpi|dpi!|reset|status>  (DisplayDensity; 100..320, SDK 28 only with '!')
                intent.getStringExtra("displayDensity")?.let { v -> handleDisplayDensityCommand(v, p) }
                // --ez desktopMode true|false (DesktopMode: launcher in front on purpose), --ei desktopMinutes N (5..240)
                if (intent.hasExtra("desktopMinutes")) handleDesktopMinutesCommand(intent.getIntExtra("desktopMinutes", 60).toString(), p)
                if (intent.hasExtra("desktopMode")) handleDesktopCommand(if (intent.getBooleanExtra("desktopMode", false)) "ON" else "OFF")
                // --es desktopButtonTap dashboard|back (injected touch on the floating button), --ez desktopStatus true
                intent.getStringExtra("desktopButtonTap")?.let { v -> handleDesktopCommand("BUTTON_TAP:" + v) }
                if (intent.getBooleanExtra("desktopStatus", false)) handleDesktopCommand("STATUS")
                //   --ez rtspStatus true                       logs one "rtsp: status ..." line (clients, progress, evictions)
                if (intent.getBooleanExtra("rtspStatus", false)) {
                    Log.i(TAG, rtspStreamer?.rtspStatus() ?: "rtsp: status streamer not created")
                }
                //   --ez avaCloseOverlays true                 Ava's ACTION_EXIT_FULLSCREEN_OVERLAYS (clears its setup tip)
                if (intent.getBooleanExtra("avaCloseOverlays", false)) closeAvaOverlays("adb")
                if (intent.getBooleanExtra("selfHealStatus", false)) {
                    Log.i("SelfHeal", selfHeal?.status() ?: "status n/a (service starting)")
                    Log.i("SelfHeal", CrashRecorder.status())
                }
                // YouTube screen (TvAppActivity standalone):
                //   --ez youtube true|false        open / close (= HA "YouTube" / "YouTube Close")
                //   --es youtubeVideo <id>         open on that video
                //   --es youtubeKey up|down|left|right|ok|back|playpause   press a pad key
                //   --ez youtubeStatus true        logs one "youtube: status ..." line
                if (intent.hasExtra("youtube")) {
                    if (intent.getBooleanExtra("youtube", true)) openYouTube("adb") else closeYouTube("adb")
                }
                intent.getStringExtra("youtubeVideo")?.let { openYouTube("adb", it.trim()) }
                intent.getStringExtra("youtubeKey")?.let { k ->
                    if (!TvAppActivity.pressKey(k)) Log.i(TAG, "youtube: key '$k' ignored - not showing")
                }
                if (intent.getBooleanExtra("youtubeStatus", false)) Log.i(TAG, TvAppActivity.status())
                // Watch together:
                //   --es watch '<json>'           a command as if from MQTT portal/watch/set (local only)
                //   --ei watchCalibrationMs N     this Portal's audio-latency calibration (+ = later)
                //   --ez watchStatus true         logs one "watch: ..." line (session, state, clock)
                //   --es syncClock <host>         one SNTP burst now against <host> (logs the result)
                intent.getStringExtra("watch")?.let { j -> wakeHandler.post { watch.handle(j) } }
                if (intent.hasExtra("watchCalibrationMs")) {
                    p.watchCalibrationMs = intent.getIntExtra("watchCalibrationMs", 0)
                    Log.i(TAG, "config: watch calibration ${p.watchCalibrationMs} ms")
                }
                if (intent.getBooleanExtra("watchStatus", false)) Log.i(TAG, watch.status())
                intent.getStringExtra("syncClock")?.let { h -> Thread { SyncClock.syncBlocking(h); Log.i(TAG, SyncClock.status()) }.start() }
                //   --es youtubeTouch touch|native|pad  how touches drive the YouTube screen (kept; applies at once)
                intent.getStringExtra("youtubeTouch")?.let { m ->
                    p.youtubeTouch = m
                    TvAppActivity.setTouchMode(p.youtubeTouch)
                    Log.i(TAG, "config: youtube touch '${p.youtubeTouch}'")
                }
                var changed = false
                intent.getStringExtra("name")?.let { p.deviceName = it; changed = true }
                intent.getStringExtra("broker")?.let { p.brokerHost = it; changed = true }
                intent.getStringExtra("user")?.let { p.username = it; changed = true }
                intent.getStringExtra("haUrl")?.let { p.haUrl = it; changed = true }
                intent.getStringExtra("deviceId")?.let {
                    if (it.trim().lowercase() != p.deviceId) { p.setDeviceId(it); changed = true }
                }
                if (intent.hasExtra("port")) {
                    p.brokerPort = intent.getIntExtra("port", 1883); changed = true
                }
                // No reconnect needed: applied (and echoed to HA) like the HA text entity.
                intent.getStringExtra("dashboardPath")?.let { path ->
                    commandExecutor.submit { runCatching { handleDashboardPathCommand(path, p) } }
                }
                intent.getStringExtra("cameraId")?.let { id ->
                    if (id.trim() != p.streamCameraId) {
                        p.streamCameraId = id
                        Log.i(TAG, "config: stream camera '${p.streamCameraId}' (blank = Camera 0)")
                        commandExecutor.submit {
                            rtspStreamer?.let {
                                it.cameraId = p.streamCameraId
                                if (it.isStreaming) restartStream(it, "config camera id")
                            }
                        }
                    }
                    if (!changed) return
                }
                intent.getStringExtra("sendspinUrl")?.let { url ->
                    if (url.trim() != p.sendspinServerUrl) {
                        p.sendspinServerUrl = url
                        Log.i(TAG, "config: sendspin server '${p.sendspinServerUrl}' (blank = mDNS)")
                        restartSendspin()
                    }
                    if (!changed) return
                }
                if (!changed) return
                Log.i(TAG, "config: id='${p.deviceId}' name='${p.deviceName}' broker='${p.brokerHost}:${p.brokerPort}' " +
                    "user='${p.username}' haUrl='${p.haUrl}' (password unchanged)")
                // Reconnect on the new details rather than waiting for a restart.
                restartMqtt()
            }
        }
        runCatching {
            registerReceiver(debugConfigReceiver, IntentFilter("com.aeonos.portalha.DEBUG_CONFIG"))
        }

        // Debug: open a settings screen from adb. The settings activities are
        // exported=false (nothing else should be able to launch them), so `am start`
        // is refused — this is the smoke-test route after UI changes:
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_OPEN_SCREEN --es screen VoiceSettingsActivity
        debugScreenReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val name = intent.getStringExtra("screen") ?: return
                runCatching {
                    startActivity(Intent().setClassName(packageName, "$packageName.$name")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    Log.i(TAG, "debug: opened $name")
                }.onFailure { Log.w(TAG, "debug: could not open '$name': ${it.message}") }
            }
        }
        runCatching {
            registerReceiver(debugScreenReceiver, IntentFilter("com.aeonos.portalha.DEBUG_OPEN_SCREEN"))
        }

        // Debug: place an outbound Meta call from adb, e.g.:
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_PLACE_CALL --es self <selfFbid> --es to <calleeFbid> [--ez video true]
        debugCallReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val self = intent.getStringExtra("self") ?: ""
                val to = intent.getStringExtra("to") ?: ""
                val video = intent.getBooleanExtra("video", false)
                Log.i(TAG, "call: DEBUG_PLACE_CALL self=$self to=$to video=$video")
                PortalCaller.placeCall(this@BridgeService, self, to, video)
            }
        }
        runCatching {
            registerReceiver(debugCallReceiver, IntentFilter("com.aeonos.portalha.DEBUG_PLACE_CALL"))
        }

        // Debug: exercise the Calls auto-return without waiting the full minutes. The seconds
        // value overrides callReturnMinutes until the next restart; 0 restores the pref.
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_CALL_RETURN --ei secs 10
        debugCallReturnReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                callReturnDebugSecs = intent.getIntExtra("secs", 0)
                Log.i(TAG, "calls: DEBUG_CALL_RETURN override = ${callReturnDebugSecs}s (0 = use pref)")
                timeoutHandler.post { runCatching { checkCallReturn() } }
            }
        }
        runCatching {
            registerReceiver(debugCallReturnReceiver, IntentFilter("com.aeonos.portalha.DEBUG_CALL_RETURN"))
        }

        // Debug: inject a tap at a screen fraction to verify gesture dispatch / find the spot
        // that dismisses the launcher photo home.
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_TAP --ef fx 0.5 --ef fy 0.06
        debugTapReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val fx = intent.getFloatExtra("fx", 0.5f)
                val fy = intent.getFloatExtra("fy", 0.5f)
                Log.i(TAG, "calls: DEBUG_TAP ($fx,$fy)")
                ScreenAccessibility.instance?.tapFraction(fx, fy)
                    ?: Log.w(TAG, "calls: DEBUG_TAP — no accessibility service")
            }
        }
        runCatching {
            registerReceiver(debugTapReceiver, IntentFilter("com.aeonos.portalha.DEBUG_TAP"))
        }

        // Debug: the HA navigate command without a broker, same payloads:
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_NAVIGATE --es payload /lovelace/cameras
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_NAVIGATE --es payload '{"path":"/x","seconds":30}'
        //   adb shell am broadcast -a com.aeonos.portalha.DEBUG_NAVIGATE --es payload home
        debugNavigateReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val p = prefs ?: return
                val payload = intent.getStringExtra("payload") ?: ""
                commandExecutor.submit { runCatching { handleNavigateCommand(payload, p) } }
            }
        }
        runCatching {
            registerReceiver(debugNavigateReceiver, IntentFilter("com.aeonos.portalha.DEBUG_NAVIGATE"))
        }
    }

    // ── MQTT loop ─────────────────────────────────────────────────────────────

    /**
     * Drop the current broker connection so [mqttLoop] rebuilds it from the current prefs.
     * Used after the connection settings are changed from outside the UI; the loop's own retry
     * is what actually reconnects, so this only has to make the existing session end.
     */
    private fun restartMqtt() {
        val c = mqtt
        mqtt = null
        c?.let { disconnectBounded(it) }
        wakeMqttLoop()
        Log.i(TAG, "config: dropped the broker connection — reconnecting with the new settings")
    }

    // fleet (2026-11-15, reliability): Paho's MqttClient.disconnect(long) waits for its token with NO timeout
    // (waitForCompletion()), so on a half-dead link the caller could hang for good - restartMqtt runs on the self-heal
    // thread (its MQTT fix would wedge every later self-heal check) and onDestroy on the main thread (ANR). The forcible
    // variant sends the same DISCONNECT (clean: no last will) and gives up after [timeoutMs].
    private fun disconnectBounded(c: MqttClient, timeoutMs: Long = 2_000L) {
        runCatching { c.disconnectForcibly(0L, timeoutMs) }
    }

    // ── Opt-in toggles (reliability pass 2026-11-15; Prefs.toggle, all default OFF = old behaviour) ──────────────
    //  fast_reconnect : (no effect since 2026-11-20, see below) a network that becomes available cuts the MQTT reconnect
    //                   backoff short (0-2 s jitter) - the Portal reconnects as soon as Wi-Fi is back instead of up to 15 s later.
    //  fast_lane     : navigate, screen on/off, show dashboard and screensaver dismiss run on their own command thread,
    //                   so an alert never waits behind a slow command (a camera restart, a stream re-prepare: seconds).
    //  webview_destroy: DashboardActivity.onDestroy calls WebView.destroy() (no native WebView left behind per recreate).
    //  burst_pipeline : discovery configs published pipelined (32 in flight) instead of one PUBACK wait each; since
    //                   2026-11-20 (review b1-02) also the connect's first states and the publisher thread (16 in flight).
    //  mqtt_stale_check: self-heal treats a 'connected' session with nothing received for 100 s as down (-> reconnect).
    //  top_swipe      : (2026-11-16) a downward swipe from the middle of the top edge opens desktop mode (TopSwipeOverlay).
    //  intercom_off   : (2026-11-20, review b1-09) with coexist on, no talk buttons and 2-way off: the Bridge's own intercom,
    //                   2-way engine, voice announce, their mic probe / MQTT subscriptions / presence and the Alexa TURN_DONE
    //                   receiver are not created. Applies at the next service start (control/set restart_service).
    //  fast_reconnect : since 2026-11-20 (review b1-03) the network wake is ALWAYS on; the toggle is kept so old commands
    //                   still answer, it no longer changes anything.
    //  modern_frontend: (2026-11-21, speed B2 PILOT, default off) the dashboard WebView says Chrome/132 so HA serves its
    //                   modern frontend build (Chromium 131 gets the legacy ES5 one); applied at once with one page reload.
    private val TOGGLES = listOf("fast_reconnect", "fast_lane", "webview_destroy", "burst_pipeline", "mqtt_stale_check", "top_swipe",
        "intercom_off", "modern_frontend", "raw_sensors", "rtp_fit_mss")
    private fun toggleOn(name: String) = prefs?.toggle(name) == true
    private fun togglesLine(p: Prefs) = "toggles: " + TOGGLES.joinToString(" ") { "$it=${if (p.toggle(it)) "on" else "off"}" }
    /** "<name>:on|off" -> applied line, or an error. */
    private fun applyToggle(arg: String, p: Prefs): String {
        val name = arg.substringBefore(':').trim().lowercase()
        val v = arg.substringAfter(':', "").trim().lowercase()
        if (name !in TOGGLES) return "unknown toggle '$name' (${TOGGLES.joinToString()})"
        if (v != "on" && v != "off") return "toggle $name: use on|off"
        p.setToggle(name, v == "on")
        if (name == "top_swipe") wakeHandler.post { applyTopSwipe() }
        if (name == "modern_frontend") DashboardActivity.applyUserAgentNow()
        if (name == "rtp_fit_mss") applyRtspClientPrefs(p)   // new clients (a restart_stream applies it to Frigate's)
        if (name == "raw_sensors") {
            sensorBridge?.rawSensors = v == "on"
            commandExecutor.submit { runCatching { mqtt?.let { if (it.isConnected) publishDiscovery(it, p) } } }
        }
        val note = when (name) {
            "intercom_off" -> " (applies at the next service start: restart_service)"
            "fast_reconnect" -> " (no effect since 2026-11-20: the network wake is always on)"
            else -> ""
        }
        return "toggle $name=$v$note | ${togglesLine(p)}"
    }

    // The reconnect backoff waits on this monitor; a network coming up wakes it. The flag is cleared when a connect attempt
    // starts (mqttLoop), not here: a wake that lands between a failed attempt and this wait is kept (review b1-03).
    private val backoffWake = Object()
    @Volatile private var backoffWoken = false
    private fun waitBackoff(ms: Long) {
        synchronized(backoffWake) {
            val end = android.os.SystemClock.elapsedRealtime() + ms
            while (!backoffWoken && running.get()) {
                val left = end - android.os.SystemClock.elapsedRealtime()
                if (left <= 0) break
                try { backoffWake.wait(left) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return }
            }
        }
        if (backoffWoken) { Log.i(TAG, "mqtt: network available - reconnecting now"); sleep((Math.random() * 2_000).toLong()) }
    }
    // fleet (2026-11-20, review b1-03): registered on every Bridge (was only with the fast_reconnect toggle - the Coffee
    // Area pilot): a Wi-Fi that comes back cuts the reconnect backoff short instead of waiting up to 15 s more.
    private var netCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private fun ensureNetworkCallback() {
        if (netCallback != null) return
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                if (mqtt?.isConnected == true) return
                synchronized(backoffWake) { backoffWoken = true; backoffWake.notifyAll() }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb); netCallback = cb }
            .onFailure { Log.w(TAG, "mqtt: network callback failed: ${it.message}") }
    }

    // Fast lane (toggle fast_lane): the UI commands an alert needs, on their own single thread.
    private val fastExecutor = WatchedExecutor("portal-ha-cmd-fast")
    private fun isFastLane(topic: String, p: Prefs): Boolean =
        topic == HaDiscovery.navigateCommandTopic(p.deviceId) || topic == HaDiscovery.NAVIGATE_FLEET_TOPIC ||
            topic == HaDiscovery.commandTopic(p.deviceId) || topic == HaDiscovery.showDashboardCommandTopic(p.deviceId) ||
            topic == HaDiscovery.screensaverDismissCommandTopic(p.deviceId) || topic == HaDiscovery.SCREENSAVER_FLEET_DISMISS_TOPIC

    // Command-thread watch: which task the single command thread is in (an MQTT command topic or an internal camera
    // task), since when. A task stuck there holds up every later command (navigate, screen, alerts) and every camera
    // start / restart. fleet (2026-11-20, review b1-01) WATCHDOG on the 15 s tick: busy > 90 s = the thread's stack
    // trace -> crash/stuck-cmd-<stamp>.txt and self-heal sensor 'failing' (cleared when the task ends). control/set and
    // selfheal/set run on their own thread, so 'status' and 'restart_service' still answer during the hang. A process
    // self-restart after 3 min is NOT built (held: whole-process restarts need Fabio's OK).
    private var cmdBusyLogged = 0L
    private var cmdStuckDumped = 0L
    @Volatile private var cmdStuckFault = false
    private fun cmdBusyLine(): String {
        val ms = commandExecutor.busyMs()
        return if (ms == 0L) "cmd idle" else "cmd busy ${ms / 1000}s on '${commandExecutor.busyLabel}'"
    }

    private fun threadStack(t: Thread?): String =
        t?.stackTrace?.joinToString("\n") { "    at $it" } ?: "    (thread not started)"

    private fun checkCommandThread() {
        val t = commandExecutor.busySince
        if (t == 0L) {
            if (cmdStuckFault) { cmdStuckFault = false; selfHeal?.setExternalFault(null); Log.i(TAG, "command thread: free again") }
            return
        }
        val age = android.os.SystemClock.elapsedRealtime() - t
        val label = commandExecutor.busyLabel
        if (age > 60_000L && t != cmdBusyLogged) {
            cmdBusyLogged = t
            Log.w(TAG, "command thread: still in '$label' after ${age / 1000} s - later commands wait (fast_lane toggle bypasses it for alerts)")
        }
        if (age > CMD_STUCK_DUMP_MS && t != cmdStuckDumped) {
            cmdStuckDumped = t
            val stack = threadStack(commandExecutor.thread)
            CrashRecorder.writeNote(this, "stuck-cmd", "command thread busy ${age / 1000} s in '$label'\n\n$stack\n")
            Log.e(TAG, "command thread: STUCK ${age / 1000} s in '$label' - stack saved (crash/stuck-cmd-*.txt)\n$stack")
            cmdStuckFault = true
            selfHeal?.setExternalFault("command thread stuck in '$label' since ${isoTime(System.currentTimeMillis() - age)}")
        }
    }

    // The session loop waits on this instead of a plain 5 s sleep: a lost / dropped session is noticed at once.
    private val mqttWake = Object()
    private fun wakeMqttLoop() { synchronized(mqttWake) { mqttWake.notifyAll() } }
    private fun waitMqttWake(ms: Long) {
        synchronized(mqttWake) { try { mqttWake.wait(ms) } catch (e: InterruptedException) { Thread.currentThread().interrupt() } }
    }

    // fleet (2026-10-08): reconnect backoff 5 s -> 10 s -> 15 s cap (was 60 s) with up to +20 % jitter, so a
    // Portal is back within ~15 s of the broker / LAN returning and 16 Portals don't hit it in lockstep.
    // fleet (2026-11-20, review b1-03): a session that ENDED (lost link, dropped by self-heal / restartMqtt) after running a
    // while is followed by an attempt within 0-1 s - the fixed 5-6 s wait made every Wi-Fi blip ~6 s longer for HA. The
    // 5/10/15 s backoff still applies after a FAILED attempt and after a session shorter than MQTT_SHORT_SESSION_MS (two
    // clients with one id kicking each other must not loop fast).
    @Volatile private var mqttSessionUpMs = 0L
    // review b1-04: failed connects (all) and the ones that ran into the 30 s CONNACK wait - control/set 'status'.
    private val mqttConnectFailures = java.util.concurrent.atomic.AtomicLong()
    private val mqttConnectTimeouts = java.util.concurrent.atomic.AtomicLong()
    private fun mqttLoop() {
        var backoff = MQTT_BACKOFF_MIN_MS
        while (running.get()) {
            synchronized(backoffWake) { backoffWoken = false }
            mqttSessionUpMs = 0L
            try {
                connectAndRun()
                backoff = MQTT_BACKOFF_MIN_MS
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                Log.w(TAG, "MQTT error, retry in ~${backoff / 1000}s: ${e.message}")
            }
            if (!running.get()) break
            // A session that was up long enough, however it ended (lost link or a failed publish inside it).
            val up = mqttSessionUpMs
            if (up != 0L && android.os.SystemClock.elapsedRealtime() - up >= MQTT_SHORT_SESSION_MS) {
                backoff = MQTT_BACKOFF_MIN_MS
                val j = (Math.random() * MQTT_QUICK_RETRY_MAX_MS).toLong()
                Log.i(TAG, "mqtt: session ended - reconnecting in ${j} ms")
                waitBackoff(j)
                continue   // backoff stays at the minimum for a failure right after this
            }
            waitBackoff(backoff + (Math.random() * backoff * 0.2).toLong())
            backoff = minOf(backoff * 2, MQTT_BACKOFF_MAX_MS)
        }
    }

    /**
     * Clean stop: publish 'offline' (retained) on the availability topic. Bounded: runs on a helper thread and
     * waits at most [MQTT_OFFLINE_PUBLISH_WAIT_MS] (onDestroy is on the main thread).
     */
    private fun publishOfflineBeforeStop() {
        val c = mqtt ?: return
        val id = prefs?.deviceId ?: return
        if (!c.isConnected) return
        val t = Thread({
            runCatching {
                c.publish(HaDiscovery.availabilityTopic(id),
                    MqttMessage(HaDiscovery.AVAILABILITY_OFFLINE.toByteArray()).also { it.qos = 1; it.isRetained = true })
                Log.i(TAG, "mqtt: published availability offline (clean stop)")
            }.onFailure { Log.w(TAG, "mqtt: offline publish on stop failed: ${it.message}") }
        }, "portal-ha-mqtt-offline")
        t.isDaemon = true
        t.start()
        runCatching { t.join(MQTT_OFFLINE_PUBLISH_WAIT_MS) }
    }

    private fun retainedCommandTopic(topic: String): Boolean {
        val id = prefs?.deviceId ?: return false
        if (!topic.startsWith("portal/$id/")) return topic == "portal/navigate" || topic == "portal/dismiss_screensaver"
        return topic.endsWith("/set") || topic.endsWith("/command") || topic.endsWith("/navigate")
    }

    private fun connectAndRun() {
        val p = prefs ?: Prefs(this).also { prefs = it }
        val client = MqttClient(p.brokerUri, "portalha-${p.deviceId.take(8)}", MemoryPersistence())
        // Safety net: cap how long any synchronous operation can block, so an
        // unforeseen blocking call degrades to a 30s hiccup instead of a permanent hang.
        client.timeToWait = 30_000L

        client.setCallback(object : MqttCallback {
            // fleet (2026-11-09, audit bridge-code.4): only THIS client's loss clears the reference. The client id is fixed,
            // so a new session takes the old one over at the broker and the OLD client's connectionLost fired after the
            // new one was stored - it nulled the live session and every publish was silently dropped (a 'zombie').
            override fun connectionLost(cause: Throwable?) {
                Log.w(TAG, "Connection lost: ${cause?.message}")
                if (mqtt === client) mqtt = null
                wakeMqttLoop()
            }
            override fun messageArrived(topic: String, msg: MqttMessage) {
                lastMqttInboundMs = android.os.SystemClock.elapsedRealtime()
                // Intercom traffic is binary (PCM audio) and must NOT be string-
                // decoded or run on the command executor — route it straight to
                // the manager from the raw bytes. handleRawMessage is non-blocking.
                if (intercom?.handleRawMessage(topic, msg.payload) == true) return
                // fleet (2026-11-22, review b4-03): a command that arrives RETAINED (none of ours is sent that way) would run
                // again after every reconnect (a retained restart_service = a loop). Dropped and cleared; state-like topics
                // that are retained on purpose (watch members, HA birth, the fleet's own availability) pass.
                if (msg.isRetained && retainedCommandTopic(topic)) {
                    Log.w(TAG, "mqtt: retained command on $topic ignored and cleared")
                    runCatching { mqtt?.publish(topic, ByteArray(0), 1, true) }
                    return
                }
                val payload = msg.toString().trim()
                // fleet (2026-11-15): never log the HA token (it went to logcat - and from there into the crash/exit dumps
                // on /sdcard that the Fleet Agent serves); cap other payloads at 300 chars.
                val shown = when {
                    topic == HaDiscovery.haTokenCommandTopic(p.deviceId) -> "<redacted, ${payload.length} chars>"
                    topic == rtspAuthTopic(p.deviceId) -> "<redacted, ${payload.length} chars>"
                    payload.length > 300 -> payload.take(300) + "... (${payload.length} chars)"
                    else -> payload
                }
                Log.i(TAG, "messageArrived: topic=$topic payload=$shown")
                runCatching {
                    val ex = when {
                        topic == controlTopic(p.deviceId) || topic == HaDiscovery.selfHealCommandTopic(p.deviceId) -> controlExecutor
                        p.toggle("fast_lane") && isFastLane(topic, p) -> fastExecutor
                        else -> commandExecutor
                    }
                    ex.submit(topic) {
                        runCatching { handleMessage(topic, payload, p) }
                            .onFailure { Log.w(TAG, "command handler failed: ${it.message}") }
                    }
                }
            }
            // fleet (2026-11-16, review): no inbound mark here - Paho calls deliveryComplete for QoS-0 sends as soon as they
            // hit the socket, so a half-open link looked alive. PUBACK/PINGRESP are in Paho's own lastInboundActivity.
            override fun deliveryComplete(token: IMqttDeliveryToken?) {}
        })

        // fleet (2026-11-20, review b1-04): Paho 1.2.5's blocking connect is a 30 s wait on an async connect (no CONNACK
        // timer). When the broker accepts TCP but never answers (HA / Mosquitto hung or starting) that wait throws while
        // the client keeps its receiver / sender / callback threads and its socket - one leaked set per attempt (~45 s)
        // until the process dies, and a late CONNACK could let the orphan kick the live session. Any failure closes it.
        try {
            client.connect(MqttConnectOptions().apply {
                isCleanSession = true
                // fleet (2026-10-08): 10 s connect timeout (was 15); keepalive 30 s = the broker fires the last will
                // ~45 s (1.5 x keepalive) after the link dies, Paho notices a dead link within ~30-60 s.
                connectionTimeout = MQTT_CONNECT_TIMEOUT_S
                keepAliveInterval = MQTT_KEEPALIVE_S
                maxInflight = 100
                if (p.username.isNotEmpty()) { userName = p.username; password = p.password.toCharArray() }
                // Last will = every per-Portal entity unavailable in HA (availability_topic in each discovery
                // config). Was screen OFF (retained) - only one will per session, availability covers it.
                setWill(HaDiscovery.availabilityTopic(p.deviceId), HaDiscovery.AVAILABILITY_OFFLINE.toByteArray(), 1, true)
            })
        } catch (e: Throwable) {
            mqttConnectFailures.incrementAndGet()
            if (e is MqttException && e.reasonCode == MqttException.REASON_CODE_CLIENT_TIMEOUT.toInt()) mqttConnectTimeouts.incrementAndGet()
            runCatching { client.disconnectForcibly(0L, 1_000L) }
            runCatching { client.close() }
            throw e
        }
        // A restart_service while this connect was in flight: this instance is being destroyed - its session would take the
        // new instance's (same client id) over once. Drop it quietly (review b1-x1).
        if (!running.get() || destroyed) {
            Log.i(TAG, "mqtt: connected after the service stopped - dropping this session")
            disconnectBounded(client, 1_000L)
            runCatching { client.close() }
            return
        }
        mqtt = client
        mqttSessionUpMs = android.os.SystemClock.elapsedRealtime()
        Log.i(TAG, "MQTT connected to ${p.brokerUri}")
        // fleet (2026-11-09, audit bridge-code.4): the whole connect burst is inside the try/finally - a publish or
        // subscribe that timed out here used to leave a CONNECTED client nobody referenced or disconnected.
        try {
        // fleet (2026-11-20, review b1-02): purge -> SUBSCRIBE -> online. The ~28 purges of retained commands left by old
        // builds go out pipelined (one round trip instead of 28) and BEFORE subscribing, so the broker has nothing stale to
        // replay at us (screen OFF, camera OFF, ...); 'online' comes only once we can hear commands - HA used to show the
        // Portal available while it was still deaf (~9 s on Office's link). The broker handles one connection's packets
        // in order, so the purges are done before the SUBSCRIBE takes effect.
        publishPipelined(client, HaDiscovery.commandTopics(p.deviceId).map { it to "" })

        // Subscriptions
        listOfNotNull(
            HaDiscovery.commandTopic(p.deviceId),
            HaDiscovery.sensitivityCommandTopic(p.deviceId),
            HaDiscovery.micMuteCommandTopic(p.deviceId),
            HaDiscovery.volumeCommandTopic(p.deviceId),
            HaDiscovery.volumeMuteCommandTopic(p.deviceId),
            HaDiscovery.soundCommandTopic(p.deviceId),
            HaDiscovery.showDashboardCommandTopic(p.deviceId),
            HaDiscovery.screensaverCommandTopic(p.deviceId),
            HaDiscovery.screensaverDismissCommandTopic(p.deviceId),
            HaDiscovery.avaOverlaysCloseCommandTopic(p.deviceId),
            HaDiscovery.screensaverHoldCommandTopic(p.deviceId),
            HaDiscovery.screensaverBrightnessCommandTopic(p.deviceId),
            // Shared across the fleet, so one HA action clears the photos everywhere.
            HaDiscovery.SCREENSAVER_FLEET_DISMISS_TOPIC,
            HaDiscovery.navigateCommandTopic(p.deviceId),
            // Likewise one publish points every Portal at a page (never purged at connect:
            // an empty retained publish there would send every other Portal home).
            HaDiscovery.NAVIGATE_FLEET_TOPIC,
            HaDiscovery.brightnessCommandTopic(p.deviceId),
            if (p.cameraServiceEnabled) HaDiscovery.cameraCommandTopic(p.deviceId) else null,
            // motion can be enabled live by the camera-ON cascade, so subscribe
            // whenever the camera service is on
            if (p.cameraServiceEnabled) HaDiscovery.motionSensitivityCommandTopic(p.deviceId) else null,
            if (p.cameraServiceEnabled) HaDiscovery.motionEnableCommandTopic(p.deviceId) else null,
            if (p.cameraServiceEnabled) HaDiscovery.streamEnableCommandTopic(p.deviceId) else null,
            HaDiscovery.presenceEnableCommandTopic(p.deviceId),
            HaDiscovery.screenTimeoutCommandTopic(p.deviceId),
            HaDiscovery.screenTimeoutMinsCommandTopic(p.deviceId),
            if (sensorBridge?.hasTemperature == true) HaDiscovery.tempOffsetCommandTopic(p.deviceId) else null,
            HaDiscovery.haTokenCommandTopic(p.deviceId),
            HaDiscovery.dashboardPathCommandTopic(p.deviceId),
            HaDiscovery.dlnaCommandTopic(p.deviceId),
            HaDiscovery.sendspinCommandTopic(p.deviceId),
            HaDiscovery.npOverlayCommandTopic(p.deviceId),
            HaDiscovery.avaKeepAliveCommandTopic(p.deviceId),
            HaDiscovery.selfHealCommandTopic(p.deviceId),
            HaDiscovery.youtubeCommandTopic(p.deviceId),
            cameraViewTopic(p.deviceId),
            cameraEncoderTopic(p.deviceId),
            rtspAuthTopic(p.deviceId),
            photoHoldTopic(p.deviceId),
            displayDensityTopic(p.deviceId),
            HaDiscovery.desktopCommandTopic(p.deviceId),
            HaDiscovery.desktopMinutesCommandTopic(p.deviceId),
            controlTopic(p.deviceId),
            // Watch together: shared by every Portal (never purged or retained).
            WatchTogether.TOPIC,
            WatchTogether.MEMBERS_FILTER,
            HA_STATUS_TOPIC
        ).let { topics ->
            // fleet (2026-11-15, reliability): ONE SUBSCRIBE packet for all ~45 filters (was one synchronous round trip
            // each - ~45 x RTT before any command could arrive; on Office's 250-350 ms Wi-Fi ~15 s after every reconnect).
            // Same filters, same QoS. Paho 1.2.5 throws only for a refused SINGLE topic, so the granted QoS array is checked
            // here (0x80 = refused) and a refusal fails the connect loudly, as the per-topic subscribe did (review 2026-11-16).
            val all = topics + (intercom?.subscriptions()?.map { it.first } ?: emptyList())
            val qos = IntArray(topics.size) { 1 } + (intercom?.subscriptions()?.map { it.second } ?: emptyList()).toIntArray()
            client.subscribe(all.toTypedArray(), qos)
            val refused = all.filterIndexed { i, _ -> i < qos.size && qos[i] == 0x80 }
            if (refused.isNotEmpty()) {
                Log.e(TAG, "mqtt: broker refused ${refused.size} subscription(s): ${refused.joinToString().take(300)}")
                throw MqttException(MqttException.REASON_CODE_SUBSCRIBE_FAILED.toInt())
            }
        }

        // Online (retained) now that commands reach us, before discovery and states, so HA never sees the entities
        // unavailable once this session is up.
        client.publish(HaDiscovery.availabilityTopic(p.deviceId), retained(HaDiscovery.AVAILABILITY_ONLINE))

        // Intercom: announce ourselves (its subscriptions went out with the batch above).
        intercom?.publishPresence()

        // Clear stale retained entities from old builds
        HaDiscovery.staleTopics(p.deviceId).forEach { topic -> client.publish(topic, emptyRetained()) }

        // burst_pipeline (review b1-02): the first states go out pipelined like the discovery configs.
        burstTokens = if (p.toggle("burst_pipeline")) ArrayDeque() else null
        try {
            // Discovery
            publishDiscovery(client, p)

            // In-call state is event-driven (audio playback callback); publish the
            // current value so HA has it from the first connect.
            publishRaw(HaDiscovery.inCallStateTopic(p.deviceId), if (inCall) "ON" else "OFF", 1, retained = true)

            // Initial states
            publishAllStates(p)
            burstTokens?.let { q -> while (q.isNotEmpty()) runCatching { q.removeFirst().waitForCompletion(client.timeToWait) } }
        } finally { burstTokens = null }
        // fleet (2026-10-05): a state published while HA's own broker session was down is lost for HA - an empty
        // retained publish (navigate cleared) leaves nothing for HA to re-read, so text.<slug>_navigate stayed
        // '/portal-alerts/doorbell' after the HA/broker hang and the proximity wake skipped every Portal. Publish
        // everything again 20 s after each connect (HA's MQTT usually reconnects in the same seconds) and whenever
        // HA announces itself (homeassistant/status online, see handleMessage).
        scheduleRepublish(client, REPUBLISH_AFTER_CONNECT_MS, "20 s after the broker connect")
        if (p.cameraServiceEnabled) {
            // Restore desired camera state after an app restart / reboot
            // (commands are no longer retained on the broker, so we do this ourselves).
            // MUST run on the commandExecutor: every other stream start/stop/restart
            // is serialized on that single thread, and restart() sleeps OUTSIDE the
            // applyCameraState lock — calling from the MQTT thread raced the boot
            // orientation restart mid-sleep (two servers fought, one leaked the port).
            if (p.cameraOn) {
                commandExecutor.submit {
                    Log.i(TAG, "restoring camera ON (persisted desired state)")
                    applyCameraState(p)
                }
            }
        }

        updateNotification("Connected · ${p.brokerHost}")
        publishCapabilities(p)
        // A wall left on the 'Failed to load' placeholder by the outage loads again now (audit bridge-code.8).
        DashboardActivity.retryIfFailed("MQTT connected")

            while (running.get() && client.isConnected && mqtt === client) {
                waitMqttWake(5_000)
                if (!running.get() || !client.isConnected || mqtt !== client) break
                pollChangedStates(p)
            }
        } finally {
            runCatching { intercom?.clearPresence() }   // retract our retained presence
            if (mqtt === client) mqtt = null
            if (runCatching { client.isConnected }.getOrDefault(false)) disconnectBounded(client)
            runCatching { client.close() }
        }
    }

    /** Every state the Bridge keeps retained for HA (no side effects: never starts or stops anything). */
    private fun publishAllStates(p: Prefs) {
        // Availability again with every burst (20 s re-publish, HA birth): a last will of a taken-over old
        // session that reached the broker late can never leave the Portal 'unavailable' for long.
        publishRaw(HaDiscovery.availabilityTopic(p.deviceId), HaDiscovery.AVAILABILITY_ONLINE, 1, retained = true)
        val pm = getSystemService(PowerManager::class.java)
        publishState(if (pm.isInteractive) "ON" else "OFF")
        publishSensitivityState(p)
        publishMicState(p)
        publishVolumeState(p)
        publishVolumeMuteState(p)
        publishBrightnessState(p)
        publishDisplayStates(p)
        // Presence is on-change only. fleet (2026-11-21, review b2-04): ALWAYS re-sent with the burst, like every other
        // retained state - 'sent' only means queued, and a value queued on a half-dead session was lost with it.
        if (p.presenceEnabled) {
            lastPublishedPresence?.let { cur ->
                val was = presenceUnsent
                presenceUnsent = !publishRawSent(HaDiscovery.presenceStateTopic(p.deviceId), if (cur) "ON" else "OFF", 1, retained = true)
                if (was || presenceUnsent) Log.i(TAG, "presence: re-sent ${if (cur) "ON" else "OFF"} on connect" + if (presenceUnsent) " - failed again" else "")
            } ?: recomputePresence(p)
        }
        publishRaw(HaDiscovery.ipStateTopic(p.deviceId), localIp() ?: "unknown", 1, retained = true)
        sensorBridge?.republish()   // light / rgb / accel / temperature: the 10-min heartbeat relies on this burst
        publishWifiSignal(force = true)
        publishDesktopState(p)
        publishDashboardPathState(p)
        publishNavigateState(p)
        publishRaw(HaDiscovery.inCallStateTopic(p.deviceId), if (inCall) "ON" else "OFF", 1, retained = true)
        if (sensorBridge?.hasTemperature == true)
            publishRaw(HaDiscovery.tempOffsetStateTopic(p.deviceId), "%.1f".format(p.tempOffset), 1, retained = true)
        if (p.cameraServiceEnabled) {
            publishRaw(HaDiscovery.cameraStateTopic(p.deviceId), if (cameraActive) "ON" else "OFF", 1, retained = true)
            publishFeatureSwitchStates(p)
            if (p.motionEnabled) publishMotionSensitivityState(p)
        }
    }

    /**
     * Every retained state again (discovery only if the config set changed), [delayMs] from now, if [client] is still the live session (a newer
     * session publishes for itself). Runs on the command executor like every other publish burst.
     */
    // fleet (2026-11-20, review b1-08): ONE pending re-publish per session. Every connect scheduled a burst at +20 s and
    // every HA birth one more, with no de-duplication: a broker restart gave each Portal 3 bursts in ~30 s, a flapping HA
    // client one fleet-wide burst per flap. Now a new request REPLACES the pending one (so the burst still comes after
    // the LAST birth - the 10-05 navigate-clear case), and a burst comes at most once per REPUBLISH_MIN_GAP_MS within a
    // session (a later request waits for that gap instead of being dropped). Slot state lives on the timeout thread.
    private var republishPending: Runnable? = null
    private var republishClient: MqttClient? = null
    private var republishLastMs = 0L
    private val republishSkipped = java.util.concurrent.atomic.AtomicLong()

    private fun scheduleRepublish(client: MqttClient, delayMs: Long, why: String, minGapMs: Long = REPUBLISH_MIN_GAP_MS) {
        timeoutHandler.post {
            if (republishClient !== client) { republishClient = client; republishLastMs = 0L }
            republishPending?.let { timeoutHandler.removeCallbacks(it); republishSkipped.incrementAndGet() }
            val now = android.os.SystemClock.elapsedRealtime()
            val at = maxOf(now + delayMs, if (republishLastMs == 0L) 0L else republishLastMs + minGapMs)
            val run = Runnable {
                republishPending = null
                if (mqtt !== client || !client.isConnected) return@Runnable
                republishLastMs = android.os.SystemClock.elapsedRealtime()
                // fleet (2026-11-09, audit bridge-code.3): on its own thread - on the command thread this burst (discovery +
                // every state, synchronous QoS 1) held up commands and self-heal actions for ~12 s on a slow link.
                Thread({
                    runCatching {
                        val p = prefs ?: return@runCatching
                        if (mqtt !== client || !client.isConnected) return@runCatching
                        publishDiscovery(client, p, force = false)   // configs only if they changed this session
                        publishAllStates(p)
                        Log.i(TAG, "mqtt: re-published states ($why; ${republishSkipped.get()} folded into later ones so far)")
                    }.onFailure { Log.w(TAG, "mqtt: re-publish failed: ${it.message}") }
                }, "portal-ha-mqtt-republish").also { it.isDaemon = true }.start()
            }
            republishPending = run
            timeoutHandler.postDelayed(run, at - now)
        }
    }

    // ── MQTT inbound age (self-heal lan check, 2026-11-15) ─────────────────────
    // Our own marks (messages, PUBACKs) plus Paho's ClientState.lastInboundActivity (System.nanoTime, also PINGRESP),
    // read by reflection (no minify; Paho 1.2.5 pinned). Either source alone is enough; neither = null (probe as before).
    @Volatile private var lastMqttInboundMs = 0L
    private var pahoInboundField: java.lang.reflect.Field? = null
    private var pahoReflectFailed = false

    private fun mqttInboundAge(): Long? {
        val c = mqtt ?: return null
        if (!c.isConnected) return null
        val own = lastMqttInboundMs.let { if (it == 0L) null else android.os.SystemClock.elapsedRealtime() - it }
        return listOfNotNull(own, pahoInboundAge(c)).minOrNull()
    }

    /** Paho's own last-inbound age (includes PINGRESP), or null when it can't be read. */
    private fun pahoInboundAge(c: MqttClient): Long? {
        return if (pahoReflectFailed) null else runCatching {
            val ac = MqttClient::class.java.getDeclaredField("aClient").apply { isAccessible = true }.get(c)
                ?: return@runCatching null
            val comms = org.eclipse.paho.client.mqttv3.MqttAsyncClient::class.java.getDeclaredField("comms")
                .apply { isAccessible = true }.get(ac) ?: return@runCatching null
            val cs = comms.javaClass.getMethod("getClientState").invoke(comms) ?: return@runCatching null
            val f = pahoInboundField ?: cs.javaClass.getDeclaredField("lastInboundActivity").apply { isAccessible = true }
                .also { pahoInboundField = it }
            val ns = f.getLong(cs)
            if (ns == 0L) null else (System.nanoTime() - ns) / 1_000_000L
        }.onFailure { pahoReflectFailed = true; Log.w(TAG, "mqtt: Paho inbound time unreadable (${it.javaClass.simpleName}) - own marks only") }
            .getOrNull()
    }

    // fleet (2026-11-15, net diet): the retained discovery configs go out ONCE per broker session (the connect burst).
    // The +20 s re-publish and HA's birth message re-send states only - the broker re-delivers retained configs to HA by
    // itself. Those paths still rebuild the config set and publish it again when it differs from what this session sent
    // (a setting that adds/removes an entity mid-session), so no new entity can miss its config.
    @Volatile private var discoverySigSent = 0
    @Volatile private var discoverySigClient: MqttClient? = null

    /** [force] = the connect burst (always publishes); otherwise only a changed config set is re-sent. */
    private fun publishDiscovery(client: MqttClient, p: Prefs, force: Boolean = true) {
        val configs = buildDiscovery(p)
        val sig = configs.hashCode()
        if (force || discoverySigClient !== client || sig != discoverySigSent) {
            if (prefs?.toggle("burst_pipeline") == true) publishPipelined(client, configs)
            else configs.forEach { (topic, payload) ->
                client.publish(topic, if (payload.isEmpty()) emptyRetained() else retained(payload))
            }
            discoverySigSent = sig; discoverySigClient = client
            Log.i(TAG, "mqtt: discovery published (${configs.size} configs${if (force) "" else ", changed since the connect"})")
        }
        publishDiscoveryStates(p)
    }

    /**
     * Toggle burst_pipeline (default off): the discovery configs go out without waiting for each PUBACK - up to
     * [PIPELINE_WINDOW] in flight (Paho's maxInflight is 100), in order on the wire, then every token is awaited with
     * the client's 30 s limit (a failure still throws and ends the session, as before). Was ~65 round trips in a row:
     * ~20 s on Office's 250-350 ms link before the first state went out.
     */
    private fun publishPipelined(client: MqttClient, configs: List<Pair<String, String>>) {
        val pending = ArrayDeque<IMqttDeliveryToken>()
        for ((topic, payload) in configs) {
            while (pending.size >= PIPELINE_WINDOW) pending.removeFirst().waitForCompletion(client.timeToWait)
            pending.addLast(client.getTopic(topic).publish(if (payload.isEmpty()) emptyRetained() else retained(payload)))
        }
        while (pending.isNotEmpty()) pending.removeFirst().waitForCompletion(client.timeToWait)
    }

    /** The states that used to ride along with the discovery burst. */
    private fun publishDiscoveryStates(p: Prefs) {
        bridgeMemory?.republish()
        wakeHandler.post { runCatching { publishMusicLink(force = true) } }
        publishDlnaState(p)
        if (keepAlive?.supported == true) publishAvaKeepAliveState(p)
        publishSelfHealSwitchState(p)
        selfHeal?.republish()
        publishYoutubeState(p)
        watch.republish()
        watch.announce()
    }

    /** Every retained discovery config of this Portal as (topic, payload); "" = clear (entity removed). */
    private fun buildDiscovery(p: Prefs): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>(80)
        fun pub(topic: String, payload: String) { out += topic to payload }
        fun clear(topic: String) { out += topic to "" }

        pub(HaDiscovery.discoveryTopic(p.deviceId), HaDiscovery.configPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.ipDiscoveryTopic(p.deviceId), HaDiscovery.ipConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.wifiSignalDiscoveryTopic(p.deviceId), HaDiscovery.wifiSignalConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.bridgeMemoryDiscoveryTopic(p.deviceId), HaDiscovery.bridgeMemoryConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.musicLinkDiscoveryTopic(p.deviceId), HaDiscovery.musicLinkConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.desktopShowDiscoveryTopic(p.deviceId), HaDiscovery.desktopShowConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.desktopBackDiscoveryTopic(p.deviceId), HaDiscovery.desktopBackConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.desktopSensorDiscoveryTopic(p.deviceId), HaDiscovery.desktopSensorConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.desktopMinutesDiscoveryTopic(p.deviceId), HaDiscovery.desktopMinutesConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.lightDiscoveryTopic(p.deviceId), HaDiscovery.lightConfigPayload(p.deviceId, p.deviceName))
        // fleet (2026-11-21, review b4-09): Tilt X/Y/Z, Light R/G/B and Last Tap only with the toggle raw_sensors (default
        // off = their discovery topics are cleared, HA removes the 7 entities).
        val raw = p.toggle("raw_sensors")
        for (axis in listOf("x", "y", "z"))
            if (raw) pub(HaDiscovery.accelDiscoveryTopic(p.deviceId, axis), HaDiscovery.accelConfigPayload(p.deviceId, p.deviceName, axis))
            else clear(HaDiscovery.accelDiscoveryTopic(p.deviceId, axis))

        // RGB and temperature are hardware-dependent: Portal has the RGB sensor,
        // Portal+ has ambient temperature instead. Publish only what exists;
        // clear the other so HA doesn't show a dead entity.
        if (sensorBridge?.hasRgb == true && raw) {
            for (ch in listOf("r", "g", "b"))
                pub(HaDiscovery.rgbDiscoveryTopic(p.deviceId, ch), HaDiscovery.rgbConfigPayload(p.deviceId, p.deviceName, ch))
        } else {
            for (ch in listOf("r", "g", "b"))
                clear(HaDiscovery.rgbDiscoveryTopic(p.deviceId, ch))
        }
        if (sensorBridge?.hasTemperature == true) {
            pub(HaDiscovery.tempDiscoveryTopic(p.deviceId), HaDiscovery.tempConfigPayload(p.deviceId, p.deviceName))
            pub(HaDiscovery.tempOffsetDiscoveryTopic(p.deviceId), HaDiscovery.tempOffsetConfigPayload(p.deviceId, p.deviceName))
        } else {
            clear(HaDiscovery.tempDiscoveryTopic(p.deviceId))
            clear(HaDiscovery.tempOffsetDiscoveryTopic(p.deviceId))
        }

        if (raw) pub(HaDiscovery.tapDiscoveryTopic(p.deviceId), HaDiscovery.tapConfigPayload(p.deviceId, p.deviceName))
        else clear(HaDiscovery.tapDiscoveryTopic(p.deviceId))
        pub(HaDiscovery.sensitivityDiscoveryTopic(p.deviceId), HaDiscovery.sensitivityConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.knockDiscoveryTopic(p.deviceId), HaDiscovery.knockConfigPayload(p.deviceId, p.deviceName))
        // The Sound Level sensor only exists when we hold the mic; in coexist mode the
        // mic is released, so remove the entity instead of publishing a stale value.
        if (p.coexistVoiceAssistant)
            clear(HaDiscovery.soundDiscoveryTopic(p.deviceId))
        else
            pub(HaDiscovery.soundDiscoveryTopic(p.deviceId), HaDiscovery.soundConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.micMuteDiscoveryTopic(p.deviceId), HaDiscovery.micMuteConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.volumeDiscoveryTopic(p.deviceId), HaDiscovery.volumeConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.volumeMuteDiscoveryTopic(p.deviceId), HaDiscovery.volumeMuteConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.doorbellDiscoveryTopic(p.deviceId), HaDiscovery.doorbellConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.alertDiscoveryTopic(p.deviceId), HaDiscovery.alertConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.inCallDiscoveryTopic(p.deviceId), HaDiscovery.inCallConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.showDashboardDiscoveryTopic(p.deviceId), HaDiscovery.showDashboardConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.screensaverDiscoveryTopic(p.deviceId), HaDiscovery.screensaverConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.screensaverDismissDiscoveryTopic(p.deviceId), HaDiscovery.screensaverDismissConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.avaOverlaysCloseDiscoveryTopic(p.deviceId), HaDiscovery.avaOverlaysCloseConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.screensaverHoldDiscoveryTopic(p.deviceId), HaDiscovery.screensaverHoldConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.screensaverBrightnessDiscoveryTopic(p.deviceId), HaDiscovery.screensaverBrightnessConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.screensaverShowingDiscoveryTopic(p.deviceId), HaDiscovery.screensaverShowingConfigPayload(p.deviceId, p.deviceName))
        // Fleet button: identical payload from every Portal, so HA keeps exactly one entity.
        pub(HaDiscovery.fleetScreensaverDismissDiscoveryTopic(), HaDiscovery.fleetScreensaverDismissConfigPayload())
        // Navigate: per Portal, plus one fleet-wide entity (identical from every Portal).
        pub(HaDiscovery.navigateDiscoveryTopic(p.deviceId), HaDiscovery.navigateConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.fleetNavigateDiscoveryTopic(), HaDiscovery.fleetNavigateConfigPayload())
        pub(HaDiscovery.brightnessDiscoveryTopic(p.deviceId), HaDiscovery.brightnessConfigPayload(p.deviceId, p.deviceName))
        // HA long-lived token, settable from HA (for the Jarvis tool-provider's smart-home control).
        pub(HaDiscovery.haTokenDiscoveryTopic(p.deviceId), HaDiscovery.haTokenConfigPayload(p.deviceId, p.deviceName))
        // Kiosk home: which dashboard (path on haUrl's HA) the WebView opens on.
        pub(HaDiscovery.dashboardPathDiscoveryTopic(p.deviceId), HaDiscovery.dashboardPathConfigPayload(p.deviceId, p.deviceName))
        // Music-speaker (DLNA) on/off, and the now-playing overlay on/off.
        pub(HaDiscovery.dlnaDiscoveryTopic(p.deviceId), HaDiscovery.dlnaConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.sendspinDiscoveryTopic(p.deviceId), HaDiscovery.sendspinConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.npOverlayDiscoveryTopic(p.deviceId), HaDiscovery.npOverlayConfigPayload(p.deviceId, p.deviceName))
        // Assistant keep-alive: Android 9+ (both the Portal+ and the Portal 10" silence a background assistant).
        if (keepAlive?.supported == true) {
            pub(HaDiscovery.avaKeepAliveDiscoveryTopic(p.deviceId), HaDiscovery.avaKeepAliveConfigPayload(p.deviceId, p.deviceName))
        } else {
            clear(HaDiscovery.avaKeepAliveDiscoveryTopic(p.deviceId))
        }
        // Soft self-heal (SelfHeal): its switch and its status sensor.
        pub(HaDiscovery.selfHealSwitchDiscoveryTopic(p.deviceId), HaDiscovery.selfHealSwitchConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.selfHealSensorDiscoveryTopic(p.deviceId), HaDiscovery.selfHealSensorConfigPayload(p.deviceId, p.deviceName))
        // YouTube screen: open / close buttons + the showing sensor (TvAppActivity).
        pub(HaDiscovery.youtubeOpenDiscoveryTopic(p.deviceId), HaDiscovery.youtubeOpenConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.youtubeCloseDiscoveryTopic(p.deviceId), HaDiscovery.youtubeCloseConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.youtubeSensorDiscoveryTopic(p.deviceId), HaDiscovery.youtubeSensorConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.watchSensorDiscoveryTopic(p.deviceId), HaDiscovery.watchSensorConfigPayload(p.deviceId, p.deviceName))

        // Camera, motion-enable and streaming-enable switches exist only while
        // the camera service is enabled; motion entities additionally require
        // motion detection. Disabled entities are cleared from HA so they can't
        // be used to control the device.
        if (p.cameraServiceEnabled) {
            pub(HaDiscovery.cameraDiscoveryTopic(p.deviceId), HaDiscovery.cameraConfigPayload(p.deviceId, p.deviceName))
            pub(HaDiscovery.motionEnableDiscoveryTopic(p.deviceId), HaDiscovery.motionEnableConfigPayload(p.deviceId, p.deviceName))
            pub(HaDiscovery.streamEnableDiscoveryTopic(p.deviceId), HaDiscovery.streamEnableConfigPayload(p.deviceId, p.deviceName))
        } else {
            clear(HaDiscovery.cameraDiscoveryTopic(p.deviceId))
            clear(HaDiscovery.motionEnableDiscoveryTopic(p.deviceId))
            clear(HaDiscovery.streamEnableDiscoveryTopic(p.deviceId))
        }
        if (p.cameraServiceEnabled && p.motionEnabled) {
            pub(HaDiscovery.motionDiscoveryTopic(p.deviceId), HaDiscovery.motionConfigPayload(p.deviceId, p.deviceName))
            pub(HaDiscovery.motionSensitivityDiscoveryTopic(p.deviceId), HaDiscovery.motionSensitivityConfigPayload(p.deviceId, p.deviceName))
        } else {
            HaDiscovery.motionEntityTopics(p.deviceId).forEach { clear(it) }
        }

        // Screen-timeout controls always present; presence sensor only while enabled.
        pub(HaDiscovery.presenceEnableDiscoveryTopic(p.deviceId), HaDiscovery.presenceEnableConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.screenTimeoutDiscoveryTopic(p.deviceId), HaDiscovery.screenTimeoutConfigPayload(p.deviceId, p.deviceName))
        pub(HaDiscovery.screenTimeoutMinsDiscoveryTopic(p.deviceId), HaDiscovery.screenTimeoutMinsConfigPayload(p.deviceId, p.deviceName))
        if (p.presenceEnabled) {
            pub(HaDiscovery.presenceDiscoveryTopic(p.deviceId), HaDiscovery.presenceConfigPayload(p.deviceId, p.deviceName))
        } else {
            clear(HaDiscovery.presenceDiscoveryTopic(p.deviceId))
        }
        return out
    }

    // Presence sensor discovery toggled live (when presence is enabled/disabled
    // from the device UI without a reconnect).
    private fun publishDisplayDiscovery(p: Prefs) {
        if (p.presenceEnabled) {
            publishRaw(HaDiscovery.presenceDiscoveryTopic(p.deviceId),
                HaDiscovery.presenceConfigPayload(p.deviceId, p.deviceName), 1, retained = true)
        } else {
            publishRaw(HaDiscovery.presenceDiscoveryTopic(p.deviceId), "", 1, retained = true)
        }
    }

    private fun pollChangedStates(p: Prefs) {
        val vol = currentVolumePercent()
        if (vol != lastVolumePercent) { lastVolumePercent = vol; publishRaw(HaDiscovery.volumeStateTopic(p.deviceId), vol.toString(), 1, retained = true) }

        val muted = getSystemService(AudioManager::class.java).isStreamMute(AudioManager.STREAM_MUSIC)
        if (muted != lastVolumeMuted) publishVolumeMuteState(p)

        val bright = currentBrightnessPercent()
        if (bright != lastBrightnessPercent) { lastBrightnessPercent = bright; publishRaw(HaDiscovery.brightnessStateTopic(p.deviceId), bright.toString(), 1) }

        if (motionPublished && System.currentTimeMillis() - lastMotionMs > MOTION_CLEAR_MS) {
            motionPublished = false
            publishRaw(HaDiscovery.motionStateTopic(p.deviceId), "OFF", 0)
        }

        // Clears enhanced-sound presence once the hold window lapses.
        recomputePresence(p)
    }

    // ── Command router ────────────────────────────────────────────────────────

    private fun handleMessage(topic: String, payload: String, p: Prefs) {
        if (topic.startsWith(WatchTogether.MEMBERS_PREFIX)) { watch.onMember(topic, payload); return }
        if (topic == HA_STATUS_TOPIC) {
            // HA's birth message: HA (re)started or its MQTT client reconnected - it may have missed our states.
            if (payload == "online") mqtt?.let { c ->
                scheduleRepublish(c, 3_000L + (Math.random() * 9_000).toLong(), "Home Assistant came online", REPUBLISH_BIRTH_GAP_MS)
                DashboardActivity.retryIfFailed("Home Assistant came online")
            }
            return
        }
        when (topic) {
            HaDiscovery.commandTopic(p.deviceId)                  -> handleScreenCommand(payload)
            HaDiscovery.sensitivityCommandTopic(p.deviceId)       -> handleSensitivityCommand(payload, p)
            HaDiscovery.micMuteCommandTopic(p.deviceId)           -> handleMicMuteCommand(payload, p)
            HaDiscovery.volumeCommandTopic(p.deviceId)            -> handleVolumeCommand(payload, p)
            HaDiscovery.volumeMuteCommandTopic(p.deviceId)        -> handleVolumeMuteCommand(payload, p)
            HaDiscovery.soundCommandTopic(p.deviceId)             -> TonePlayer.play(payload)
            HaDiscovery.showDashboardCommandTopic(p.deviceId)     -> if (payload == "show") showDashboard()
            HaDiscovery.screensaverCommandTopic(p.deviceId)       -> handleScreensaverCommand(payload, p)
            HaDiscovery.screensaverDismissCommandTopic(p.deviceId),
            HaDiscovery.SCREENSAVER_FLEET_DISMISS_TOPIC           -> dismissScreensaverFromHa(payload, p)
            HaDiscovery.avaOverlaysCloseCommandTopic(p.deviceId)  -> if (payload == "close") closeAvaOverlays("ha")
            HaDiscovery.screensaverHoldCommandTopic(p.deviceId)   -> handleScreensaverHoldCommand(payload, p)
            HaDiscovery.screensaverBrightnessCommandTopic(p.deviceId) -> handleScreensaverBrightnessCommand(payload, p)
            HaDiscovery.navigateCommandTopic(p.deviceId),
            HaDiscovery.NAVIGATE_FLEET_TOPIC                      -> handleNavigateCommand(payload, p)
            HaDiscovery.brightnessCommandTopic(p.deviceId)        -> handleBrightnessCommand(payload, p)
            HaDiscovery.cameraCommandTopic(p.deviceId)            -> handleCameraCommand(payload, p)
            HaDiscovery.motionSensitivityCommandTopic(p.deviceId) -> handleMotionSensitivityCommand(payload, p)
            HaDiscovery.motionEnableCommandTopic(p.deviceId)      -> handleMotionEnableCommand(payload, p)
            HaDiscovery.streamEnableCommandTopic(p.deviceId)      -> handleStreamEnableCommand(payload, p)
            HaDiscovery.presenceEnableCommandTopic(p.deviceId)    -> handlePresenceEnableCommand(payload, p)
            HaDiscovery.screenTimeoutCommandTopic(p.deviceId)     -> handleScreenTimeoutCommand(payload, p)
            HaDiscovery.screenTimeoutMinsCommandTopic(p.deviceId) -> handleScreenTimeoutMinsCommand(payload, p)
            HaDiscovery.tempOffsetCommandTopic(p.deviceId)        -> handleTempOffsetCommand(payload, p)
            HaDiscovery.haTokenCommandTopic(p.deviceId)           -> handleHaTokenCommand(payload, p)
            HaDiscovery.dashboardPathCommandTopic(p.deviceId)     -> handleDashboardPathCommand(payload, p)
            HaDiscovery.dlnaCommandTopic(p.deviceId)              -> handleDlnaCommand(payload, p)
            HaDiscovery.sendspinCommandTopic(p.deviceId)          -> handleSendspinCommand(payload, p)
            HaDiscovery.npOverlayCommandTopic(p.deviceId)         -> handleNpOverlayCommand(payload, p)
            HaDiscovery.avaKeepAliveCommandTopic(p.deviceId)      -> handleAvaKeepAliveCommand(payload, p)
            HaDiscovery.selfHealCommandTopic(p.deviceId)          -> handleSelfHealCommand(payload, p)
            HaDiscovery.youtubeCommandTopic(p.deviceId)           -> handleYoutubeCommand(payload)
            cameraViewTopic(p.deviceId)                           -> handleCameraViewCommand(payload, p)
            cameraEncoderTopic(p.deviceId)                        -> handleCameraEncoderCommand(payload, p)
            rtspAuthTopic(p.deviceId)                             -> handleRtspAuthCommand(payload, p)
            photoHoldTopic(p.deviceId)                            -> handlePhotoHold(payload)
            displayDensityTopic(p.deviceId)                       -> handleDisplayDensityCommand(payload, p)
            HaDiscovery.desktopCommandTopic(p.deviceId)           -> handleDesktopCommand(payload)
            HaDiscovery.desktopMinutesCommandTopic(p.deviceId)    -> handleDesktopMinutesCommand(payload, p)
            controlTopic(p.deviceId)                              -> handleControlCommand(payload, p)
            WatchTogether.TOPIC                                   -> watch.handle(payload)
        }
    }

    // -- Soft self-heal (SelfHeal) ----------------------------------------------------
    private var selfHeal: SelfHeal? = null

    private val selfHealHost = object : SelfHeal.Host {
        override fun busyReason(): String? = when {
            inCall -> "a call is on"
            ringing -> "a call is ringing"
            anyPlaybackUsage(AudioAttributes.USAGE_ALARM) -> "an alarm is ringing"
            intercom?.isTalking() == true || intercom?.busySpeakerName() != null -> "the intercom is in use"
            twoWayChannelOpen -> "a two-way voice channel is open"
            micYieldedForWake -> "a wake hand-off is running"
            otherScreensResumed > 0 -> "a Bridge screen is open"
            desktopMode -> "desktop mode (the launcher is in front on purpose)"
            else -> null
        }
        // fleet (2026-11-22, review b4-05): these only hold the dashboard reload; a navigate page counts 30 min at most.
        override fun screenBusyReason(): String? = when {
            TvAppActivity.isShowing() -> "a cast / YouTube is showing"
            navPath.isNotEmpty() && SystemClock.elapsedRealtime() - navSinceMs < 30 * 60_000L -> "a navigate page is showing"
            else -> null
        }

        override fun mqttInboundAgeMs(): Long? = mqttInboundAge()
        // Only with Paho's own inbound time (PINGRESP counts): our marks alone can be minutes old on a quiet, healthy session.
        override fun mqttStaleCheck(): Boolean = toggleOn("mqtt_stale_check") && mqtt?.let { pahoInboundAge(it) } != null
        override fun mqttConnected(): Boolean? {
            val p = prefs ?: return null
            if (p.brokerHost.isBlank()) return null
            return mqtt?.isConnected == true
        }

        // The app's own reconnect: drop the session (connectAndRun's loop ends, mqttLoop connects
        // again); a dead loop thread is started again.
        override fun mqttReconnect(): String {
            val t = mqttThread
            if (running.get() && (t == null || !t.isAlive)) {
                mqttThread = Thread(::mqttLoop, "portal-ha-mqtt").also { it.isDaemon = true; it.start() }
                return "MQTT loop thread was dead - started again"
            }
            val had = mqtt != null
            if (!had) return ""   // the loop is already retrying: nothing done = not an action (audit bridge-code.6)
            restartMqtt()
            return "dropped the broker session - the MQTT loop reconnects"
        }

        override fun streamFrameAgeMs(): Long? {
            val p = prefs ?: return null
            if (!(p.cameraServiceEnabled && p.cameraOn && p.streamEnabled)) return null
            val r = rtspStreamer ?: return Long.MAX_VALUE
            if (!r.isStreaming) return Long.MAX_VALUE
            val now = android.os.SystemClock.elapsedRealtime()
            // A (re)start is still coming up: not judged yet ('wait' keeps the streak, audit bridge-code.1).
            if (now - r.startedElapsed < 60_000L) return SelfHeal.STREAM_JUST_STARTED
            val last = r.lastFrameElapsed
            return if (last == 0L) Long.MAX_VALUE else now - last
        }

        // Exactly the app's internal dead-stream restart (onRtspStreamDead), on the command executor
        // that serializes every stream start/stop. Camera switches and prefs are never touched.
        override fun streamRestart(): String {
            // review b1-01: say so when the command thread is busy - the restart only runs once that task ends.
            val busy = commandExecutor.busyMs()
            val queued = if (busy > 5_000L) " (queued behind '${commandExecutor.busyLabel}', busy ${busy / 1000} s)" else ""
            commandExecutor.submit("self-heal stream restart") {
                val p = prefs ?: return@submit
                if (!(p.cameraServiceEnabled && p.cameraOn && p.streamEnabled)) return@submit
                val r = rtspStreamer
                if (r != null && r.isStreaming) {
                    Log.w(TAG, "rtsp: self-heal restart (no frames)")
                    rtspNeedsRestart = false
                    restartStream(r, "self-heal")
                } else {
                    Log.w(TAG, "rtsp: self-heal start (stream wanted but not running)")
                    applyCameraState(p)
                }
            }
            return "restarted the RTSP streamer$queued"
        }

        override fun streamCameraIssue(): String? {
            val r = rtspStreamer ?: return null
            if (!r.isStreaming || r.lastFrameElapsed != 0L) return null
            val since = android.os.SystemClock.elapsedRealtime() - r.startedElapsed
            if (since < RTSP_HEALTH_CHECK_MS + 1_000L) return null
            if (frontCamInUse) return null
            return "camera not open after the stream start (${FleetCameraSource.last})"
        }

        @Suppress("DEPRECATION")
        override fun wifiLinkInfo(): String = runCatching {
            val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java) ?: return@runCatching ""
            val i = wm.connectionInfo ?: return@runCatching "no connection info"
            "rssi=${i.rssi} dBm link=${i.linkSpeed} Mbps freq=${i.frequency} MHz supplicant=${i.supplicantState} " +
                "ap=..${WifiTrace.lastApSuffix.ifEmpty { "?" }} associated=${i.supplicantState == android.net.wifi.SupplicantState.COMPLETED}"
        }.getOrDefault("")

        override fun rtspListenerOk(): Boolean? {
            if (rtspStreamer?.isStreaming != true) return null
            return runCatching {
                java.net.Socket().use { s ->
                    s.connect(java.net.InetSocketAddress("127.0.0.1", 8554), 2_000); s.soTimeout = 2_000
                    s.getOutputStream().write("OPTIONS rtsp://127.0.0.1:8554/ RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                    val buf = ByteArray(64); val n = s.getInputStream().read(buf)
                    n > 0 && String(buf, 0, n).startsWith("RTSP/1.0")
                }
            }.getOrDefault(false)
        }

        override fun rtspClientsReceiving(): Boolean? {
            val r = rtspStreamer ?: return null
            if (!r.isStreaming) return null
            return r.clientsReceiving(30_000L)
        }

        override fun rtspEvictStalled(): String {
            val r = rtspStreamer ?: return ""
            val n = r.evictStalledClients(30_000L, "self-heal: no data for 30 s")
            Log.w(TAG, "rtsp: self-heal evicted $n stalled client(s); ${r.rtspStatus()}")
            return if (n > 0) "evicted $n stalled RTSP client(s)" else "no stalled RTSP client to evict"
        }

        override fun webviewProbe(timeoutMs: Long): Boolean? {
            if (!dashboardForeground || !DashboardActivity.alive()) return null
            if (getSystemService(PowerManager::class.java)?.isInteractive != true) return null
            // The placeholder answers '1+1' too: stuck on it for 10 min = bad (the page retries itself before that).
            if (DashboardActivity.loadFailedForMs() > 10 * 60_000L) return false
            val latch = java.util.concurrent.CountDownLatch(1)
            val ok = java.util.concurrent.atomic.AtomicBoolean(false)
            DashboardActivity.probe { r -> ok.set(r); latch.countDown() }
            val answered = runCatching { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
            return answered && ok.get()
        }

        override fun webviewReload(): String =
            if (DashboardActivity.selfHealReload()) "reloaded the start page" else ""

        override fun keepAliveParked(): Boolean? = keepAlive?.selfHealParked()

        override fun keepAliveRepark(): String {
            val k = keepAlive ?: return ""
            k.selfHealRepark()
            return "asked the keep-alive to re-park Ava"
        }

        // fleet (2026-11-22, review b6-06): music link - null = n/a (synced speaker off, no player, MQTT down).
        override fun musicDownMs(): Long? {
            val p = prefs ?: return null
            if (!p.sendspinEnabled) return null
            if (mqtt?.isConnected != true) return null
            return sendspinPlayer?.downForMs()
        }

        override fun musicRestart(): String {
            if (sendspinPlayer == null) return ""
            wakeHandler.post { if (!destroyed) restartSendspin() }
            return "restarted the music client (Sendspin)"
        }

        override fun publish(state: String, attributesJson: String): Boolean {
            val p = prefs ?: return false
            // Through the publisher queue (audit bridge-code.3): the self-heal thread no longer waits on a PUBACK.
            if (!publishRawSent(HaDiscovery.selfHealStateTopic(p.deviceId), state, 1, retained = true)) return false
            publishRaw(HaDiscovery.selfHealAttributesTopic(p.deviceId), attributesJson, 1, retained = true)
            return true
        }

        // lan check targets: the MQTT broker, then Prefs.lanProbe (default: the broker's /24 .1 on :80).
        override fun lanTargets(): List<Pair<String, Int>> {
            val p = prefs ?: return emptyList()
            val out = mutableListOf<Pair<String, Int>>()
            val broker = p.brokerHost.trim()
            if (broker.isNotEmpty()) out += broker to p.brokerPort
            lanProbeTarget(p)?.let { if (it !in out) out += it }
            return out
        }
    }

    private fun lanProbeTarget(p: Prefs): Pair<String, Int>? {
        val v = p.lanProbe.trim()
        if (v.isNotEmpty()) {
            val i = v.lastIndexOf(':')
            return if (i > 0) v.substring(0, i) to (v.substring(i + 1).toIntOrNull() ?: 80) else v to 80
        }
        val m = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.\\d{1,3}$").find(p.brokerHost.trim()) ?: return null
        return "${m.groupValues[1]}.${m.groupValues[2]}.${m.groupValues[3]}.1" to 80
    }

    private fun handleSelfHealCommand(payload: String, p: Prefs) {
        // Test hooks over MQTT (fleet 2026-10-22; the wall Portals have no adb) - never change the switch:
        //   'test:<mqtt|stream|webview|lan|none...>' = DEBUG_CONFIG selfHealTest, 'tick' = selfHealTick,
        //   'status' = selfHealStatus (also published once, not retained, on portal/<id>/selfheal/status_line).
        val cmd = payload.trim()
        when {
            cmd.equals("test:enablenet", ignoreCase = true) -> {
                val line = selfHeal?.enableNetTest() ?: "enablenet: self-heal not running"
                publishRaw("portal/${p.deviceId}/selfheal/status_line", line, 0, retained = false)
                return
            }
            cmd.startsWith("test:", ignoreCase = true) -> { selfHeal?.setTest(cmd.substring(5)); return }
            cmd.equals("tick", ignoreCase = true) -> { selfHeal?.tickNow(); return }
            // fleet (wifi recovery): 'helper:status|probe|assert_on' -> the Wi-Fi helper; its answer goes to
            // .../selfheal/status_line. Only commands that cannot take a working link down are reachable remotely
            // (when MQTT reaches us, Wi-Fi is up by definition): kick/toggle stay SelfHeal-internal.
            cmd.startsWith("helper:", ignoreCase = true) -> {
                val h = cmd.substring(7).trim().lowercase()
                val topic = "portal/${p.deviceId}/selfheal/status_line"
                if (h !in setOf("status", "probe", "assert_on")) { publishRaw(topic, "helper: '$h' not allowed remotely", 0, retained = false); return }
                val sent = selfHeal?.helper(h) { line -> publishRaw(topic, line, 0, retained = false) }
                if (sent == null) publishRaw(topic, "helper: self-heal not running", 0, retained = false)
                return
            }
            cmd.equals("status", ignoreCase = true) -> {
                val line = (selfHeal?.status() ?: "status n/a (service starting)") + " | " + bridgeStatusExtras()
                Log.i("SelfHeal", line)
                publishRaw("portal/${p.deviceId}/selfheal/status_line", line, 0, retained = false)
                return
            }
        }
        // fleet (2026-11-09, audit bridge-code.m3): only ON / OFF switch it. Anything else used to fall through to 'OFF'
        // (persisted!) - an unknown command switched self-heal off for good. Now: logged, answered, ignored.
        if (!cmd.equals("ON", ignoreCase = true) && !cmd.equals("OFF", ignoreCase = true)) {
            Log.w(TAG, "selfheal: unknown command '$cmd' ignored (self-heal stays ${if (p.selfHeal) "ON" else "OFF"})")
            publishRaw("portal/${p.deviceId}/selfheal/status_line", "unknown command '$cmd' - ignored (self-heal ${if (p.selfHeal) "ON" else "OFF"})", 0, retained = false)
            return
        }
        val on = cmd.equals("ON", ignoreCase = true)
        if (on != p.selfHeal) p.selfHeal = on
        selfHeal?.setEnabled(on)
        publishSelfHealSwitchState(p)
        Log.i(TAG, "selfheal: HA set enabled=$on")
    }

    // ── Remote control (fleet 2026-11-09, audit bridge-code.7 / .m2 / network.11) ─────────────────────────────────
    // portal/<id>/control/set (MQTT only, no HA entity, never voice): 'restart_stream' (camera close + reopen, the
    // self-heal stream restart; plus the camera revive when the dashboard isn't in front), 'restart_service' (the
    // Bridge UI's 'Save & Restart Service' path: stop + start of the service in the same process, refused during a
    // call / cast, max 3 an hour), 'wifi_perf_lock:on|off' (network.11 pilot), 'status'. Answers on
    // portal/<id>/control/status_line. A NEW topic on purpose: older Bridges don't subscribe to it (an unknown
    // selfheal/set payload switched their self-heal off). The retained portal/<id>/capabilities lists what this build
    // understands - the watcher sends a command only to a Bridge that advertises it.
    private fun controlTopic(id: String) = "portal/$id/control/set"
    private fun controlStatusTopic(id: String) = "portal/$id/control/status_line"
    private fun capabilitiesTopic(id: String) = "portal/$id/capabilities"
    // fleet (2026-11-21, review b2-05 / b4-03): the restart limits live in Prefs (Prefs.takeRestartSlot) so they survive the
    // restart they cause: restart_service 3 an hour, restart_process 2 a day.
    private val RESTART_PROCESS_ALARM_RC = 0x50524f43

    /** review b3-11: the backlog age limit is 2 s by default since 2026-11-22 (fleet, Fabio: apply today); 0 = off. */
    private val RTSP_MAX_AGE_DEFAULT = 2_000

    /** review b3-08 / b3-11: per-client RTSP options from the prefs (packets sized to the MSS, backlog age limit). */
    private fun applyRtspClientPrefs(p: Prefs) {
        com.aeonos.portalha.rtspserver.FleetServerClient.fitMss = p.toggle("rtp_fit_mss")
        com.aeonos.portalha.rtspserver.FleetServerClient.maxAgeMs =
            getSharedPreferences("portal_ha", MODE_PRIVATE).getInt("rtsp_max_age_ms", RTSP_MAX_AGE_DEFAULT).toLong()
    }

    private fun publishCapabilities(p: Prefs) {
        val json = "{\"control\":[\"restart_stream\",\"restart_service\",\"restart_process\",\"reload\",\"sendspin_buffer_kb\",\"wifi_perf_lock\",\"wifi_info\",\"wifi_rejoin\",\"toggle\",\"toggles\",\"status\"," +
            "\"rtsp_status\",\"rtsp_max_age_ms\",\"music_status\",\"settings_unlock\",\"sendspin_codec\",\"sendspin_delay_ms\",\"flac_test\"]," +
            "\"selfheal\":[\"ON\",\"OFF\",\"status\",\"tick\",\"test\",\"helper\",\"strict\"]," +
            "\"features\":[\"camera_revive\",\"mqtt_publisher\",\"exit_dump\",\"webview_retry\",\"net_diet\",\"camera_encoder\",\"camera_live_rate\",\"rtsp_auth\",\"photo_hold\"]," +
            "\"version\":\"${BuildConfig.VERSION_NAME}\",\"since\":\"2026-11-09\"}"
        publishRaw(capabilitiesTopic(p.deviceId), json, 1, retained = true)
    }

    private fun bridgeStatusExtras(): String =
        "${FleetCameraSource.status()} | revive attempts=$reviveAttempts last='$reviveLast' | ${presenceMonitor?.status() ?: "presence: off"} | " +
            "${pubStatus()} | wifiPerfLock pref=${prefs?.wifiPerfLock} held=${wifiPerfLock?.isHeld == true} | webview failedFor=${DashboardActivity.loadFailedForMs() / 1000}s | " +
            "${DashboardActivity.webPauseStatus()} | dial=${dialServer != null} | ${cmdBusyLine()} | " +
            "mqtt connect_fails=${mqttConnectFailures.get()} connect_timeouts=${mqttConnectTimeouts.get()} republish_folded=${republishSkipped.get()} | " +
            "rtsp restart_fails=${rtspRestartFails.get()} start_fails=${rtspStreamer?.startFailures ?: 0} last_start_failure='${rtspStreamer?.lastStartFailure ?: ""}' " +
            "enc_fps=${rtspStreamer?.encoderFps ?: -1} | restarts service='${prefs?.restartTimes("service") ?: ""}' process='${prefs?.restartTimes("process") ?: ""}' | " +
            "page_probe='${DashboardActivity.lastPageProbe}' | ${sendspinPlayer?.statusLine() ?: "music off"} | " +
            "${SendspinDelay.line(keptSendspinDelay(), android.os.Build.DEVICE)} | ${SettingsLock.status(this)} | ${prefs?.let { togglesLine(it) } ?: ""}"

    private fun handleControlCommand(payload: String, p: Prefs) {
        val cmd = payload.trim().lowercase()
        val topic = controlStatusTopic(p.deviceId)
        fun say(line: String) { Log.i(TAG, "control: $line"); publishRaw(topic, line, 0, retained = false) }
        when {
            cmd == "status" -> say("status | " + (selfHeal?.status() ?: "self-heal n/a") + " | " + bridgeStatusExtras())
            cmd == "restart_stream" -> {
                if (!(p.cameraServiceEnabled && p.cameraOn && p.streamEnabled)) { say("restart_stream refused - the camera/stream is switched off"); return }
                if (inCall || ringing) { say("restart_stream refused - a call"); return }
                // control/set runs on its own thread (review b1-01); the camera work stays on the command thread that
                // serializes every stream start / stop. The reply comes when it has run.
                if (commandExecutor.busyMs() > 5_000L) say("restart_stream queued - ${cmdBusyLine()}")
                commandExecutor.submit("control restart_stream") {
                    val r = rtspStreamer
                    val ok = if (r != null && r.isStreaming) { rtspNeedsRestart = false; restartStream(r, "control restart_stream") }
                             else {
                                 applyCameraState(p)
                                 (rtspStreamer?.isStreaming == true).also { started ->
                                     if (!started && !destroyed) wakeHandler.post { if (!destroyed) onRtspStreamDead("restart_stream: start failed") }
                                 }
                             }
                    if (!dashboardForeground) wakeHandler.post { scheduleCameraRevive(25_000L, "restart_stream with the dashboard not in front") }
                    say(if (ok) "restart_stream done (camera closed + reopened; ${FleetCameraSource.status()})"
                        else "restart_stream FAILED (stream not running, recovery armed; ${FleetCameraSource.status()})")
                }
            }
            cmd == "restart_service" -> {
                val busy = when {
                    inCall || ringing -> "a call"
                    TvAppActivity.isShowing() -> "a cast is showing"
                    intercom?.isTalking() == true -> "the intercom is in use"
                    else -> null
                }
                if (busy != null) { say("restart_service refused - $busy"); return }
                p.takeRestartSlot("service", 3, 3_600_000L)?.let { say("restart_service refused - $it"); return }
                say("restart_service: stopping + starting the Bridge service (same process; the camera revive brings the dashboard back if needed)")
                val app = applicationContext
                Handler(Looper.getMainLooper()).postDelayed({
                    runCatching {
                        app.stopService(Intent(app, BridgeService::class.java))
                        app.startForegroundService(Intent(app, BridgeService::class.java).setAction(ACTION_REVIVE))
                    }.onFailure { Log.w(TAG, "control: restart_service failed: ${it.message}") }
                }, 1_500L)
            }
            cmd == "restart_process" -> {
                // fleet (2026-11-21, review b2-05 / b3-02 / b4-08; Fabio: yes, pilot first): end OUR process (never a
                // force-stop: alarms + the sticky restart survive). Android restarts the sticky service (~1 s) and an alarm
                // at +10 s starts it as a backup; the process-death path (scheduleRestartFront + camera revive) brings the
                // dashboard and the camera back, with the screen left dark. Same refusals as restart_service; 2 a day.
                val busy = when {
                    inCall || ringing -> "a call"
                    TvAppActivity.isShowing() -> "a cast is showing"
                    intercom?.isTalking() == true -> "the intercom is in use"
                    keepAlive?.isPaused() == true -> "the Ava keep-alive is paused (a setup is running)"
                    else -> null
                }
                if (busy != null) { say("restart_process refused - $busy"); return }
                p.takeRestartSlot("process", 2, 24 * 3_600_000L)?.let { say("restart_process refused - $it"); return }
                say("restart_process: ending the Bridge process in 2 s (pid ${android.os.Process.myPid()}); Android restarts the service, the camera revive brings the dashboard back")
                val app = applicationContext
                runCatching {
                    val pi = PendingIntent.getForegroundService(app, RESTART_PROCESS_ALARM_RC,
                        Intent(app, BridgeService::class.java).setAction(ACTION_REVIVE),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    app.getSystemService(AlarmManager::class.java)
                        ?.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, android.os.SystemClock.elapsedRealtime() + 10_000L, pi)
                }.onFailure { Log.w(TAG, "control: restart_process backup alarm failed: ${it.message}") }
                CrashRecorder.markRequestedExit(app, "restart_process via MQTT control/set")
                Handler(Looper.getMainLooper()).postDelayed({
                    runCatching { publishOfflineBeforeStop() }
                    Handler(Looper.getMainLooper()).postDelayed({
                        Log.w(TAG, "control: restart_process - ending pid ${android.os.Process.myPid()} now")
                        android.os.Process.killProcess(android.os.Process.myPid())
                    }, 800L)
                }, 1_200L)
            }
            cmd == "reload" -> {
                // fleet (2026-11-22, review b5-05): one full load of the kiosk's page; waits while a navigate page shows.
                if (navPath.isNotEmpty()) { say("reload refused - a navigate page is showing ($navPath)"); return }
                say(if (DashboardActivity.reloadOnce()) "reload: loading the dashboard page once" else "reload: no dashboard")
            }
            cmd.startsWith("sendspin_buffer_kb") -> {
                val v = cmd.substringAfter(':', "").trim().toIntOrNull()
                val sp = getSharedPreferences("portal_ha", MODE_PRIVATE)
                if (v != null && (v == 0 || v in 64..4096)) sp.edit().putInt("sendspin_buffer_kb", v).apply()
                say("sendspin_buffer_kb=${sp.getInt("sendspin_buffer_kb", 0)} (0 = fleet default 1024; applies at the next restart_service)")
            }
            cmd == "toggles" -> say(togglesLine(p))
            // fleet (2026-11-22, review b3-11 / b3-08 / b6-06 / x10-02)
            cmd == "rtsp_status" -> say(rtspStreamer?.rtspStatus() ?: "rtsp: status streamer not created")
            cmd.startsWith("rtsp_max_age_ms") -> {
                val v = cmd.substringAfter(':', "").trim().toIntOrNull()
                val sp = getSharedPreferences("portal_ha", MODE_PRIVATE)
                if (v != null && (v == 0 || v in 500..10_000)) { sp.edit().putInt("rtsp_max_age_ms", v).apply(); applyRtspClientPrefs(p) }
                say("rtsp_max_age_ms=${sp.getInt("rtsp_max_age_ms", RTSP_MAX_AGE_DEFAULT)} (0 = off; 500..10000; default $RTSP_MAX_AGE_DEFAULT; live for every client)")
            }
            cmd.startsWith("sendspin_codec") -> {
                // fleet (2026-11-22, review b6-09): flac (default since 2026-12-25) | pcm; applies at the next restart_service.
                val v = cmd.substringAfter(':', "").trim()
                val sp = getSharedPreferences("portal_ha", MODE_PRIVATE)
                if (v == "flac" || v == "pcm" || v == "opus") sp.edit().putString("sendspin_codec", v).apply()
                say("sendspin_codec=${sp.getString("sendspin_codec", SendspinPlayer.CODEC_DEFAULT)} (applies at the next restart_service)")
            }
            cmd.startsWith(SendspinDelay.KEY) -> {
                // fleet (2026-12-24): live, kept; <ms> (-500..1500, + = earlier) | default = the model's own value (SendspinDelay)
                val was = keptSendspinDelay(); val now = SendspinDelay.after(was, cmd.substringAfter(':', ""))
                if (now != was) {
                    val e = getSharedPreferences("portal_ha", MODE_PRIVATE).edit()
                    if (now == null) e.remove(SendspinDelay.KEY) else e.putInt(SendspinDelay.KEY, now)
                    e.apply()
                    SendspinAudioPlayer.extraDelayUs = SendspinDelay.effective(now, android.os.Build.DEVICE) * 1000L
                }
                say(SendspinDelay.line(now, android.os.Build.DEVICE))
            }
            // fleet (2026-12-25): silent; which content each FLAC decoder hands out under which time (file from the laptop)
            cmd.startsWith("flac_test") -> FlacTest.run(getExternalFilesDir(null), cmd.substringAfter(':', "live").trim()) { l -> say(l) }
            cmd == "music_status" -> say(sendspinPlayer?.let { it.statusLine() + " | " + it.linkAttributesJson() } ?: "music off (synced speaker off)")
            cmd.startsWith("settings_unlock") -> {
                val v = cmd.substringAfter(':', "").trim().toIntOrNull() ?: SettingsLock.UNLOCK_MIN_DEFAULT
                say(SettingsLock.unlock(this, v))
            }
            cmd.startsWith("toggle:") -> say(applyToggle(cmd.substringAfter("toggle:"), p))
            cmd.startsWith("wifi_perf_lock") -> {
                val v = cmd.substringAfter(':', "").trim()
                if (v == "on" || v == "off") { p.wifiPerfLock = v == "on"; updateWifiPerfLock("control") }
                say("wifi_perf_lock pref=${p.wifiPerfLock} held=${wifiPerfLock?.isHeld == true}")
            }
            // fleet (2026-12-27): 'wifi_info' = which band and how strong; 'wifi_rejoin' = join the Wi-Fi anew, so Android picks the best
            // access point and band again (Coffee Area sat on 2.4 GHz at -28 dBm, Living Room on a far Deco: both lost music
            // for a moment every 1 to 2 minutes, 8 other rooms never). Off for about 3 s; the self-heal switches it on as well.
            cmd == "wifi_info" -> say(wifiInfoLine())
            cmd == "wifi_rejoin" -> {
                val busy = if (inCall || ringing) "a call" else null
                val no = if (busy != null) busy else p.takeRestartSlot("wifi", 6, 24 * 3_600_000L)
                if (no != null) say("wifi_rejoin refused: $no")
                else { say("wifi_rejoin: now ${wifiInfoLine()}"); Handler(Looper.getMainLooper()).postDelayed({ wifiRejoin() }, 1_500) }
            }
            else -> say("unknown command '$cmd' - ignored")
        }
    }

    @Suppress("DEPRECATION")
    private fun wifiInfoLine(): String = runCatching {
        val i = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)?.connectionInfo
        "wifi_info ${i?.frequency} MHz, ${i?.rssi} dBm, ${i?.linkSpeed} Mbit/s"
    }.getOrElse { "wifi_info ${it.message}" }

    @Suppress("DEPRECATION")
    private fun wifiRejoin() {
        val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java) ?: return
        when (android.os.Build.VERSION.SDK_INT) {
            android.os.Build.VERSION_CODES.P -> {
                Log.i(TAG, "wifi_rejoin: off = ${wm.setWifiEnabled(false)}")
                for (n in 1..12) Handler(Looper.getMainLooper()).postDelayed({ if (!wm.isWifiEnabled) Log.i(TAG, "wifi_rejoin: on ($n) = ${wm.setWifiEnabled(true)}") }, n * 3_000L)
            }
            // The helper refuses its radio toggle while the link is up. disconnect() + reconnect() are accepted from this app on
            // Android 10 (self-heal ladder, 2026-10-29); reconnect() scans anew. Repeated until the link is back.
            android.os.Build.VERSION_CODES.Q -> {
                Log.i(TAG, "wifi_rejoin: disconnect = ${wm.disconnect()}")
                for (n in 1..12) Handler(Looper.getMainLooper()).postDelayed({
                    if (n == 1 || (wm.connectionInfo?.networkId ?: -1) < 0) Log.i(TAG, "wifi_rejoin: reconnect ($n) = ${wm.reconnect()}")
                }, 1_500L + (n - 1) * 6_000L)
            }
            else -> Log.i(TAG, "wifi_rejoin: not on Android ${android.os.Build.VERSION.RELEASE}")
        }
    }

    // ── Wi-Fi high-performance lock (network.11 PILOT, default OFF) ───────────────────────────────────────────────
    // Held only while the RTSP stream runs and the pref is on; re-checked every 60 s (wifi signal tick) and on the
    // control command. Measure before rolling out: off on every Portal unless switched on for the pilot.
    private var wifiPerfLock: android.net.wifi.WifiManager.WifiLock? = null
    private fun updateWifiPerfLock(why: String) {
        runCatching {
            val want = prefs?.wifiPerfLock == true && rtspStreamer?.isStreaming == true && running.get()
            if (want) {
                val l = wifiPerfLock ?: run {
                    val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java) ?: return
                    @Suppress("DEPRECATION")
                    wm.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "portalha:stream").also {
                        it.setReferenceCounted(false); wifiPerfLock = it
                    }
                }
                if (!l.isHeld) { l.acquire(); Log.i(TAG, "wifi: high-performance lock ACQUIRED ($why)") }
            } else {
                val l = wifiPerfLock
                if (l != null && l.isHeld) { l.release(); Log.i(TAG, "wifi: high-performance lock released ($why)") }
            }
        }.onFailure { Log.w(TAG, "wifi: perf lock ($why) failed: ${it.message}") }
    }

    // ── Camera revive (fleet 2026-11-09, audit bridge-code.0) ─────────────────────────────────────────────────────
    // After the app process restarts while the dashboard is not in front (screen off at night, a launcher on top),
    // Android refuses Camera 0 to the new process ('Open failed: 3', camera 0 never opened) and nothing brought the
    // dashboard back: restartFrontAttempt tried +5/15/40/90 s and gave up on 'screen off'; dashboardReturn idles while
    // the screen is dark. Only the watcher's Fleet Agent relaunch healed it (73 times since 10-05). Proven 11-07: a
    // relaunch with the screen OFF restores RTSP and the panel stays dark (DashboardActivity sets only
    // FLAG_KEEP_SCREEN_ON - no turnScreenOn / showWhenLocked anywhere), so this loop does the same from inside: while
    // the camera is wanted and has no frames, the dashboard comes to the front at +90 s, then every 4 min without an
    // end, whatever the screen state - never over a call, a cast, desktop mode, a setup run (keep-alive paused) or,
    // with the screen ON, another app in front. Every attempt logs its guard / result; ~20 s after each start it
    // logs whether frames came back.
    @Volatile private var reviveAttempts = 0
    @Volatile private var reviveLast = ""
    @Volatile private var reviveLastBlock = ""
    private val cameraRevive = Runnable { cameraReviveTick() }
    private val cameraReviveVerify = Runnable {
        val dead = cameraDeadReason()
        reviveLast = if (dead == null) "frames back after attempt $reviveAttempts" else "attempt $reviveAttempts: still $dead (${FleetCameraSource.status()})"
        Log.i(TAG, "camera revive: $reviveLast")
    }

    @Volatile private var reviveScheduled = false
    private var reviveComingUpChecks = 0   // Main review 11-20 (b1-05 cap), main thread only
    private val REVIVE_COMING_UP_MAX = 3

    // fleet (2026-11-20, review b1-05): with the screen OFF the quick dashboard returns (+5/15/40/90 s) all skip on
    // 'screen off' and dashboardReturn idles in the dark, so the first real try was this revive at +90 s. A dark
    // relaunch is proven safe (the panel stays dark), so with the screen off and nothing that blocks a revive the first
    // check runs at +15 s. Screen on keeps 90 s (the quick returns cover it); the 4-min repeat is unchanged.
    private fun firstReviveDelay(): Long {
        val dark = getSystemService(PowerManager::class.java)?.isInteractive != true
        val blocked = inCall || ringing || TvAppActivity.isShowing() || desktopMode || keepAlive?.isPaused() == true
        return if (dark && !blocked) CAMERA_REVIVE_DARK_MS else CAMERA_REVIVE_FIRST_MS
    }

    private fun scheduleCameraRevive(delayMs: Long, why: String) {
        reviveComingUpChecks = 0
        reviveScheduled = true
        wakeHandler.removeCallbacks(cameraRevive)
        wakeHandler.postDelayed(cameraRevive, delayMs)
        Log.i(TAG, "camera revive: check in ${delayMs / 1000} s ($why)")
    }

    /** null = the camera delivers frames (or isn't wanted); else why it is dead. */
    private fun cameraDeadReason(): String? {
        val p = prefs ?: return null
        if (!(p.cameraServiceEnabled && p.cameraOn && p.streamEnabled)) return null
        val r = rtspStreamer ?: return "no stream"
        if (!r.isStreaming) return "stream not running"
        val now = android.os.SystemClock.elapsedRealtime()
        val last = r.lastFrameElapsed
        if (last != 0L && now - last <= 30_000L) return null
        if (last == 0L && now - r.startedElapsed < 20_000L && !rtspNeedsRestart) return null   // still coming up
        return if (last == 0L) "no camera frames since the stream start (camera ${FleetCameraSource.last})"
               else "no camera frames for ${(now - last) / 1000} s"
    }

    private fun cameraReviveTick() {
        reviveScheduled = false
        val p = prefs ?: return
        if (!running.get()) return
        if (!(p.cameraServiceEnabled && p.cameraOn && p.streamEnabled)) { reviveAttempts = 0; reviveLastBlock = ""; return }
        val dead = cameraDeadReason()
        if (dead == null) {
            val r = rtspStreamer
            if (r != null && r.isStreaming && r.lastFrameElapsed == 0L && p.streamEnabled && reviveComingUpChecks < REVIVE_COMING_UP_MAX) {
                // Still coming up (review b1-05: the dark check at +15 s can land here): look again once it had its 20 s.
                // Main review 11-20: at most REVIVE_COMING_UP_MAX looks - a stream that never delivers a first frame (cover
                // closed, hung encoder) is left to the health check / self-heal, as before b1-05, instead of a 20 s loop.
                reviveComingUpChecks++
                reviveScheduled = true
                wakeHandler.postDelayed(cameraRevive, 20_000L)
                return
            }
            if (reviveComingUpChecks >= REVIVE_COMING_UP_MAX) Log.w(TAG, "camera revive: still no first frame after $reviveComingUpChecks looks - left to the health check / self-heal")
            reviveComingUpChecks = 0
            if (reviveAttempts > 0) Log.i(TAG, "camera revive: frames are back (after $reviveAttempts attempt(s))")
            reviveAttempts = 0; reviveLastBlock = ""
            return
        }
        val screen = getSystemService(PowerManager::class.java)?.isInteractive == true
        val fg = foregroundPkg
        val block = when {
            dashboardForeground && DashboardActivity.alive() -> "the dashboard is in front (the in-front stream recovery handles it)"
            inCall || ringing -> "a call"
            TvAppActivity.isShowing() -> "a cast is showing"
            desktopMode -> "desktop mode is on"
            otherScreensResumed > 0 -> "a Bridge screen is open"
            keepAlive?.isPaused() == true -> "the Ava keep-alive is paused (a setup is running)"
            screen && fg != null && fg != packageName && fg !in RESTART_FRONT_NEUTRAL_PKGS -> "another app is in front ($fg)"
            screen && userLeftDashboard -> "the user switched to another app"
            else -> null
        }
        if (block != null) {
            if (block != reviveLastBlock) { reviveLastBlock = block; Log.i(TAG, "camera revive: not now - $block (camera: $dead)") }
            reviveScheduled = true
            wakeHandler.postDelayed(cameraRevive, CAMERA_REVIVE_REPEAT_MS)
            return
        }
        reviveLastBlock = ""
        reviveAttempts++
        reviveLast = "attempt $reviveAttempts at ${isoTime(System.currentTimeMillis())} (screen ${if (screen) "on" else "off"}): $dead"
        Log.w(TAG, "camera revive #$reviveAttempts: camera wanted but $dead, screen ${if (screen) "ON" else "OFF"} - bringing the dashboard to the front (no screen wake)")
        rtspNeedsRestart = true          // the resume's ensureCamera restarts the stream while we are in front
        bringDashboardToFront()
        wakeHandler.removeCallbacks(cameraReviveVerify)
        wakeHandler.postDelayed(cameraReviveVerify, 20_000L)
        reviveScheduled = true
        // The dashboard was alive already and 3 starts didn't help (e.g. a Portal+ privacy switch = no frames by design):
        // keep trying, but every 15 min, so a re-park of the keep-alive doesn't repeat every 4 min all night.
        val next = if (reviveAttempts >= 3 && DashboardActivity.alive()) CAMERA_REVIVE_SLOW_MS else CAMERA_REVIVE_REPEAT_MS
        wakeHandler.postDelayed(cameraRevive, next)
    }

    private fun publishSelfHealSwitchState(p: Prefs) {
        publishRaw(HaDiscovery.selfHealSwitchStateTopic(p.deviceId), if (p.selfHeal) "ON" else "OFF", 1, retained = true)
    }

    // -- Assistant keep-alive (AvaKeepAlive, Android 9+) -----------------------------
    private var keepAlive: AvaKeepAlive? = null
    private var avaMic: AvaMicStarter? = null

    private val keepAliveHost = object : AvaKeepAlive.Host {
        override fun parkBlocker(): String? = when {
            inCall -> "a call is on"
            ringing -> "a call is ringing"
            otherScreensResumed > 0 -> "a Bridge screen is open"
            micYieldedForWake -> "a wake hand-off is running"
            // Our own YouTube screen in front (HA-opened or a phone cast): park next to it like next
            // to the dashboard, so Ava keeps hearing while a video plays (fleet 2026-10-02).
            TvAppActivity.isVisible() -> null
            TvAppActivity.isShowing() -> "the YouTube screen is hidden"
            desktopMode -> "desktop mode"
            userLeftDashboard -> "another app in front (the user's choice)"
            screenIsOn && !dashboardForeground -> "another app in front"
            else -> null
        }
        override val screenIsOn: Boolean
            get() = getSystemService(PowerManager::class.java)?.isInteractive ?: screenOn
        override val dashboardInFront: Boolean get() = dashboardForeground
        override val youtubeInFront: Boolean get() = TvAppActivity.isVisible()
        override val fullScreenOverlayUp: Boolean
            get() = screensaver.isShowing || sleepCover.isShowing ||
                nowPlayingOverlay?.isShowing == true || wakeCoverView != null
        override val lastTouchElapsed: Long get() = lastTouchElapsedMs
    }

    private fun handleAvaKeepAliveCommand(payload: String, p: Prefs) {
        val on = payload.equals("ON", ignoreCase = true)
        // Switching it back on (off -> on) is explicit: it also ends a timed setup pause.
        if (on && !p.avaKeepAlive && p.keepAlivePausedUntil != 0L) { p.keepAlivePausedUntil = 0L; keepAlive?.pauseUntil(0L) }
        if (on != p.avaKeepAlive) p.avaKeepAlive = on
        keepAlive?.setEnabled(on)
        publishAvaKeepAliveState(p)
        Log.i(TAG, "keepalive: HA set enabled=$on")
    }

    private fun publishAvaKeepAliveState(p: Prefs) {
        publishRaw(HaDiscovery.avaKeepAliveStateTopic(p.deviceId), if (p.avaKeepAlive) "ON" else "OFF", 1, retained = true)
    }

    private fun handleDlnaCommand(payload: String, p: Prefs) {
        val on = payload.equals("ON", ignoreCase = true)
        if (on != p.dlnaEnabled) p.dlnaEnabled = on
        if (on) startDlna() else stopDlna()
        publishDlnaState(p)
        Log.i(TAG, "dlna: HA set speaker enabled=$on")
    }

    private fun handleNpOverlayCommand(payload: String, p: Prefs) {
        val on = payload.equals("ON", ignoreCase = true)
        if (on != p.nowPlayingOverlayEnabled) p.nowPlayingOverlayEnabled = on
        if (!on) nowPlayingOverlay?.hide()   // takes effect for the next track if turned back on
        // fleet (2026-11-15): the artwork role follows the overlay; it is set in the hello, so reconnect - but never cut a
        // playing song (then it applies at the next Sendspin start).
        sendspinPlayer?.let { sp ->
            if (sp.artworkRequested != on) {
                if (ssLastTrack?.playing == true) Log.i(TAG, "sendspin: artwork ${if (on) "on" else "off"} at the next Sendspin start (playing now)")
                else { Log.i(TAG, "sendspin: reconnecting so the artwork role follows the overlay ($on)"); restartSendspin() }
            }
        }
        publishDlnaState(p)
        Log.i(TAG, "dlna: HA set now-playing overlay enabled=$on")
    }

    private fun handleSendspinCommand(payload: String, p: Prefs) {
        val on = payload.equals("ON", ignoreCase = true)
        if (on != p.sendspinEnabled) p.sendspinEnabled = on
        if (on) startSendspin() else stopSendspin()
        publishDlnaState(p)
        Log.i(TAG, "sendspin: HA set synced speaker enabled=$on")
    }

    private fun publishDlnaState(p: Prefs) {
        publishRaw(HaDiscovery.sendspinStateTopic(p.deviceId), if (p.sendspinEnabled) "ON" else "OFF", 1, retained = true)
        publishRaw(HaDiscovery.dlnaStateTopic(p.deviceId), if (p.dlnaEnabled) "ON" else "OFF", 1, retained = true)
        publishRaw(HaDiscovery.npOverlayStateTopic(p.deviceId), if (p.nowPlayingOverlayEnabled) "ON" else "OFF", 1, retained = true)
    }

    private fun handleScreenCommand(cmd: String) {
        when (cmd.uppercase()) {
            "ON" -> ScreenControl.wake(this)
            "OFF" -> {
                // Desktop mode: end it first (wake lock released, dashboard back on top for the night camera).
                if (desktopMode) wakeHandler.post { endDesktopNow("screen switched off"); ScreenControl.sleep() }
                else ScreenControl.sleep()
            }
        }
    }

    private fun handleSensitivityCommand(payload: String, p: Prefs) {
        p.tapThreshold = (payload.toFloatOrNull() ?: return).coerceIn(2f, 15f)
        publishSensitivityState(p)
    }

    private fun handleMicMuteCommand(payload: String, p: Prefs) {
        val muted = payload.uppercase() == "ON"
        getSystemService(AudioManager::class.java).setMicrophoneMute(muted)
        publishMicState(p)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(this, if (muted) "Microphone muted" else "Microphone unmuted", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleVolumeCommand(payload: String, p: Prefs) {
        val pct = (payload.toIntOrNull() ?: return).coerceIn(0, 100)
        val am = getSystemService(AudioManager::class.java)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, pct * am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 100, 0)
        publishVolumeState(p)
    }

    private fun handleVolumeMuteCommand(payload: String, p: Prefs) {
        val muted = payload.uppercase() == "ON"
        getSystemService(AudioManager::class.java).adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
        publishVolumeMuteState(p)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(this, if (muted) "Volume muted" else "Volume unmuted", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleBrightnessCommand(payload: String, p: Prefs) {
        val pct = (payload.toIntOrNull() ?: return).coerceIn(0, 100)
        try {
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, (pct * 255 / 100).coerceIn(0, 255))
            publishBrightnessState(p)
        } catch (e: SecurityException) {
            Log.w(TAG, "WRITE_SETTINGS not granted — run: adb shell appops set $packageName WRITE_SETTINGS allow")
        }
    }

    private fun handleCameraCommand(cmd: String, p: Prefs) {
        if (!p.cameraServiceEnabled) { Log.w(TAG, "camera cmd '$cmd' ignored — camera service disabled"); return }
        Log.i(TAG, "camera cmd: $cmd  stream=${p.streamEnabled} motion=${p.motionEnabled} cameraActive=$cameraActive")
        when (cmd.uppercase()) {
            "ON" -> {
                p.cameraOn = true
                // Pick a mode if none is set — restore the last one (stream and
                // motion are mutually exclusive: RTSP owns the camera).
                if (!p.motionEnabled && !p.streamEnabled) {
                    if (p.lastMotionEnabled && !p.lastStreamEnabled) p.motionEnabled = true
                    else p.streamEnabled = true   // default to streaming
                }
                applyFeatureState(p)
                applyCameraState(p)
            }
            "OFF" -> {
                p.cameraOn = false
                if (p.motionEnabled || p.streamEnabled) {
                    p.lastMotionEnabled = p.motionEnabled
                    p.lastStreamEnabled = p.streamEnabled
                    p.motionEnabled = false
                    p.streamEnabled = false
                }
                motionDetector.reset()
                motionPublished = false
                publishRaw(HaDiscovery.motionStateTopic(p.deviceId), "OFF", 0)
                applyFeatureState(p)
                applyCameraState(p)
            }
        }
    }

    private fun handleMotionSensitivityCommand(payload: String, p: Prefs) {
        p.motionSensitivity = (payload.toIntOrNull() ?: return).coerceIn(1, 100)
        publishMotionSensitivityState(p)
    }

    // HA switches mirroring the in-app motion/streaming toggles. Motion and
    // streaming are mutually exclusive — each opens Camera 0 itself, so turning
    // one on turns the other off.
    private fun handleMotionEnableCommand(payload: String, p: Prefs) {
        if (!p.cameraServiceEnabled) { Log.w(TAG, "motion enable cmd ignored — camera service disabled"); return }
        when (payload.uppercase()) {
            "ON" -> {
                p.motionEnabled = true
                p.streamEnabled = false
                p.cameraOn = true
                applyFeatureState(p); applyCameraState(p)
            }
            "OFF" -> {
                p.motionEnabled = false
                if (p.cameraOn) { p.cameraOn = false; p.lastMotionEnabled = true; p.lastStreamEnabled = false }
                applyFeatureState(p); applyCameraState(p)
            }
        }
    }

    private fun handleStreamEnableCommand(payload: String, p: Prefs) {
        if (!p.cameraServiceEnabled) { Log.w(TAG, "stream enable cmd ignored — camera service disabled"); return }
        when (payload.uppercase()) {
            "ON" -> {
                p.streamEnabled = true
                p.motionEnabled = false
                p.cameraOn = true
                applyFeatureState(p); applyCameraState(p)
            }
            "OFF" -> {
                p.streamEnabled = false
                if (p.cameraOn) { p.cameraOn = false; p.lastStreamEnabled = true; p.lastMotionEnabled = false }
                applyFeatureState(p); applyCameraState(p)
            }
        }
    }

    // Single authority for Camera 0 ownership. RTSP streaming and motion are
    // mutually exclusive (each opens the camera directly). Every caller must be
    // on the single-threaded commandExecutor — restart()'s stop/sleep/start runs
    // OUTSIDE this lock, so only executor serialization prevents two servers
    // fighting over port 8554. @Synchronized kept as a belt.
    @Synchronized
    private fun applyCameraState(p: Prefs) {
        val on = p.cameraServiceEnabled && p.cameraOn
        when {
            on && p.streamEnabled -> {
                stopCameraStreamSilently()   // RTSP needs Camera 0
                val r = rtspStreamer ?: RtspStreamer(this).also {
                    rtspStreamer = it
                    it.onStreamDead = { reason -> onRtspStreamDead(reason) }
                    it.onViewers = { onRtspViewers() }
                }
                r.rotationOffset = p.streamRotation
                if (isAloha) r.autoRotation = displayAutoRotation(p)
                r.cameraId = p.streamCameraId
                r.sizeOverride = parseStreamSize(p.streamSize)
                r.authUser = p.rtspUser; r.authPassword = p.rtspPassword
                com.aeonos.portalha.rtspserver.FleetServerClient.batchFlush = p.rtspBatchFlush
                applyRtspClientPrefs(p)   // review b3-08 / b3-11
                if (!r.isStreaming) {
                    // withAudio taps SoundMonitor's capture (MicTapSource) — the
                    // stream itself never opens the mic, so calls/Alexa/wake word
                    // are unaffected; their yields just mute the track briefly.
                    val ok = r.start(1280, 720, encFps(p), encBitrate(p), withAudio = p.streamAudioEnabled, iFrameS = encIFrame(p))
                    // review b1-07: a start that was stuck past onDestroy must not keep Camera 0 + port 8554 for a dead instance.
                    if (ok && destroyed) { Log.w(TAG, "rtsp: start finished after the service stopped - stopping it"); r.stop(); return }
                    cameraActive = ok
                    publishRaw(HaDiscovery.cameraStateTopic(p.deviceId), if (ok) "ON" else "OFF", 1, retained = true)
                    if (ok) noteRtspStarted() else Log.w(TAG, "RTSP failed to start")
                }
            }
            on && p.motionEnabled -> {
                rtspStreamer?.stop()
                val cs = cameraStream ?: buildCameraStream(p).also { cameraStream = it }
                if (!cs.isActive) cs.start()   // onStateChange publishes camera ON
            }
            else -> {
                rtspStreamer?.stop()
                stopCameraStreamSilently()
                if (cameraActive) {
                    cameraActive = false
                    publishRaw(HaDiscovery.cameraStateTopic(p.deviceId), "OFF", 1, retained = true)
                }
            }
        }
    }

    // Stop the motion CameraStream without its onStateChange firing a stale OFF
    // (which would race an RTSP ON publish — the camera-state flicker bug).
    private fun stopCameraStreamSilently() {
        // release() = stop() + quit its HandlerThread (stop() alone leaked one thread per motion -> stream switch).
        cameraStream?.let { it.onStateChange = null; it.release() }
        cameraStream = null
    }

    // RTSP-Server 1.3.0 throws an UNCAUGHT InterruptedException from its accept
    // thread when a stream is stopped (which we must do to re-prepare the encoder
    // for a rotation change) — that would kill the whole app. Swallow ONLY that
    // specific library exception; let every other crash propagate normally.
    private fun installRtspCrashGuard() {
        if (crashGuardInstalled) return
        crashGuardInstalled = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, ex ->
            if (ex is InterruptedException &&
                ex.stackTrace.any { it.className.contains("rtspserver", ignoreCase = true) }) {
                Log.w(TAG, "swallowed RtspServer InterruptedException on ${thread.name}")
            } else {
                prev?.uncaughtException(thread, ex)
            }
        }
    }

    // ── Accelerometer auto-rotate ─────────────────────────────────────────────

    // OrientationEventListener fires continuously; debounce so a held new
    // orientation (1.2s) triggers exactly one restart, ignoring wobble near the
    // 45° boundaries.
    private fun onDeviceOrientation(snapped: Int) {
        if (snapped == lastDeviceOrientation) {           // settled back; cancel pending
            pendingDeviceOrientation = -1
            timeoutHandler.removeCallbacks(orientationApply)
            return
        }
        if (snapped != pendingDeviceOrientation) {
            pendingDeviceOrientation = snapped
            timeoutHandler.removeCallbacks(orientationApply)
            timeoutHandler.postDelayed(orientationApply, 1200)
        }
    }

    private fun commitDeviceOrientation() {
        val snapped = pendingDeviceOrientation
        pendingDeviceOrientation = -1
        if (snapped == -1 || snapped == lastDeviceOrientation) return
        lastDeviceOrientation = snapped
        val r = rtspStreamer ?: return
        // Stream rotation to keep the picture upright. On aloha (square FOV) the user
        // wants portrait->90, landscape->0; other models use the generic (device+90).
        // Only non-Portal+ models reach here (Portal+ auto-rotate is disabled — fixed cam).
        val auto = (snapped + 90) % 360
        Log.i(TAG, "orientation commit: snapped=$snapped -> auto=$auto (offset=${r.rotationOffset}, was=${r.autoRotation})")
        if (auto == r.autoRotation) return   // no actual change — leave the stream alone
        r.autoRotation = auto
        commandExecutor.submit("orientation restart") {
            if (r.isStreaming) restartStream(r, "orientation")
        }
    }

    // ── Display-rotation auto-rotate (aloha) ──────────────────────────────────

    private fun currentDisplayRotation(): Int = runCatching {
        @Suppress("DEPRECATION")
        getSystemService(WindowManager::class.java).defaultDisplay.rotation
    }.getOrDefault(0)

    /** Auto component for aloha: the display's turn from landscape (0/90/180/270), 0 when off. */
    private fun displayAutoRotation(p: Prefs): Int {
        if (!isAloha || !p.streamAutoRotate) return 0
        val deg = currentDisplayRotation() * 90
        return ((p.streamAutoRotateSign * deg) % 360 + 360) % 360
    }

    private fun registerDisplayRotationWatch() {
        if (displayRotationListener != null) return
        lastDisplayRotation = currentDisplayRotation()
        val l = object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != android.view.Display.DEFAULT_DISPLAY) return
                val rot = currentDisplayRotation()
                timeoutHandler.removeCallbacks(displayRotateApply)
                if (rot == lastDisplayRotation) return          // settled back (or not a rotation change)
                timeoutHandler.postDelayed(displayRotateApply, 2500)   // a brief app-forced turn never restarts
            }
        }
        runCatching {
            getSystemService(android.hardware.display.DisplayManager::class.java)
                .registerDisplayListener(l, Handler(Looper.getMainLooper()))
            displayRotationListener = l
        }.onFailure { Log.w(TAG, "orientation: display watch failed: ${it.message}") }
    }

    /** Re-reads the display rotation; restarts the RTSP stream only when the stream rotation changes. */
    private fun commitDisplayRotation(why: String) {
        val p = prefs ?: return
        lastDisplayRotation = currentDisplayRotation()
        commandExecutor.submit {
            val r = rtspStreamer ?: return@submit
            val auto = displayAutoRotation(p)
            if (auto == r.autoRotation) return@submit
            Log.i(TAG, "orientation: $why: display rotation=$lastDisplayRotation -> auto=$auto (base=${r.rotationOffset}, was=${r.autoRotation}) - restarting the stream")
            r.autoRotation = auto
            if (r.isStreaming) restartStream(r, "display rotation")
        }
    }

    fun rotationStatus(): String {
        val p = prefs
        val r = rtspStreamer
        return "rotation: status model=${android.os.Build.DEVICE} display=${currentDisplayRotation()} " +
            "auto=${p?.streamAutoRotate} sign=${p?.streamAutoRotateSign} base=${p?.streamRotation} " +
            "stream=${r?.let { (it.rotationOffset + it.autoRotation) % 360 } ?: "n/a"} " +
            "(offset=${r?.rotationOffset} auto=${r?.autoRotation}) watch=${if (displayRotationListener != null) "on" else "off"}"
    }

    // ── Presence + screen-off timer ───────────────────────────────────────────

    private fun handlePresenceEnableCommand(payload: String, p: Prefs) {
        p.presenceEnabled = payload.uppercase() == "ON"
        reconcilePresence(p)
        publishDisplayDiscovery(p)
        publishDisplayStates(p)
    }

    private fun handleScreenTimeoutCommand(payload: String, p: Prefs) {
        p.screenTimeoutEnabled = payload.uppercase() == "ON"
        lastActivityMs = System.currentTimeMillis()  // fresh countdown
        publishDisplayStates(p)
    }

    private fun handleScreenTimeoutMinsCommand(payload: String, p: Prefs) {
        p.screenTimeoutMinutes = payload.toIntOrNull() ?: return
        lastActivityMs = System.currentTimeMillis()
        publishDisplayStates(p)
    }

    private fun handleTempOffsetCommand(payload: String, p: Prefs) {
        p.tempOffset = payload.toFloatOrNull() ?: return
        sensorBridge?.republishTemperature()   // reflect immediately in HA
        publishRaw(HaDiscovery.tempOffsetStateTopic(p.deviceId), "%.1f".format(p.tempOffset), 1, retained = true)
    }

    // HA long-lived token set from Home Assistant (the "HA Token" text entity).
    // Stored for the Jarvis tool-provider's smart-home control. Log only the length,
    // never the secret. No state echo (the entity is optimistic / write-only).
    private fun handleHaTokenCommand(payload: String, p: Prefs) {
        val token = payload.trim()
        if (token.isEmpty()) return
        p.haToken = token
        Log.i(TAG, "ha token set from Home Assistant (len=${token.length})")
    }

    // Kiosk home page from HA ("Dashboard Path" text) or DEBUG_CONFIG. Anything that isn't a
    // path (another scheme, too long) is refused and HA is shown the value still in use; a
    // pasted full URL keeps only its path, since the kiosk only shows its own Home Assistant.
    private fun handleDashboardPathCommand(payload: String, p: Prefs) {
        val path = DashboardUrls.cleanPath(payload)
        when {
            path == null -> Log.w(TAG, "dashboard path: refused '$payload' (not a path)")
            path != p.dashboardPath -> {
                p.dashboardPath = path
                Log.i(TAG, "dashboard path: '${p.dashboardPath}' -> ${DashboardUrls.home(p.haUrl, p.dashboardPath)}")
                DashboardActivity.reloadHome()
            }
        }
        publishDashboardPathState(p)
    }

    private fun publishDashboardPathState(p: Prefs) =
        publishRaw(HaDiscovery.dashboardPathStateTopic(p.deviceId), p.dashboardPath, 1, retained = true)

    private fun hasReadLogs() =
        checkSelfPermission(android.Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED

    // Start/stop the face-presence monitor to match prefs + permission, then
    // publish the combined (face + enhanced-sound) presence state.
    private fun reconcilePresence(p: Prefs) {
        if (p.presenceEnabled && hasReadLogs()) {
            if (presenceMonitor == null) {
                presenceMonitor = PresenceMonitor { present -> onPresenceChange(present) }.also { it.start() }
            }
        } else {
            presenceMonitor?.release()
            presenceMonitor = null
            facePresent = false
            // Without READ_LOGS face detection can't run; enhanced (sound) presence
            // still can, so only warn when there's no fallback configured.
            if (p.presenceEnabled && !hasReadLogs() && !p.enhancedPresenceEnabled)
                Log.w(TAG, "presence enabled but READ_LOGS not granted — run: adb shell pm grant $packageName android.permission.READ_LOGS")
        }
        if (p.presenceEnabled) {
            recomputePresence(p)
        } else {
            lastPublishedPresence = null
            publishRaw(HaDiscovery.presenceStateTopic(p.deviceId), "OFF", 1, retained = true)
        }
    }

    private fun onPresenceChange(present: Boolean) {
        facePresent = present
        prefs?.let { recomputePresence(it) }
    }

    // Apply the coexist-with-voice-assistant setting live (toggled from settings).
    // ON  → release the mic: stop SoundMonitor, drop the Sound Level sensor from HA,
    //        and put the intercom on on-demand capture. OFF → reclaim the mic + sensor.
    // Idempotent — the isRunning() guards make repeated apply calls a no-op.
    private fun applyCoexist(p: Prefs) {
        // Our own wake word (Jarvis or Alexa) needs the mic, so it overrides coexist.
        val coexist = p.coexistVoiceAssistant && !p.wakeWordEnabled && !p.alexaWakeEnabled
        intercom?.attachSoundMonitor(if (coexist) null else soundMonitor)
        intercom?.setOnDemandCapture(coexist)
        if (coexist) {
            if (soundMonitor?.isRunning() == true) {
                soundMonitor?.stop()
                Log.i(TAG, "coexist: released mic for external voice assistant")
            }
            lastSoundLevel = -1
            // Can't update the Sound Level sensor without the mic — remove it from HA.
            publishRaw(HaDiscovery.soundDiscoveryTopic(p.deviceId), "", 1, retained = true)
        } else {
            if (soundMonitor?.isRunning() == false) {
                soundMonitor?.start()
                Log.i(TAG, "coexist: off — reclaimed mic for the sound sensor")
            }
            publishRaw(HaDiscovery.soundDiscoveryTopic(p.deviceId),
                HaDiscovery.soundConfigPayload(p.deviceId, p.deviceName), 1, retained = true)
        }
    }

    // Wake word matched — fire portal-wake's public handoff broadcast so the assistant
    // (Jarvis) wakes and takes the mic. We don't hand the mic back explicitly:
    // SoundMonitor yields on its own (its reads fail while the assistant records, then
    // it re-acquires when the assistant releases), and a cooldown blocks instant re-fire.
    // Hands-free 2-way channel opened/closed (from the shared signal, on ANY Portal — that's
    // the auto-arm). While open, hand the mic to the AEC VOICE_COMMUNICATION engine (VOX +
    // first-come floor lock); when closed, restore the warm mic (sound sensor + wake word).
    // A blue orb marks the live channel.
    private fun onTwoWayChannelChanged(open: Boolean) {
        wakeHandler.post {
            if (open == twoWayChannelOpen) return@post
            twoWayChannelOpen = open
            if (open) {
                if (inCall) {
                    // NEVER arm the 2-way mic during a live Meta call — VOX would pick up
                    // the call conversation and broadcast it to every other Portal.
                    Log.i(TAG, "2way: channel opened while in a call — not arming on this Portal")
                    twoWayChannelOpen = false
                    return@post
                }
                lastTwoWayActivityMs = System.currentTimeMillis()
                receiveOrb?.hide()          // the announce orb hands off to the 2-way orb
                soundMonitor?.stop()
                wakeHandler.postDelayed({ if (twoWayChannelOpen) twoWay?.start() }, 350L)
                if (twoWayOrb == null) twoWayOrb = AnnounceOrbOverlay(this, blue = true, interactive = true)
                    .also { it.onTap = { intercom?.closeTwoWayChannel() } }   // tap the Portal to hang up
                twoWayOrb?.show(); twoWayOrb?.setLive(true)
                wakeHandler.removeCallbacks(twoWayIdleCheck)
                wakeHandler.postDelayed(twoWayIdleCheck, 500L)
                Log.i(TAG, "2way channel: OPEN — engine armed")
            } else {
                wakeHandler.removeCallbacks(twoWayIdleCheck)
                twoWay?.stop()
                val coexist = prefs?.let { it.coexistVoiceAssistant && !it.wakeWordEnabled && !it.alexaWakeEnabled } ?: false
                if (!coexist && soundMonitor?.isRunning() == false) soundMonitor?.start()
                twoWayOrb?.hide(); twoWayOrb = null
                Log.i(TAG, "2way channel: closed — mic restored")
            }
        }
    }

    // ── Wi-Fi signal sensor (fleet 2026-10-21) ────────────────────────────────
    // RSSI read every minute (WifiInfo.rssi needs only ACCESS_WIFI_STATE); published when it moved >= 3 dB
    // or 10 min passed, so HA's recorder isn't flooded by the normal 1-2 dB jitter. No link = nothing sent.

    @Volatile private var lastWifiSignal: Int? = null
    @Volatile private var lastWifiSignalAt = 0L

    private val wifiSignalTick = object : Runnable {
        override fun run() {
            runCatching { commandExecutor.submit { publishWifiSignal(force = false) } }
            updateWifiPerfLock("60 s tick")
            timeoutHandler.postDelayed(this, WIFI_SIGNAL_TICK_MS)
        }
    }

    private fun publishWifiSignal(force: Boolean) {
        runCatching {
            val p = prefs ?: return
            if (mqtt?.isConnected != true) return
            val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java) ?: return
            @Suppress("DEPRECATION") val rssi = wm.connectionInfo?.rssi ?: return
            if (rssi >= 0 || rssi <= -127) return   // -127 = no link
            val now = android.os.SystemClock.elapsedRealtime()
            val last = lastWifiSignal
            if (!force && last != null && kotlin.math.abs(rssi - last) < 3 && now - lastWifiSignalAt < WIFI_SIGNAL_REFRESH_MS) return
            publishRaw(HaDiscovery.wifiSignalStateTopic(p.deviceId), rssi.toString(), 1, retained = true)
            lastWifiSignal = rssi; lastWifiSignalAt = now
        }
    }

    // ── Desktop mode (fleet 2026-10-22) ──────────────────────────────────────
    // HA "Show Desktop" sends the Portal to its Android home screen (the Immortal launcher) so it can be used as a
    // tablet; the camera PAUSES meanwhile (Android gives the camera to the front app - accepted by Fabio).
    // While on: userLeftDashboard (no auto-return, no wake reclaim, no wake-to-photos, no sleep cover), the
    // central guard in bringDashboardToFront, self-heal checks skipped (busyReason), the keep-alive held off (its
    // parked window removed), our screen-off timer held, Show Dashboard = wake only, non-alert navigates ignored.
    // Ends (dashboard + camera + keep-alive back): "Back to Dashboard", Desktop Minutes (default 60), 23:00 local,
    // the screen turning off, an ALERT navigate (it then shows its page), or the dashboard coming to the front
    // by itself (its launcher icon). Not persisted: a Bridge restart = desktop mode off (the normal recovery).
    @Volatile private var desktopMode = false
    @Volatile private var desktopSinceMs = 0L
    @Volatile private var desktopEndsAtMs = 0L
    @Volatile private var desktopEndWhy = ""
    @Volatile private var desktopLastEnd = ""
    private val desktopEndRunnable = Runnable { checkDesktopEnd() }
    // Fleet 2026-10-23: the floating "Back | Dashboard" pill, shown ONLY while desktop mode is on (the walls have no
    // on-screen Back/Home: bar overscanned away, Immortal quick buttons off - a full-screen app trapped the user).
    // Fleet 2026-11-16: swipe down from the top edge = desktop mode (toggle top_swipe; hidden while desktop mode is on).
    private val topSwipe by lazy { TopSwipeOverlay(this).also { t -> t.onPull = { wakeHandler.post { startDesktopNow() } } } }
    /** Main thread. Strip shown only with the toggle on and desktop mode off. */
    private fun applyTopSwipe() {
        if (toggleOn("top_swipe") && !desktopMode) topSwipe.show() else if (topSwipe.isShowing) topSwipe.hide()
    }
    private val desktopButton by lazy {
        DesktopButtonOverlay(this).also { b ->
            b.onDashboard = { wakeHandler.post { endDesktopNow("desktop button") } }
            b.onBack = { ScreenAccessibility.instance?.performBack() ?: Log.w(TAG, "desktop: Back - accessibility service not bound") }
            b.backAvailable = { ScreenAccessibility.instance != null }
        }
    }
    // With the launcher in front nothing keeps the screen on, so Android's own idle timeout (~60 s on the Portals)
    // slept it and ended desktop mode under the user (pilot 2026-10-22). Held until desktop mode ends (bounded by
    // the auto-return); the HA screen switch / power button still sleep the screen (goToSleep overrides it).
    // ON_AFTER_RELEASE: the release pokes the idle timer, else the long-expired idle timeout blanks the screen the
    // moment the dashboard comes back (seen on the pilot); a screen that is already off stays off.
    private var desktopWakeLock: PowerManager.WakeLock? = null

    private fun holdDesktopScreen(untilMs: Long) {
        runCatching {
            val wl = desktopWakeLock ?: @Suppress("DEPRECATION") getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "PortalHA:Desktop").also { it.setReferenceCounted(false); desktopWakeLock = it }
            wl.acquire((untilMs - System.currentTimeMillis()).coerceIn(60_000L, 5 * 3_600_000L) + 60_000L)
        }.onFailure { Log.w(TAG, "desktop: screen wake lock failed: ${it.message}") }
    }

    private fun releaseDesktopScreen() {
        runCatching { desktopWakeLock?.let { if (it.isHeld) it.release() } }
    }

    private fun handleDesktopCommand(payload: String) {
        when (payload.trim().uppercase()) {
            "ON", "SHOW", "TRUE", "1" -> wakeHandler.post { startDesktopNow() }
            "OFF", "BACK", "FALSE", "0" -> wakeHandler.post { endDesktopNow("Back to Dashboard") }
            "STATUS" -> wakeHandler.post { publishDesktopStatusLine() }
            // Remote tests of the floating button (no adb on the walls): a real injected touch at its centre.
            "BUTTON_TAP", "BUTTON_TAP:DASHBOARD" -> wakeHandler.post { tapDesktopButton(back = false) }
            "BUTTON_TAP:BACK" -> wakeHandler.post { tapDesktopButton(back = true) }
            "" -> {}
            else -> Log.w(TAG, "desktop: unknown command '$payload'")
        }
    }

    private fun handleDesktopMinutesCommand(payload: String, p: Prefs) {
        val n = payload.trim().toFloatOrNull()?.toInt() ?: return
        p.desktopMinutes = n
        Log.i(TAG, "desktop: minutes = ${p.desktopMinutes}")
        if (desktopMode) wakeHandler.post { scheduleDesktopEnd(p); holdDesktopScreen(desktopEndsAtMs) }
        publishDesktopState(p)
    }

    private fun desktopStatus(): String =
        "desktop: status on=$desktopMode since=${if (desktopSinceMs == 0L) "-" else isoTime(desktopSinceMs)} " +
            "endsAt=${if (desktopEndsAtMs == 0L) "-" else isoTime(desktopEndsAtMs)} ($desktopEndWhy) last='$desktopLastEnd' " +
            "dashboardFg=$dashboardForeground userLeft=$userLeftDashboard fg=$foregroundPkg ${desktopButton.status()} ${topSwipe.status()}"

    /** Main thread. Logs the status and publishes it once (not retained) on portal/<id>/desktop/status_line. */
    private fun publishDesktopStatusLine() {
        val line = desktopStatus()
        Log.i(TAG, line)
        prefs?.let { p -> commandExecutor.submit { publishRaw("portal/${p.deviceId}/desktop/status_line", line, 0, retained = false) } }
    }

    /** Main thread. Test hook: inject a touch at the floating button's Dashboard (or Back) item. */
    private fun tapDesktopButton(back: Boolean) {
        val c = desktopButton.centerOnScreen(back)
        val a = ScreenAccessibility.instance
        when {
            c == null -> Log.i(TAG, "desktop: button tap test - no ${if (back) "Back" else "Dashboard"} item showing (on=$desktopMode)")
            a == null -> Log.w(TAG, "desktop: button tap test - accessibility service not bound")
            else -> { Log.i(TAG, "desktop: button tap test at ${c[0]},${c[1]} fg=$foregroundPkg"); a.tapAt(c[0].toFloat(), c[1].toFloat()) }
        }
    }

    // The auto-return moment: Desktop Minutes from now, or 23:00 local if that comes first.
    private fun scheduleDesktopEnd(p: Prefs) {
        val now = System.currentTimeMillis()
        val timer = now + p.desktopMinutes * 60_000L
        val night = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, DESKTOP_NIGHT_HOUR); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
            if (timeInMillis <= now) add(java.util.Calendar.DAY_OF_YEAR, 1)
        }.timeInMillis
        if (night < timer) { desktopEndsAtMs = night; desktopEndWhy = "night ${DESKTOP_NIGHT_HOUR}:00" }
        else { desktopEndsAtMs = timer; desktopEndWhy = "${p.desktopMinutes} min" }
        wakeHandler.removeCallbacks(desktopEndRunnable)
        wakeHandler.postDelayed(desktopEndRunnable, (desktopEndsAtMs - now).coerceAtLeast(1_000L))
    }

    private fun checkDesktopEnd() {
        if (!desktopMode) return
        if (System.currentTimeMillis() >= desktopEndsAtMs) {
            if (Looper.myLooper() == Looper.getMainLooper()) endDesktopNow("auto-return ($desktopEndWhy)")
            else wakeHandler.post { endDesktopNow("auto-return ($desktopEndWhy)") }
        }
    }

    /** Main thread. */
    private fun startDesktopNow() {
        val p = prefs ?: return
        val why = when {
            inCall || ringing -> "a call has the screen"
            navPath.startsWith("/portal-alerts") -> "an alert page is showing ($navPath)"
            else -> null
        }
        if (why != null) { Log.i(TAG, "desktop: refused - $why"); return }
        if (desktopMode) {           // pressed again: restart the auto-return countdown, bring the launcher up again
            scheduleDesktopEnd(p); holdDesktopScreen(desktopEndsAtMs); launchHome(); desktopButton.show(); publishDesktopState(p)
            Log.i(TAG, "desktop: already on - auto-return re-armed (${desktopEndWhy}, ends ${isoTime(desktopEndsAtMs)})")
            return
        }
        if (TvAppActivity.isShowing()) { dialServer?.appRunning = false; TvAppActivity.close("desktop mode") }
        desktopMode = true
        desktopSinceMs = System.currentTimeMillis()
        userLeftDashboard = true                          // before the launcher pauses us: a choice, not a steal
        clearForegroundSteal()
        screensaver.hide()
        keepAlive?.setDesktopHold(true)                   // parked Ava window removed while the desktop is in use
        ScreenControl.wake(this)
        lastActivityMs = System.currentTimeMillis()
        scheduleDesktopEnd(p)
        holdDesktopScreen(desktopEndsAtMs)
        launchHome()
        desktopButton.show()                              // the way back over any full-screen app
        if (topSwipe.isShowing) topSwipe.hide()            // the pill is the way back while desktop mode is on
        Log.i(TAG, "desktop: ON - launcher in front, camera paused, auto-return $desktopEndWhy (${isoTime(desktopEndsAtMs)})")
        publishDesktopState(p)
    }

    private fun launchHome() {
        runCatching {
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        }.onFailure { Log.w(TAG, "desktop: HOME launch failed: ${it.message}") }
    }

    /** Main thread. [bringBack] false = the caller (an alert navigate) brings the dashboard itself. */
    private fun endDesktopNow(why: String, bringBack: Boolean = true) {
        if (!desktopMode) return
        desktopMode = false
        desktopButton.hide()                              // every exit path comes through here
        applyTopSwipe()
        desktopLastEnd = "$why at ${isoTime(System.currentTimeMillis())}"
        wakeHandler.removeCallbacks(desktopEndRunnable)
        desktopEndsAtMs = 0L
        releaseDesktopScreen()
        userLeftDashboard = false
        keepAlive?.setDesktopHold(false)                  // re-parks once the dashboard is back
        lastActivityMs = System.currentTimeMillis()
        lastInteractionMs = System.currentTimeMillis()    // no photos straight over the returning dashboard
        if (bringBack) bringDashboardToFront()            // screen off too: the camera needs us on top overnight
        Log.i(TAG, "desktop: OFF ($why) - dashboard${if (bringBack) " brought back" else ""}, keep-alive back, camera resumes")
        prefs?.let { publishDesktopState(it) }
    }

    /** setDashboardForeground(true) while the desktop is on: someone opened the dashboard from the launcher. */
    fun onDashboardFrontInDesktop() {
        if (!desktopMode) return
        if (System.currentTimeMillis() - desktopSinceMs < DESKTOP_FRONT_GRACE_MS) return   // our own HOME hand-off
        wakeHandler.post { endDesktopNow("dashboard came back to the front", bringBack = false) }
    }

    private fun publishDesktopState(p: Prefs) {
        val on = desktopMode
        val attrs = org.json.JSONObject()
            .put("since", if (on) isoTime(desktopSinceMs) else org.json.JSONObject.NULL)
            .put("ends_at", if (on && desktopEndsAtMs > 0L) isoTime(desktopEndsAtMs) else org.json.JSONObject.NULL)
            .put("ends_why", if (on) desktopEndWhy else "")
            .put("last_end", desktopLastEnd)
            .put("minutes", p.desktopMinutes)
        runCatching {
            commandExecutor.submit {
                publishRaw(HaDiscovery.desktopAttributesTopic(p.deviceId), attrs.toString(), 1, retained = true)
                publishRaw(HaDiscovery.desktopStateTopic(p.deviceId), if (on) "ON" else "OFF", 1, retained = true)
                publishRaw(HaDiscovery.desktopMinutesStateTopic(p.deviceId), p.desktopMinutes.toString(), 1, retained = true)
            }
        }
    }

    private fun isoTime(ms: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", java.util.Locale.US).format(java.util.Date(ms))
            .let { it.substring(0, it.length - 2) + ":" + it.substring(it.length - 2) }

    // ── Bridge memory sensor (fleet 2026-10-22, BridgeMemory) ─────────────────
    private var bridgeMemory: BridgeMemory? = null

    private fun publishBridgeMemory(state: String, attrs: String): Boolean {
        val p = prefs ?: return false
        if (!publishRawSent(HaDiscovery.bridgeMemoryAttributesTopic(p.deviceId), attrs, 1, retained = true)) return false
        publishRaw(HaDiscovery.bridgeMemoryStateTopic(p.deviceId), state, 1, retained = true)
        return true
    }

    // ── Daily auto update check (opt-in) ─────────────────────────────────────

    private val autoUpdateTick = object : Runnable {
        override fun run() {
            maybeAutoUpdateCheck()
            wakeHandler.postDelayed(this, UPDATE_TICK_MS)
        }
    }

    // Once a day at a drifting random hour: ask GitHub for the latest release and,
    // if it's newer and not the version the user skipped, pop the update prompt
    // (changelog + Update now / Skip this version / Later). The prompt only lands
    // while the screen is on and no call is up — otherwise the due check just
    // waits for the next hourly tick.
    private fun maybeAutoUpdateCheck(force: Boolean = false) {
        val p = prefs ?: return
        if (!force) {
            if (!p.autoUpdateCheck) return
            val now = System.currentTimeMillis()
            if (p.nextUpdateCheckMs == 0L) {
                // First arming: land at a random point in the next 24 h — staggers the
                // fleet so the Portals don't all hit GitHub at the same minute.
                p.nextUpdateCheckMs = now + (Math.random() * 24 * 3_600_000L).toLong()
                Log.i(TAG, "update: auto-check armed, first check in ${(p.nextUpdateCheckMs - now) / 60_000L} min")
                return
            }
            if (now < p.nextUpdateCheckMs) return
            if (!screenOn || inCall) return
        }
        val now = System.currentTimeMillis()
        Thread({
            val rel = runCatching { Updater.fetchLatest() }.getOrNull()
            wakeHandler.post {
                if (rel == null) {
                    p.nextUpdateCheckMs = now + 2 * 3_600_000L   // network hiccup — retry in 2 h
                    return@post
                }
                // Next check 20–28 h out: keeps roughly daily cadence while the
                // hour drifts randomly across days.
                p.nextUpdateCheckMs = now + 20 * 3_600_000L + (Math.random() * 8 * 3_600_000L).toLong()
                if (!Updater.isNewer(rel.version, BuildConfig.VERSION_NAME)) return@post
                if (rel.version == p.skippedUpdateVersion) {
                    Log.i(TAG, "update: v${rel.version} available but skipped by user")
                    return@post
                }
                Log.i(TAG, "update: v${rel.version} available (auto check) — prompting")
                runCatching {
                    startActivity(Intent(this@BridgeService, UpdatePromptActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(UpdatePromptActivity.EXTRA_VERSION, rel.version)
                        .putExtra(UpdatePromptActivity.EXTRA_NOTES, rel.notes)
                        .putExtra(UpdatePromptActivity.EXTRA_APK_URL, rel.apkUrl))
                }
            }
        }, "portal-ha-update-check").also { it.isDaemon = true }.start()
    }

    // While the channel is open, drop it on a short burst of true silence — nobody talking
    // locally (engine has no floor) AND nothing coming in. Keeps the timer fresh while I talk.
    private val twoWayIdleCheck = object : Runnable {
        override fun run() {
            if (!twoWayChannelOpen) return
            if (twoWay?.talking == true) lastTwoWayActivityMs = System.currentTimeMillis()
            val idleMs = (prefs?.twoWayIdleSecs ?: 2).coerceIn(2, 60) * 1_000L
            if (System.currentTimeMillis() - lastTwoWayActivityMs > idleMs) {
                Log.i(TAG, "2way channel: silent — closing")
                intercom?.closeTwoWayChannel()
            } else wakeHandler.postDelayed(this, 400L)
        }
    }

    // "<wake phrase> announce" matched — hands-free intercom broadcast (no assistant).
    // Wake matching pauses for the whole possible window (armed + live) so our own
    // announcement audio can't trigger anything; VoiceAnnounce.onDone re-arms sooner.
    private fun startVoiceAnnounce() {
        if (micYieldedForWake) {
            Log.i(TAG, "announce: wake during a yielded turn — ignored")
            return
        }
        if (inCall) {
            Log.i(TAG, "announce: wake during a live call — ignored")
            return
        }
        val p = prefs ?: return
        if (!p.voiceAnnounceEnabled) { Log.i(TAG, "announce: disabled in settings"); return }
        wakeDetector?.pauseMatching(36_000L)
        if (voiceAnnounce?.start() != true) wakeDetector?.pauseMatching(2_000L)
    }

    private fun fireWakeHandoff() {
        // The barge-in mic runs while Alexa speaks, so the OTHER wake routes can match on
        // her audio mid-turn — only the Alexa barge-in is valid then; don't stack a Jarvis
        // handoff (or the assist button) on top of a live Alexa conversation.
        if (micYieldedForWake) {
            Log.i(TAG, "wake: Jarvis/assist wake during a yielded turn — ignored")
            return
        }
        if (inCall) {
            Log.i(TAG, "wake: Jarvis/assist wake during a live call — ignored")
            return
        }
        val p = prefs ?: return
        val id = p.wakePhrase.trim().lowercase().substringAfterLast(' ').ifEmpty { "jarvis" }
        val pkg = p.wakeAssistantPackage
        // fleet (2026-11-21, review b2-10 / b5-09): coexist (Ava owns the mic) or no assistant installed = nothing to hand
        // off to: no yield, no wake cover, no muted music, no blocked self-heal / keep-alive for 120 s.
        val coexistOn = p.coexistVoiceAssistant && !p.wakeWordEnabled && !p.alexaWakeEnabled
        val installed = runCatching { packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)
        if (coexistOn || !installed) {
            Log.i(TAG, "wake: assist/wake hand-off ignored (${if (coexistOn) "coexist with Ava" else "$pkg not installed"})")
            return
        }
        fun broadcastAndYield() {
            runCatching {
                sendBroadcast(Intent("com.portal.wake.action.WAKE")
                    .setPackage(pkg).putExtra("com.portal.wake.extra.ID", id))
                Log.i(TAG, "wake: fired handoff -> $pkg (id=$id)")
            }.onFailure { Log.w(TAG, "wake: handoff failed: ${it.message}") }
            yieldMicForWake()
        }
        // Android 10+ denies the mic to a foreground service started while the app is in
        // the background, so the assistant hears silence when woken. Bring it to the
        // foreground first (our SYSTEM_ALERT_WINDOW allows the background-activity-start),
        // then start the conversation. Android 9 captures fine woken-in-background, so it
        // stays subtle (no takeover) there.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            wakeHandler.post {
                // Cover the screen FIRST and wait until it is verifiably on-screen, only
                // then bring the assistant up behind it — it grabs the mic completely
                // unseen. The cover comes down in bringDashboardToFront once it has the mic.
                showWakeCover(Runnable {
                    runCatching {
                        packageManager.getLaunchIntentForPackage(pkg)
                            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                            ?.let { startActivity(it); Log.i(TAG, "wake: brought $pkg to foreground") }
                    }.onFailure { Log.w(TAG, "wake: foreground launch failed: ${it.message}") }
                    wakeHandler.postDelayed({ broadcastAndYield() }, WAKE_FOREGROUND_MS)   // let the activity resume first
                })
            }
        } else {
            broadcastAndYield()
        }
    }

    // Alexa handoff: our Vosk detector heard "alexa" → poke the revived falcon client with
    // its own LISTEN broadcast (reverse-engineered from millennium; the SAME thing millennium
    // fires). Then release our warm mic so falcon can capture the follow-up command, and
    // reclaim it when falcon is done (the shared yield/reclaim path detects the assistant's
    // recording by session id and restores our mic + wake word). No screen cover / foreground
    // dance needed: falcon runs headless and, on the A9 Portals this is supported on, captures
    // fine in the background. falcon must already be linked + connected (ReadyState) — it stays
    // connected once the initial kick has established it (see Immortal provisioning).
    // True while the current handoff is to Alexa/falcon (vs Jarvis). Changes the reclaim
    // behaviour: unlike Jarvis (screen returns the instant it grabs the mic), falcon must
    // STAY foreground for the whole turn on A10 — backgrounding it re-silences its capture
    // and hides its response UI. So we hold the screen on falcon until the turn is done.
    @Volatile private var wakeIsAlexa = false
    private var alexaBar: AlexaBarOverlay? = null
    private var falconReadiness: FalconReadiness? = null

    private val screensaver by lazy {
        ScreensaverOverlay(this).also { s ->
            s.brightnessPct = prefs?.screensaverBrightness ?: 0
            s.onShowingChanged = { on ->
                reconcileWebPause(if (on) "photos" else "photos gone")
                prefs?.let { pp ->
                    publishRaw(HaDiscovery.screensaverShowingStateTopic(pp.deviceId), if (on) "ON" else "OFF", 1, retained = true)
                }
            }
        }
    }
    private val sleepCover by lazy { SleepCover(this) }
    private var dreamObserver: android.database.ContentObserver? = null
    @Volatile private var lastDreamClaimMs = 0L
    @Volatile private var dreamFightLogged = false
    // Time of the last REAL interaction (a touch or key on the dashboard). Deliberately not
    // lastActivityMs: presence resets that one to hold the screen awake, so a photo frame keyed
    // off it could never appear while somebody was standing in front of the Portal — which is
    // precisely when you want it.
    @Volatile private var lastInteractionMs = System.currentTimeMillis()
    // Set by an HA dismiss: no photos until this passes, however quiet the Portal goes.
    @Volatile private var screensaverHoldUntilMs = 0L

    @Volatile private var lastListenAtMs = 0L
    @Volatile private var alexaColdRetries = 0

    // Re-fire LISTEN after a turn falcon failed. Shared by both detection routes (the
    // fast TURN_DONE window and falcon's own ErrorEvent) so the retry timing — which is
    // the fragile part, see ALEXA_COLD_RETRY_MS — lives in exactly one place.
    private fun retryFailedAlexaTurn(reason: String) {
        alexaColdRetries++
        val delay = if (alexaColdRetries == 1) ALEXA_COLD_RETRY_MS else ALEXA_COLD_RETRY2_MS
        // ★This is what actually silences "sorry, something went wrong". We learn the turn
        // failed BEFORE she starts apologising — measured 2026-08-02: falcon's ErrorEvent
        // at LISTEN+165 ms, our detection at +206 ms, her speech at +241 ms — so muting
        // here beats the audio out by ~35 ms. The retry still recovers the turn; the user
        // gets a second of silence and then the real answer instead of half an apology.
        // Restored after the retry has taken hold (her real answer is seconds later).
        muteAlexaOutput(delay + ALEXA_ABORT_MUTE_TAIL_MS, "cold abort")
        Log.i(TAG, "wake: failed Alexa turn ($reason) -> retry #$alexaColdRetries in ${delay}ms")
        wakeHandler.postDelayed({
            if (micYieldedForWake && wakeIsAlexa) broadcastAlexaListen("cold-retry")
        }, delay)
    }

    private fun broadcastAlexaListen(tag: String) {
        runCatching {
            sendBroadcast(Intent("com.amazon.alexa.multimodal.falcon.LISTEN")
                .setPackage("com.amazon.alexa.multimodal.falcon")
                .addFlags(0x10000020))
            lastListenAtMs = System.currentTimeMillis()
            Log.i(TAG, "wake: fired Alexa LISTEN -> falcon ($tag)")
        }.onFailure { Log.w(TAG, "wake: alexa LISTEN failed: ${it.message}") }
    }

    // "alexa stop" spoken in one breath. A LISTEN can't act on words already spoken —
    // falcon would just listen to the room for ~8s, error out ("something went wrong"),
    // and kill the music session on its way down. So act locally instead.
    private fun fireAlexaStop() {
        if (micYieldedForWake) {
            if (wakeIsAlexa) {
                // Mid-turn (story speech): the barge-in LISTEN itself cuts her speech —
                // that IS the stop. She'll briefly listen and end the turn quietly.
                Log.i(TAG, "wake: 'alexa stop' mid-turn -> barge cuts her speech")
                fireAlexaHandoff()
            } else Log.i(TAG, "wake: 'alexa stop' during a non-Alexa turn — ignored")
            return
        }
        if (falconPlaying()) {
            // Music / long-form playback with the turn long over: pause her player
            // directly — instant, offline, and it doesn't tear down the session.
            Log.i(TAG, "wake: 'alexa stop' -> pausing falcon playback (media key)")
            dispatchMediaPause()
            wakeHandler.postDelayed({
                if (inCall) return@postDelayed   // a call connected meanwhile — leave it be
                if (falconPlaying()) {
                    // The key didn't take (e.g. a timer alarm, or key routing lost) —
                    // fall back to a normal listen so the user can repeat the command.
                    Log.i(TAG, "wake: media pause didn't take -> normal handoff")
                    fireAlexaHandoff()
                } else {
                    Log.i(TAG, "wake: falcon playback stopped")
                    // On A9 falcon's card is still on screen with nothing playing —
                    // restore the dashboard (no-op when we're already front).
                    bringDashboardToFront()
                }
            }, 800L)
            return
        }
        // Nothing of hers is playing — behave like a plain wake so she hears the intent.
        fireAlexaHandoff()
    }

    private fun dispatchMediaPause() {
        val am = getSystemService(AudioManager::class.java) ?: return
        val now = android.os.SystemClock.uptimeMillis()
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        }.onFailure { Log.w(TAG, "wake: media key dispatch failed: ${it.message}") }
    }

    private fun fireAlexaHandoff() {
        // A live Meta call owns the screen and the mic: foregrounding falcon would punt
        // the call into picture-in-picture and the capture would fail anyway.
        if (inCall) {
            Log.i(TAG, "wake: 'alexa' during a live call — ignored")
            wakeHandler.post {
                runCatching { Toast.makeText(this, "In a call — Alexa is unavailable", Toast.LENGTH_SHORT).show() }
            }
            return
        }
        // Barge-in: the wake word matched while a held Alexa turn is mid-speech (our mic
        // runs during her speaking phase — see startBargeListen). Falcon is already
        // foreground behind the cover, so no yield/cover dance: free the mic slot, then
        // re-fire LISTEN — falcon cuts its own speech and listens ("alexa, stop" mid-story).
        if (micYieldedForWake) {
            if (!wakeIsAlexa) { Log.i(TAG, "wake: 'alexa' during a non-Alexa turn — ignored"); return }
            Log.i(TAG, "wake: barge-in — interrupting Alexa")
            wakeHandler.removeCallbacks(reclaimDebounce)
            stopBargeListen("barge-in")
            wakeHandler.postDelayed({ broadcastAlexaListen("barge-in") }, ALEXA_BARGE_LISTEN_MS)
            return
        }
        // After a boot, falcon can take a while to reconnect on A10. Firing LISTEN at a
        // disconnected falcon just yields "sorry, something went wrong" — so if it isn't
        // ReadyState yet, tell the user it's starting up and skip; it'll work once connected.
        if (falconReadiness?.isReady() == false) {
            Log.i(TAG, "wake: heard 'alexa' but falcon not connected yet — skipping (still starting up)")
            wakeHandler.post {
                runCatching {
                    Toast.makeText(this, "Alexa is still starting up — try again in a moment",
                        Toast.LENGTH_SHORT).show()
                }
            }
            wakeDetector?.pauseMatching(2_000L)   // don't machine-gun retries
            return
        }
        wakeIsAlexa = true
        // ORDER MATTERS (this was the "sorry, something went wrong" bug): free OUR mic FIRST
        // so the slot is actually available when falcon captures, THEN bring falcon foreground,
        // THEN — after it has resumed and the slot has freed — fire LISTEN.
        yieldMicForWake()   // stops SoundMonitor + arms the reclaim watch
        fun fireListen() {
            broadcastAlexaListen("handoff")
            // Echo-style listening bar as the "speak now" cue (falcon's own UI is hidden by
            // the cover). Shows above the cover; hidden at reclaim (turn done).
            (alexaBar ?: AlexaBarOverlay(this).also { alexaBar = it }).show()
        }
        // Android 10 SILENCES a recorder that isn't the foreground app (verified: millennium
        // gets `silenced:true` in the background). Bring falcon's own activity to the front so
        // its capture is un-silenced; it renders its Alexa response (weather card etc.) itself.
        // Held foreground for the whole turn (wakeIsAlexa) — see onWakeRecordingChanged. On A9
        // falcon captures fine headless, so just fire.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Seamless, exactly like Jarvis: cover the screen FIRST, then bring falcon up
            // BEHIND the cover. The cover is an overlay, so falcon is still the top ACTIVITY
            // (its mic is un-silenced on A10) but stays hidden; its audio response plays
            // through. Unlike Jarvis we keep the cover up for the WHOLE turn (falcon must stay
            // foreground on A10) — reclaim (falcon's TURN_DONE) drops it back to the dashboard.
            wakeHandler.post {
                showWakeCover(Runnable {
                    runCatching {
                        startActivity(Intent()
                            .setClassName("com.amazon.alexa.multimodal.falcon",
                                "com.amazon.alexa.multimodal.falcon.SIMActivity")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
                        Log.i(TAG, "wake: brought falcon foreground behind cover (A10 un-silence)")
                    }.onFailure { Log.w(TAG, "wake: falcon foreground failed: ${it.message}") }
                    wakeHandler.postDelayed({ fireListen() }, ALEXA_FOREGROUND_MS)
                })
            }
        } else {
            fireListen()
        }
    }

    // After the wake fires, the assistant needs the mic but our SoundMonitor is holding
    // it — so the assistant hears silence ("ignores you"). We split the handoff into two
    // independent stages so the SCREEN comes back as fast as physically possible:
    //
    //   1. Screen: the assistant only needs the FOREGROUND to *acquire* the mic (an
    //      in-progress capture keeps running once it's backgrounded, Android 10+). So the
    //      instant it grabs the mic we hand the screen straight back to our dashboard —
    //      typically within ~1s of the wake, not when the whole conversation ends.
    //   2. Mic: our SoundMonitor stays yielded until the assistant actually STOPS
    //      recording (end of the conversation), then we reclaim the warm mic.
    //
    // Both transitions are detected event-driven via an AudioRecordingCallback (fires the
    // millisecond the recording set changes) rather than polling, so there's no fixed
    // settle/poll latency. We tell the assistant's recording apart from our own by audio
    // session id (SoundMonitor.audioSessionId) — no dependence on release/acquire timing,
    // so a fast assistant grab can't be mistaken for "nothing there".
    @Volatile private var micYieldedForWake = false
    @Volatile private var wakeConsumerSeen = false
    @Volatile private var wakeFocusReturned = false
    @Volatile private var wakeYieldStartMs = 0L
    private var wakeRecordingCallback: AudioManager.AudioRecordingCallback? = null
    private var wakePlaybackCallback: AudioManager.AudioPlaybackCallback? = null
    @Volatile private var wakeSpeakingSeen = false
    private val wakeHandler = Handler(Looper.getMainLooper())
    private val reclaimTimeout = object : Runnable {
        override fun run() {
            // The cap is a safety net for turns that end weirdly — not a limit on a healthy
            // long interaction. A story alternates speaking and listening for minutes; if
            // Alexa is audibly mid-answer OR holding the mic, push the cap back instead of
            // cutting her off; going idle re-enters the normal grace path. A pending grace
            // also defers it (it reclaims within seconds anyway) — the cap once beat a
            // fresh grace by 200ms and cut a possible follow-up short.
            val gracePending = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                wakeHandler.hasCallbacks(reclaimDebounce)
            if (wakeIsAlexa && micYieldedForWake &&
                (assistantSpeaking() || assistantRecording() || gracePending)) {
                Log.i(TAG, "wake: turn cap reached but Alexa still active -> extending")
                wakeHandler.postDelayed(this, 20_000L)
                return
            }
            reclaimMicAfterWake("timeout")
        }
    }

    // Any active recorder that isn't our own SoundMonitor = the assistant capturing.
    private fun assistantRecording(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        val ours = soundMonitor?.audioSessionId ?: -1
        val configs = runCatching { am.activeRecordingConfigurations }.getOrDefault(emptyList())
        return configs.any { it.clientAudioSessionId != ours }
    }

    // Falcon's uid + the hidden AudioPlaybackConfiguration.getClientUid() — used to tell
    // "falcon is playing SOMETHING" (voice OR music) apart from our own dashboard WebView's
    // permanently-active media player, which usage tags alone cannot do. Reflection works on
    // the fleet because provisioning sets hidden_api_policy=1; when it doesn't, callers fall
    // back to the voice-only fingerprint below.
    private val falconUid: Int by lazy {
        runCatching {
            packageManager.getApplicationInfo("com.amazon.alexa.multimodal.falcon", 0).uid
        }.getOrDefault(-1)
    }
    private val playbackClientUidMethod: java.lang.reflect.Method? by lazy {
        runCatching { AudioPlaybackConfiguration::class.java.getMethod("getClientUid") }.getOrNull()
    }

    // Any active player owned by falcon — its voice, a story soundtrack, or music.
    private fun falconPlaying(): Boolean {
        if (falconUid < 0) return false
        val m = playbackClientUidMethod ?: return assistantSpeaking()
        val am = getSystemService(AudioManager::class.java) ?: return false
        val configs = runCatching { am.activePlaybackConfigurations }.getOrDefault(emptyList())
        return configs.any { cfg -> runCatching { m.invoke(cfg) as? Int }.getOrNull() == falconUid }
    }

    // Alexa's voice, as it actually appears on the Portal (measured via dumpsys audio,
    // 2026-07-07): an AudioTrack from falcon tagged USAGE_ASSISTANCE_SONIFICATION +
    // CONTENT_TYPE_SPEECH. She does NOT use USAGE_ASSISTANT. That exact pair is the
    // narrowest "Alexa is talking" signature: the listening beeps are SONIFICATION content
    // (systemui), and our own dashboard WebView keeps a permanent MEDIA player alive —
    // matching either of those would hold the turn open forever. Falcon MUSIC playback is
    // deliberately not matched: it survives backgrounding, so reclaiming under it is fine.
    private fun assistantSpeaking(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        val configs = runCatching { am.activePlaybackConfigurations }.getOrDefault(emptyList())
        return configs.any {
            it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_SONIFICATION &&
                it.audioAttributes.contentType == AudioAttributes.CONTENT_TYPE_SPEECH
        }
    }

    // ── Barge-in ──────────────────────────────────────────────────────────────
    // While Alexa SPEAKS her mic is closed, so the Portal's capture slot is free: run our
    // warm mic + wake detector for exactly that window, letting "alexa" interrupt a long
    // response ("alexa, stop" mid-story). The slot MUST be handed straight back the moment
    // she wants it (her speech ends / her capture appears) — one of our recorders squatting
    // on the slot while falcon captures is the original "sorry, something went wrong" bug.
    private fun startBargeListen() {
        if (!micYieldedForWake || !wakeIsAlexa) return
        if (prefs?.alexaWakeEnabled != true) return
        if (soundMonitor?.isRunning() != false) return
        soundMonitor?.start()
        Log.i(TAG, "wake: barge-in armed — wake word can interrupt her")
    }

    private fun stopBargeListen(reason: String) {
        if (!micYieldedForWake) return
        if (soundMonitor?.isRunning() != true) return
        soundMonitor?.stop()
        Log.i(TAG, "wake: barge-in mic released ($reason)")
    }

    private fun yieldMicForWake() {
        if (micYieldedForWake) return
        micYieldedForWake = true
        wakeConsumerSeen = false
        wakeFocusReturned = false
        wakeSpeakingSeen = false
        alexaColdRetries = 0
        wakeYieldStartMs = System.currentTimeMillis()
        soundMonitor?.stop()        // free the mic; the wake detector idles on an empty queue
        // Pause any DLNA music so the assistant is heard. Audio focus usually does this on its
        // own once the assistant grabs it, but not every wake path takes focus — so be explicit.
        dlnaRenderer?.pauseForSystem()
        // Sendspin is muted rather than paused: it's a synchronised group stream, so stopping
        // would leave this Portal out of step with the other rooms afterwards.
        sendspinPlayer?.muteForSystem(true)
        // Overlay z-order is add order, so the Alexa bar / intercom orb — added now — land on top
        // of the now-playing screen by themselves. It must NOT be re-added during the turn though,
        // or it jumps back over them. Leave it up: hiding it would just expose the screensaver,
        // and the stack we want is Alexa/intercom → now playing → screensaver.
        systemAudioActive = true
        Log.i(TAG, "wake: yielded mic to assistant")

        val am = getSystemService(AudioManager::class.java)
        if (am != null) {
            val cb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                    onWakeRecordingChanged()
                }
            }
            wakeRecordingCallback = cb
            am.registerAudioRecordingCallback(cb, wakeHandler)
            onWakeRecordingChanged()   // in case the assistant already grabbed the mic

            // Alexa only: also watch the OUTPUT side. A long response (story) keeps playing
            // after the mic is released and even after TURN_DONE — and reclaiming then
            // backgrounds falcon, which SILENCES ITS RECORDER on A10 (the audio finishes,
            // but she can never hear a follow-up again — the interactive story dies). Track
            // her voice player so the grace only starts once she has actually stopped.
            if (wakeIsAlexa) {
                val pcb = object : AudioManager.AudioPlaybackCallback() {
                    override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                        onWakePlaybackChanged()
                    }
                }
                wakePlaybackCallback = pcb
                am.registerAudioPlaybackCallback(pcb, wakeHandler)
            }
        }

        // Absolute safety net if the assistant never records / never stops cleanly. Alexa
        // turns are short and we also reclaim on falcon's TURN_DONE, so a much tighter cap
        // keeps the wake word from going deaf for long if a turn ends weirdly.
        wakeHandler.postDelayed(reclaimTimeout, if (wakeIsAlexa) 20_000L else 120_000L)
    }

    // A voice assistant releases the mic BETWEEN turns (it stops recording to speak its
    // reply, then grabs it again for your follow-up). So a momentary "not recording" isn't
    // necessarily "done" — only reclaim if it STAYS quiet this long.
    private val reclaimDebounce = Runnable { reclaimMicAfterWake("assistant done") }

    private fun onWakeRecordingChanged() {
        if (!micYieldedForWake) return
        val elapsed = System.currentTimeMillis() - wakeYieldStartMs
        if (assistantRecording()) {
            // The assistant holds the mic. Cancel any pending reclaim (it was just an
            // inter-turn pause) and, the first time, hand the screen back immediately.
            wakeHandler.removeCallbacks(reclaimDebounce)
            // Safety net: if her capture opened while our barge-in mic was still up
            // (speech-end stop lost the race), free the slot right now.
            if (wakeIsAlexa) stopBargeListen("her capture opened")
            wakeConsumerSeen = true
            // Jarvis: return the screen the instant it grabs the mic (capture continues
            // backgrounded). Alexa/falcon: do NOT — it must stay foreground for the whole
            // turn on A10 (backgrounding re-silences it), so we return only at reclaim.
            if (!wakeFocusReturned && !wakeIsAlexa && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                wakeFocusReturned = true
                bringDashboardToFront()
                Log.i(TAG, "wake: assistant has mic (${elapsed}ms) -> dashboard back to front")
            }
        } else if (wakeConsumerSeen) {
            // Not recording — maybe done, maybe just speaking a reply (or about to ask a
            // multi-turn follow-up). Wait for it to stay quiet; if it re-grabs the mic the
            // branch above cancels this. Alexa gets the dialog grace so an ExpectSpeech
            // follow-up has room to reopen the mic — but if she's already audibly speaking,
            // don't count down at all; the playback callback starts the grace when she stops.
            wakeHandler.removeCallbacks(reclaimDebounce)
            if (wakeIsAlexa && assistantSpeaking()) {
                wakeSpeakingSeen = true
                startBargeListen()   // her mic just closed and she's talking — arm barge-in
                return
            }
            wakeHandler.postDelayed(reclaimDebounce,
                if (wakeIsAlexa) ALEXA_DIALOG_GRACE_MS else WAKE_RECLAIM_DEBOUNCE_MS)
        }
    }

    // Output-side twin of onWakeRecordingChanged, Alexa turns only. While her response is
    // audible we hold the yield open (no grace countdown, cover + falcon stay up); the
    // moment the speaker goes quiet we start the post-speech grace — so "tell me a story"
    // plays to the end and the mic still comes back a few seconds after she finishes.
    private fun onWakePlaybackChanged() {
        if (!micYieldedForWake || !wakeIsAlexa) return
        val am = getSystemService(AudioManager::class.java) ?: return
        // Log every change during a turn as usage/content pairs — if falcon's voice ever
        // shows up tagged differently than 13/1 (see assistantSpeaking), this reveals it.
        val pairs = runCatching { am.activePlaybackConfigurations }.getOrDefault(emptyList())
            .map { "${it.audioAttributes.usage}/${it.audioAttributes.contentType}" }
        Log.i(TAG, "wake: playback changed while yielded, usage/content=$pairs")
        if (assistantSpeaking()) {
            wakeHandler.removeCallbacks(reclaimDebounce)
            if (!wakeSpeakingSeen) {
                wakeSpeakingSeen = true
                Log.i(TAG, "wake: Alexa speaking -> holding turn until she stops")
            }
            if (!assistantRecording()) startBargeListen()
        } else if (wakeSpeakingSeen) {
            wakeSpeakingSeen = false
            // Give the slot back FIRST — a follow-up listen opens her capture ~250ms after
            // her voice stops, and our recorder must not be squatting on it.
            stopBargeListen("she stopped speaking")
            // Ignore the transition if she's already recording again (barge-less follow-up
            // opened the mic) — the recording branch owns the reclaim from there.
            if (!assistantRecording()) {
                Log.i(TAG, "wake: Alexa stopped speaking -> grace (${ALEXA_DIALOG_GRACE_MS}ms)")
                wakeHandler.removeCallbacks(reclaimDebounce)
                wakeHandler.postDelayed(reclaimDebounce, ALEXA_DIALOG_GRACE_MS)
            }
        }
    }

    // ── In-call awareness ─────────────────────────────────────────────────────
    // A live Meta call (Messenger/WhatsApp) plays its far-end audio tagged
    // USAGE_VOICE_COMMUNICATION — the one reliable signal on Portals (the system
    // audio mode stays NORMAL throughout a call, so it can't be used). Our own
    // audio never carries that usage (intercom playback is MEDIA), but exclude our
    // uid anyway via the same reflection used by falconPlaying(). Published to HA
    // as the "In Call" binary_sensor and consulted by the wake/announce/cast/
    // warm-up guards: a foreground grab during a call floats the call into
    // picture-in-picture (harmless but rude), and the call owns the mic anyway.
    @Volatile private var inCall = false
    @Volatile private var ringing = false
    /** A call (ringing or connected) has the screen; cleared once for the restore. */
    @Volatile private var callOwnsScreen = false
    /** The call was answered, so playback was stopped outright and must not be restored. */
    @Volatile private var callStoppedPlayback = false
    private var callWatchCallback: AudioManager.AudioPlaybackCallback? = null

    private fun computeInCall(): Boolean = anyPlaybackUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)

    /**
     * A call that is RINGING, not yet answered.
     *
     * ★This matters on its own: computeInCall only sees a CONNECTED call (voice-communication
     * audio), but a ringing one plays a ringtone. Our overlays sit above every app window, so
     * while they were up the incoming-call UI couldn't be reached — and the only thing that
     * would have moved them was the call connecting, which needs the Answer button. Calls were
     * ringing and then being logged as missed with the caller hanging up.
     */
    private fun computeRinging(): Boolean = anyPlaybackUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)

    private fun anyPlaybackUsage(usage: Int): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        val configs = runCatching { am.activePlaybackConfigurations }.getOrDefault(emptyList())
        val myUid = android.os.Process.myUid()
        return configs.any { cfg ->
            cfg.audioAttributes.usage == usage &&
                (playbackClientUidMethod?.let { m ->
                    runCatching { m.invoke(cfg) as? Int }.getOrNull()
                } ?: -1) != myUid
        }
    }

    private fun startCallWatch() {
        val am = getSystemService(AudioManager::class.java) ?: return
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                onCallStateMaybeChanged()
            }
        }
        callWatchCallback = cb
        am.registerAudioPlaybackCallback(cb, wakeHandler)
        onCallStateMaybeChanged()
    }

    private fun onCallStateMaybeChanged() {
        // Get out of the way the moment it starts RINGING — see computeRinging. Nothing is
        // published for this; it only clears the screen so Answer is reachable.
        val ringingNow = computeRinging()
        val now = computeInCall()
        if (ringingNow != ringing) {
            ringing = ringingNow
            Log.i(TAG, "call: ${if (ringingNow) "RINGING — clearing the screen" else "ringing stopped"}")
        }
        // ★One latch for "a call owns the screen", covering ringing AND connected, rather than
        // clearing on one transition and restoring on another. Split across the two edges it was
        // racy: a call answered just as the ringtone stopped satisfied NEITHER branch — the
        // ringing edge saw a connected call and skipped, then the inCall check found no
        // transition and returned — leaving the music muted with no now-playing screen.
        if (ringingNow || now) {
            if (!callOwnsScreen) {
                callOwnsScreen = true
                nowPlayingOverlay?.hide()
                runCatching { screensaver.hide() }
            }
            // ★Answering ends the music for good, rather than trying to pick it back up: taking a
            // call means you're done listening, and stopping the speaker in MA is both what you'd
            // want and far simpler than restoring mid-stream state afterwards. `inCall` still
            // holds its previous value here, so this fires once, on the answer.
            if (now && !inCall && !callStoppedPlayback) {
                callStoppedPlayback = true
                Log.i(TAG, "call: answered — stopping playback on this speaker")
                sendspinPlayer?.stopPlayback()
                dlnaRenderer?.stopFromUi()
            }
        } else if (callOwnsScreen) {
            callOwnsScreen = false
            // Un-mute regardless, or whatever plays next is silent.
            sendspinPlayer?.muteForSystem(false)
            if (callStoppedPlayback) {
                callStoppedPlayback = false
                ssTrackKey = ""     // nothing playing; the next track shows a fresh screen
                Log.i(TAG, "call: ended — playback was stopped for the call, leaving it stopped")
            } else {
                // Rang but was never answered, so the music is only muted — put it back.
                Log.i(TAG, "call: over unanswered — restoring music and the now-playing screen")
                dlnaRenderer?.resumeAfterSystem()
                ssLastTrack?.let { onSendspinTrack(it) }
            }
        }
        if (now == inCall) return
        inCall = now
        Log.i(TAG, "call: ${if (now) "IN CALL" else "call ended"}")
        // This runs on the main looper — publish from the command executor (Paho's
        // sync QoS-1 publish blocks on the PUBACK, up to timeToWait; never on the UI thread).
        prefs?.let { p ->
            commandExecutor.submit {
                publishRaw(HaDiscovery.inCallStateTopic(p.deviceId), if (now) "ON" else "OFF", 1, retained = true)
            }
        }
        if (!now) {
            // A call may have blocked a reclaim's mic restart — recover the warm mic now.
            val p = prefs
            val coexist = p?.let { it.coexistVoiceAssistant && !it.wakeWordEnabled && !it.alexaWakeEnabled } ?: false
            if (!coexist && !micYieldedForWake && soundMonitor?.isRunning() == false) {
                soundMonitor?.start()
                Log.i(TAG, "call: restarted warm mic after call end")
            }
        }
    }

    // HA "Show Dashboard" button: wake the screen and bring the dashboard forward.
    // During a call the call auto-floats into picture-in-picture and keeps running.
    private fun showDashboard() {
        // Not over our YouTube screen: HA's "Portal proximity - show dashboard" presses this whenever
        // someone walks up to the Portal - i.e. whoever is watching. "YouTube Close", an alert navigate
        // and the pad's Close end YouTube; this button only wakes the screen then.
        if (TvAppActivity.isShowing()) {
            Log.i(TAG, "show dashboard ignored - YouTube is showing (use YouTube Close)")
            wakeHandler.post { ScreenControl.wake(this); lastActivityMs = System.currentTimeMillis() }
            return
        }
        if (desktopMode) {
            Log.i(TAG, "show dashboard ignored - desktop mode is on (use Back to Dashboard)")
            wakeHandler.post { ScreenControl.wake(this); lastActivityMs = System.currentTimeMillis() }
            return
        }
        Log.i(TAG, "show dashboard requested (inCall=$inCall)")
        wakeHandler.post {
            ScreenControl.wake(this)
            lastActivityMs = System.currentTimeMillis()
            bringDashboardToFront()
        }
    }

    // fleet (2026-11-22, review b5-08): a Bridge settings screen left open on a wall blocks photos, self-heal and the Ava
    // park. 5 min without a touch (and no setup pause / desktop / call) -> the dashboard comes back to the front.
    private fun closeIdleBridgeScreen() {
        if (otherScreensResumed <= 0 || desktopMode || inCall || ringing || keepAlive?.isPaused() == true) return
        // fleet (2026-11-22 pm): idle = since the last touch OR since the screen came up, whichever is later. It counted
        // from the last touch only, so a screen opened without a touch (adb / Setup-Portal's am start, HA config_screen)
        // after > 5 min without one - or with no touch since boot - was closed again within ~10 s (Echo Show test).
        val idle = SystemClock.elapsedRealtime() - maxOf(lastTouchElapsedMs, otherScreenSinceMs)
        if (idle < 5 * 60_000L) return
        Log.i(TAG, "dashboard: a Bridge screen was left open ${idle / 1000} s without a touch - dashboard back to the front")
        wakeHandler.post { bringDashboardToFront() }
    }

    // fleet (2026-11-22, review b2-09 rest): the camera restore no longer waits for the broker (unreachable = no stream
    // for minutes after a service start with the dashboard already open). 12 s after the start, if still not streaming.
    private fun scheduleCameraRestoreOnStart() {
        wakeHandler.postDelayed({
            val p = prefs ?: return@postDelayed
            if (destroyed || !(p.cameraServiceEnabled && p.cameraOn && p.streamEnabled) || rtspStreamer?.isStreaming == true) return@postDelayed
            Log.i(TAG, "camera: not streaming 12 s after the service start - restoring it (broker not needed)")
            commandExecutor.submit { runCatching { applyCameraState(p) } }
        }, 12_000L)
    }

    private fun scheduleRestartFront() {
        val p = prefs ?: Prefs(this).also { prefs = it }
        if (!p.startOnBoot) {
            Log.i(TAG, "restart: service restarted by Android - dashboard left alone (start on boot is off)")
            return
        }
        Log.i(TAG, "restart: service restarted by Android after the app process died - the dashboard comes back unless something else is in front")
        RESTART_FRONT_DELAYS_MS.forEach { d -> wakeHandler.postDelayed({ restartFrontAttempt(d) }, d) }
        // Whatever those attempts found (screen off, ...): the camera revive keeps trying while the camera has no frames.
        scheduleCameraRevive(firstReviveDelay(), "service restart")
    }

    private fun restartFrontAttempt(delayMs: Long) {
        if (DashboardActivity.alive()) return            // back already (or never gone)
        val fg = foregroundPkg
        val why = when {
            getSystemService(PowerManager::class.java)?.isInteractive != true -> "screen off"
            inCall || ringing -> "a call"
            TvAppActivity.isShowing() -> "a cast is showing"
            keepAlive?.isPaused() == true -> "the Ava keep-alive is paused (a setup is running)"
            fg != null && fg != packageName && fg !in RESTART_FRONT_NEUTRAL_PKGS -> "another app is in front ($fg)"
            else -> null
        }
        if (why != null) {
            Log.i(TAG, "restart: dashboard not brought back at +${delayMs / 1000}s ($why)")
            return
        }
        Log.i(TAG, "restart: bringing the dashboard back (+${delayMs / 1000}s after the service restart)")
        bringDashboardToFront()
    }

    private fun bringDashboardToFront() {
        // ★Never during a call, RINGING included. Pushing the dashboard forward demotes the
        // incoming-call UI to picture-in-picture — you get a little tile to tap instead of the
        // full-screen answer/reject. Guarded here rather than at the call sites because there
        // are eight of them and any one firing mid-ring causes it.
        if (inCall || ringing) return
        // Desktop mode: the launcher is in front on purpose. Only endDesktop (button, timer, night, screen off,
        // an alert navigate, the dashboard coming back by itself) clears the flag and then brings us back.
        if (desktopMode) { Log.i(TAG, "dashboard: not brought to the front - desktop mode is on"); return }
        // Works on A9 too: falcon self-foregrounds a story/music card there, and without an
        // explicit return the end of the turn strands the user on the Meta launcher (plus a
        // long black transition) instead of the dashboard. A no-op when we're already front.
        runCatching {
            startActivity(Intent(this, DashboardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    or Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }
        keepAlive?.onDashboardStarted("dashboard to front")    // the start just covered a parked assistant
        // The dashboard is now on top (behind the cover) — give it a moment to draw,
        // then fade the frozen snapshot out to reveal the identical live dashboard.
        wakeHandler.postDelayed({ hideWakeCover() }, 300L)
    }

    // A full-screen overlay laid ON TOP of everything (TYPE_APPLICATION_OVERLAY sits above
    // all activities) to mask the ~400ms wake handoff. We put it up before bringing the
    // assistant forward, so the assistant grabs the mic completely unseen; the assistant is
    // still the top ACTIVITY underneath, so it still counts as foreground and gets the mic.
    // Two styles (Prefs.wakeCoverStyle):
    //   "whoosh"   — an orange gradient curtain slides down to cover, then slides off.
    //   "snapshot" — a frozen dashboard image crossfades in and back out.
    private var wakeCoverView: View? = null
    private var wakeCoverStyle: String = "whoosh"

    /**
     * Put the cover up and invoke [onCovered] only once the screen is ACTUALLY covered
     * (frame-commit for the snapshot, end-of-sweep for the whoosh) — launching the
     * assistant any earlier lets a frame of it slip through a not-yet-drawn cover.
     */
    private fun showWakeCover(onCovered: Runnable) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || wakeCoverView != null) { onCovered.run(); return }
        // ★Nothing to cover when the photo frame is already up. The cover hides falcon's activity
        // being brought to the front, but an activity is an APP window and our overlays sit above
        // every one of those — the screensaver is already hiding it. Putting the cover up anyway
        // blacks out the photos AND the now-playing screen a moment before the listening bar
        // appears, which is exactly the "everything vanishes" flicker.
        if (screensaver.isShowing) {
            Log.i(TAG, "wake: cover skipped — screensaver already covers the app windows")
            onCovered.run(); return
        }
        wakeCoverStyle = prefs?.wakeCoverStyle ?: "whoosh"
        val once = java.util.concurrent.atomic.AtomicBoolean(false)
        val fire = Runnable { if (once.compareAndSet(false, true)) onCovered.run() }
        if (wakeCoverStyle == "snapshot") {
            // PixelCopy reads back the composited GPU frame asynchronously (a few ms),
            // then we cover with the pixel-perfect copy. The swap is made ATOMIC: the
            // cover AND the replacement talk-button windows are staged INVISIBLE, then
            // revealed in one main-thread pass → composited in the SAME frame. The screen
            // goes {live dashboard + old buttons} → {frozen frame + new buttons} with no
            // intermediate frame, so nothing can blink and no alpha ever stacks.
            DashboardActivity.snapshot { snap ->
                val shown = runCatching {
                    if (wakeCoverView != null) { fire.run(); return@snapshot }
                    val cover = android.widget.ImageView(this).apply {
                        if (snap != null) {
                            setImageBitmap(snap)
                            scaleType = android.widget.ImageView.ScaleType.FIT_XY
                        } else setBackgroundColor(0xFF1C1C1C.toInt())
                        visibility = View.INVISIBLE   // revealed with the staged buttons
                    }
                    addCoverWindow(cover)
                    val overlays = intercomOverlays.toList()
                    val revealed = java.util.concurrent.atomic.AtomicBoolean(false)
                    var remaining = overlays.size
                    val reveal = Runnable {
                        if (revealed.compareAndSet(false, true)) {
                            cover.visibility = View.VISIBLE
                            overlays.forEach { runCatching { it.completeRefloat() } }
                            // Assistant may launch only once the covering frame is on
                            // screen (frame-commit is API 29+; this path is Q-only).
                            runCatching { cover.viewTreeObserver.registerFrameCommitCallback(fire) }
                                .onFailure { wakeHandler.post(fire) }
                            wakeHandler.postDelayed(fire, 150L)
                        }
                    }
                    if (overlays.isEmpty()) reveal.run()
                    else overlays.forEach { ov ->
                        runCatching { ov.prepareRefloat(Runnable { if (--remaining <= 0) reveal.run() }) }
                            .onFailure { if (--remaining <= 0) reveal.run() }
                    }
                    wakeHandler.postDelayed(reveal, 300L)   // cap: reveal even if staging stalls
                }
                if (shown.isFailure) {
                    Log.w(TAG, "wake: cover failed: ${shown.exceptionOrNull()?.message}")
                    fire.run()   // never block the handoff on cosmetics
                }
            }
        } else {
            val shown = runCatching {
                val h = resources.displayMetrics.heightPixels.toFloat()
                val cover = View(this).apply {
                    background = android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(0xFFFF8A2B.toInt(), 0xFFFF5A00.toInt(), 0xFFCC3300.toInt()))
                    translationY = -h   // starts off the top, sweeps down
                }
                addCoverWindow(cover)
                // Stage replacement buttons above the curtain; flip them live once it
                // fully covers (the old ones disappear behind it at the same moment).
                intercomOverlays.forEach { runCatching { it.prepareRefloat(Runnable {}) } }
                val landed = Runnable {
                    intercomOverlays.forEach { runCatching { it.completeRefloat() } }
                    fire.run()
                }
                cover.animate().translationY(0f).setDuration(170L)
                    .setInterpolator(android.view.animation.DecelerateInterpolator())
                    .withEndAction(landed).start()
                wakeHandler.postDelayed(landed, 400L)   // fallback if the animator stalls
            }
            if (shown.isFailure) {
                Log.w(TAG, "wake: cover failed: ${shown.exceptionOrNull()?.message}")
                fire.run()
            }
        }
    }

    // Attach a cover view as the top overlay window, holding the display rotation while
    // it's up (the assistant may request a different orientation — the display rotating
    // under the cover would re-lay it out mid-handoff).
    private fun addCoverWindow(cover: View) {
        // TRANSLUCENT pixel format: the whoosh reveals the live dashboard around the
        // curtain while it moves; the snapshot view itself is opaque edge to edge.
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or   // extend under the system bars
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.screenOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED
        // Immersive: keep the status/nav bars hidden while the cover is up, so the assistant's
        // (non-immersive) activity coming up behind it doesn't flash a system bar at the edge.
        @Suppress("DEPRECATION")
        cover.systemUiVisibility =
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        getSystemService(WindowManager::class.java).addView(cover, lp)
        wakeCoverView = cover
        Log.i(TAG, "wake: cover shown (style=$wakeCoverStyle)")
    }

    private fun hideWakeCover() {
        val cover = wakeCoverView ?: return
        wakeCoverView = null
        val remove = Runnable { runCatching { getSystemService(WindowManager::class.java).removeView(cover) } }
        if (wakeCoverStyle == "snapshot") {
            // Slightly slower fade back to live — softens the position-jump when the
            // content underneath (e.g. an animated screensaver) moved during the freeze.
            cover.animate().alpha(0f).setDuration(350L).withEndAction(remove).start()
        } else {
            // Continue the downward motion — the curtain slides off the bottom, revealing
            // the (live) dashboard from the top down.
            val h = resources.displayMetrics.heightPixels.toFloat()
            cover.animate().translationY(h).setDuration(220L)
                .setInterpolator(android.view.animation.AccelerateInterpolator()).withEndAction(remove).start()
        }
    }

    private fun reclaimMicAfterWake(reason: String) {
        if (!micYieldedForWake) return
        micYieldedForWake = false
        wakeHandler.removeCallbacks(reclaimTimeout)
        wakeHandler.removeCallbacks(reclaimDebounce)
        // The assistant turn is over — resume DLNA music if we paused it for the turn.
        dlnaRenderer?.resumeAfterSystem()
        sendspinPlayer?.muteForSystem(false)
        // Turn's over — let track updates through again, and catch up on anything missed.
        systemAudioActive = false
        ssLastTrack?.let { t -> onSendspinTrack(t) }
        wakeRecordingCallback?.let { cb ->
            runCatching { getSystemService(AudioManager::class.java)?.unregisterAudioRecordingCallback(cb) }
            wakeRecordingCallback = null
        }
        wakePlaybackCallback?.let { cb ->
            runCatching { getSystemService(AudioManager::class.java)?.unregisterAudioPlaybackCallback(cb) }
            wakePlaybackCallback = null
        }
        wakeSpeakingSeen = false
        // Restart the warm mic whenever we normally hold it (not just wake mode) — the sound
        // sensor / enhanced presence need it too, and an assist-button handoff also yields it.
        // Not during a live call, though: the call owns the mic; onCallStateMaybeChanged
        // restarts us when it ends.
        val coexist = prefs?.let { it.coexistVoiceAssistant && !it.wakeWordEnabled && !it.alexaWakeEnabled } ?: false
        if (!coexist && !inCall && soundMonitor?.isRunning() == false) soundMonitor?.start()
        // The assistant may still be speaking its reply; ignore wake matches briefly so
        // its audio (echoed back through the mic) can't immediately re-trigger the handoff.
        wakeDetector?.pauseMatching(3_000L)
        // Fallback: if we never handed focus back early (handoff never took, or timed out),
        // make sure the dashboard is in front now.
        // Return to the dashboard. bringDashboardToFront brings it on top BEHIND the cover and
        // fades the cover out once it's drawn (no flash of the assistant). Alexa always lands
        // here (held foreground till now). If we already returned early (Jarvis), just make
        // sure no cover lingers.
        alexaBar?.hide()   // drop the listening bar when the turn ends
        // A9: falcon shows its own story/music card (no cover there) and may still be
        // PLAYING when the turn machinery goes idle (music isn't held open). Leave the
        // card up while its audio runs — "alexa, play music" keeps the nice display —
        // but once falcon is silent, restore our dashboard explicitly, or the ended turn
        // strands the user on the Meta launcher + a long black gap.
        val leaveFalconUp = wakeIsAlexa && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            falconPlaying()
        if (leaveFalconUp) Log.i(TAG, "wake: falcon still playing (A9) -> leaving its screen up")
        // A call answered mid-turn owns the screen now — just drop the cover, don't PiP it.
        if (!wakeFocusReturned && !leaveFalconUp && !inCall) bringDashboardToFront() else hideWakeCover()
        wakeFocusReturned = false
        wakeIsAlexa = false
        Log.i(TAG, "wake: reclaimed mic ($reason, ${System.currentTimeMillis() - wakeYieldStartMs}ms total)")
    }

    // The recognizer grammar is fixed at creation, so any change to the ENABLED phrases needs
    // a fresh recognizer. This signature captures both routes (empty = that route disabled).
    private fun wakeSig(p: Prefs) =
        "${if (p.wakeWordEnabled) p.wakePhrase else ""}|${if (p.alexaWakeEnabled) p.alexaWakePhrase else ""}"

    // Start/stop the wake detector to match the prefs (live, from the apply path). Runs when
    // EITHER the Jarvis wake word OR Alexa support is on; each route is fed its own phrase
    // ("" = disabled). Wake needs our warm mic, so it ensures SoundMonitor is running.
    private fun reconcileWake(p: Prefs) {
        val want = p.wakeWordEnabled || p.alexaWakeEnabled
        val sig = wakeSig(p)
        val sigChanged = startedWakePhrase != null && startedWakePhrase != sig
        wakeDetector?.phrase = if (p.wakeWordEnabled) p.wakePhrase else ""
        wakeDetector?.alexaPhrase = if (p.alexaWakeEnabled) p.alexaWakePhrase else ""
        // Threshold applies live; the enable flag only takes effect on a (re)start
        // since the verifiers are built with the recognizer.
        wakeDetector?.verifyThreshold = p.wakeVerifyThreshold / 100f
        val verifyChanged = wakeDetector?.verifyEnabled != p.wakeVerifyEnabled
        wakeDetector?.verifyEnabled = p.wakeVerifyEnabled
        if (want) {
            if (soundMonitor?.isRunning() == false) soundMonitor?.start()
            if (wakeDetector?.isRunning() == false) {
                wakeDetector?.start(); startedWakePhrase = sig
            } else if (sigChanged || verifyChanged) {
                // New enabled-phrase set → rebuild the recognizer. Stop now and restart after a
                // short gap so the old decode thread exits (200 ms poll) before the new starts.
                wakeDetector?.stop()
                startedWakePhrase = sig
                wakeHandler.postDelayed({
                    if (prefs?.let { it.wakeWordEnabled || it.alexaWakeEnabled } == true) wakeDetector?.start()
                }, 400L)
            }
        } else if (wakeDetector?.isRunning() == true) {
            wakeDetector?.stop()
            startedWakePhrase = null
        }

        // Watch falcon's connection state only while Alexa support is on — so the handoff can
        // gate on it (skip + inform the user while falcon is still reconnecting after a boot).
        if (p.alexaWakeEnabled) {
            if (falconReadiness == null) falconReadiness = FalconReadiness().also { it.start() }
            scheduleFalconWarmup()
            startAlexaKeepWarm()
        } else {
            falconReadiness?.stop(); falconReadiness = null
            wakeHandler.removeCallbacks(alexaKeepWarm)
        }
    }

    // FALCON WARM-UP: the first LISTEN after our app restarts lands on a falcon whose voice
    // session has gone stale — it aborts within ~300ms and speaks "something went wrong",
    // then takes a few kicked turns to fully recover (measured 2026-07-07: ReadyState only
    // ~45s after the first attempt; a 19-min idle WITHOUT our restart was fine, so it's our
    // restart that staleness follows). The provisioner revives a stale falcon by simply
    // LAUNCHING its activity, so do one silent kick shortly after start: falcon foreground
    // behind the cover for a moment — no LISTEN, so no beep and no mic involvement — then
    // back to the dashboard. The user's first real "alexa" then lands on a warm falcon.
    @Volatile private var falconWarmupDone = false

    private fun scheduleFalconWarmup() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (falconWarmupDone) return
        falconWarmupDone = true
        Log.i(TAG, "wake: falcon warm-up scheduled in ${FALCON_WARMUP_DELAY_MS}ms")
        val posted = wakeHandler.postDelayed({ runFalconWarmup() }, FALCON_WARMUP_DELAY_MS)
        if (!posted) Log.w(TAG, "wake: falcon warm-up post FAILED")
    }

    // Streams falcon speaks on (her TTS is USAGE_ASSISTANCE_SONIFICATION, which maps to
    // STREAM_SYSTEM; MUSIC is muted too because the exact mapping isn't guaranteed on
    // Meta's build and a wrong guess would leave the warm-up audible).
    private val alexaOutputStreams = intArrayOf(AudioManager.STREAM_SYSTEM, AudioManager.STREAM_MUSIC)
    @Volatile private var alexaMuted = false
    private val alexaUnmute = Runnable { unmuteAlexaOutput() }

    // Silence falcon for [ms], then restore no matter what. Used around the warm-up turn,
    // which deliberately provokes her cold failure — the user must not hear it.
    private fun muteAlexaOutput(ms: Long, why: String) {
        val am = getSystemService(AudioManager::class.java) ?: return
        // Always (re)arm the restore, even if already muted — a second abort must
        // extend the window rather than let the first timer unmute mid-retry.
        wakeHandler.removeCallbacks(alexaUnmute)
        wakeHandler.postDelayed(alexaUnmute, ms)
        if (alexaMuted) return
        alexaMuted = true
        runCatching {
            alexaOutputStreams.forEach { am.adjustStreamVolume(it, AudioManager.ADJUST_MUTE, 0) }
            Log.i(TAG, "wake: falcon output muted ${ms}ms ($why)")
        }.onFailure { Log.w(TAG, "wake: mute failed: ${it.message}"); alexaMuted = false }
    }

    private fun unmuteAlexaOutput() {
        wakeHandler.removeCallbacks(alexaUnmute)
        if (!alexaMuted) return
        alexaMuted = false
        val am = getSystemService(AudioManager::class.java) ?: return
        runCatching {
            alexaOutputStreams.forEach { am.adjustStreamVolume(it, AudioManager.ADJUST_UNMUTE, 0) }
            Log.i(TAG, "wake: falcon output restored")
        }.onFailure { Log.w(TAG, "wake: unmute failed: ${it.message}") }
    }

    // Periodic deaf+muted LISTEN that keeps falcon's upload session from going stale, so
    // the user's first "alexa" captures their command instead of losing it to a cold
    // abort. Same safety as the startup warm-up: falcon is NOT foregrounded, so A10
    // silences its capture and it cannot act on anything said in the room, and its output
    // is muted so the "didn't understand" it inevitably produces is never heard.
    private val alexaKeepWarm = object : Runnable {
        override fun run() {
            val p = prefs
            if (p?.alexaWakeEnabled != true) return              // feature off — stop the loop
            wakeHandler.postDelayed(this, ALEXA_KEEPWARM_MS)     // always keep the loop alive
            if (!p.alexaKeepWarmEnabled) return                  // opt-in: see Prefs for why
            when {
                micYieldedForWake -> return          // a real turn is in flight (and warms it)
                inCall -> return                     // never inject audio work into a call
                falconPlaying() -> return            // don't mute music/stories to keep warm
                !alexaLikelyNeeded() -> return       // nobody around to talk to it
            }
            // Skip only if a turn warmed it VERY recently. Comparing against the full
            // interval here was a bug: the tick is every 45 s and lastListenAtMs is
            // always ~45 s old, so every other tick was skipped and the real cadence
            // became ~90 s — past the ~60-100 s staleness point this exists to beat.
            if (System.currentTimeMillis() - lastListenAtMs < ALEXA_KEEPWARM_SKIP_MS) return
            muteAlexaOutput(ALEXA_KEEPWARM_MUTE_MS, "keep-warm")
            // ★Hide Alexa's own blue listening bar. A LISTEN makes falcon draw
            // com.amazon.aria.AriaActivity — verified a plain BASE_APPLICATION window,
            // which our TYPE_APPLICATION_OVERLAY cover sits above (overlay windows z-order
            // above every activity). The cover is a pixel-perfect snapshot of the
            // dashboard, so nothing visibly changes; the dashboard is just frozen for the
            // few seconds the warm-up takes. Without this the panel appears to listen to
            // the room every 45 s, which is what made keep-warm unacceptable as a default.
            showWakeCover(Runnable {
                broadcastAlexaListen("keep-warm")
                wakeHandler.postDelayed({
                    // A real wake may have started mid-warm-up; its flow owns the cover then.
                    if (!micYieldedForWake) hideWakeCover()
                }, ALEXA_KEEPWARM_COVER_MS)
            })
        }
    }

    // Only bother keeping falcon warm when someone could plausibly speak: presence, or
    // recent sound if presence isn't in use. With presence off entirely we keep it warm
    // unconditionally — that Portal has no better signal.
    private fun alexaLikelyNeeded(): Boolean {
        val p = prefs ?: return false
        if (!p.presenceEnabled) return true
        if (lastPublishedPresence == true) return true
        return lastSoundActivityMs > 0 &&
            System.currentTimeMillis() - lastSoundActivityMs < SOUND_PRESENCE_HOLD_MS
    }

    private fun startAlexaKeepWarm() {
        wakeHandler.removeCallbacks(alexaKeepWarm)
        wakeHandler.postDelayed(alexaKeepWarm, ALEXA_KEEPWARM_MS)
        Log.i(TAG, "wake: falcon keep-warm loop armed (enabled=${prefs?.alexaKeepWarmEnabled}, " +
            "every ${ALEXA_KEEPWARM_MS / 1000}s when on, presence-gated)")
    }

    private fun runFalconWarmup() {
        Log.i(TAG, "wake: falcon warm-up fired (alexa=${prefs?.alexaWakeEnabled} yielded=$micYieldedForWake inCall=$inCall)")
        if (prefs?.alexaWakeEnabled != true) return
        if (micYieldedForWake) return   // a real turn is in flight — it warms falcon itself
        if (inCall) return              // never PiP a live call for a warm-up
        // ★The kick alone does NOT fix the first turn — measured repeatedly. Launching
        // SIMActivity revives a stale ACTIVITY, but what actually fails on the first real
        // "alexa" is falcon's first audio UPLOAD to Amazon (its shm buffer overruns while
        // the recognize stream is still being set up). Only an actual LISTEN exercises
        // that path, so the warm-up now fires one and SPENDS the cold failure here, where
        // nobody is waiting on it.
        //
        // Two things make that safe:
        //  - We do NOT foreground falcon for this. Backgrounded on A10 its capture is
        //    policy-silenced, so it hears dead air and CANNOT act on anything said in the
        //    room. (A foregrounded warm-up turn would be a live, unattended microphone.)
        //  - Its output is muted for the whole window, so the "sorry, something went
        //    wrong" this deliberately provokes is never audible.
        // The user's first real "alexa" then lands on a falcon whose upload path is warm.
        // NOTE: deliberately does NOT launch falcon's activity. An earlier version kicked
        // SIMActivity here (left over from the theory that a stale ACTIVITY was the
        // problem) — with no cover over it, that made falcon visibly take the screen for
        // ~2.5 s on every start, which is exactly the flicker this app exists to avoid.
        // The LISTEN above is what warms the upload session, and it needs no UI at all.
        Log.i(TAG, "wake: falcon warm-up — muted LISTEN to spend the cold failure")
        muteAlexaOutput(FALCON_WARMUP_MUTE_MS, "warm-up")
        broadcastAlexaListen("warm-up")
    }

    // Combined presence = Meta face detection OR (when enhanced) recent ambient
    // sound. Publishes only on change. Called from the presence monitor, the sound
    // callback, the display-settings apply path, and the periodic poll.
    private fun recomputePresence(p: Prefs) {
        if (!p.presenceEnabled) return
        val soundActive = p.enhancedPresenceEnabled && lastSoundActivityMs > 0 &&
            System.currentTimeMillis() - lastSoundActivityMs < SOUND_PRESENCE_HOLD_MS
        val present = facePresent || soundActive
        if (present) lastActivityMs = System.currentTimeMillis()   // keeps the screen awake
        if (lastPublishedPresence != present) {
            // fleet (2026-10-23): only a value that REACHED the broker counts as published. The first value of a run
            // is computed in onCreate before the broker connects, and publishRaw dropped it silently: the RETAINED
            // value of the previous run then stayed in HA until the next change (Upstairs Hallway: Meta presence ON
            // for 50 h straight, 10-21 00:53 -> 10-23, across 3 Bridge restarts, while Meta said absent and the
            // screen slept). An unsent value is flagged (presenceUnsent); the next connect / HA-birth burst sends it.
            lastPublishedPresence = present
            presenceUnsent = !publishRawSent(HaDiscovery.presenceStateTopic(p.deviceId), if (present) "ON" else "OFF", 1, retained = true)
            val sent = !presenceUnsent
            Log.i(TAG, "presence -> ${if (present) "DETECTED" else "CLEAR"} (face=$facePresent sound=$soundActive)" +
                if (sent) "" else " - not sent (MQTT down), resent on connect")
        }
    }

    // Runs every 15s on its own thread (independent of MQTT). Sleeps the screen
    // once it has been idle — no presence and no wake — for the configured time.
    private fun checkScreenTimeout() {
        val p = prefs ?: return
        if (!p.screenTimeoutEnabled || !screenOn) return
        // Someone's YouTube cast is playing. The cast screen's FLAG_KEEP_SCREEN_ON only blocks the
        // OS timeout; this timer is ours and used to blank the video mid-programme. Holds the
        // countdown at zero while it plays, so a paused video still sleeps on the usual schedule.
        if (TvAppActivity.isPlayingVideo()) { lastActivityMs = System.currentTimeMillis(); return }
        // Desktop mode: touches on the launcher / other apps never reach us, so this timer would blank the screen
        // under someone's finger. Held; the desktop's own auto-return (Desktop Minutes, 23:00) ends the mode.
        if (desktopMode) { lastActivityMs = System.currentTimeMillis(); checkDesktopEnd(); return }
        // Presence (face or enhanced-sound) holds the screen awake and resets the countdown —
        // unless the user has asked for the screen to sleep on schedule regardless of whether
        // anyone is there. Presence is still computed and published either way.
        recomputePresence(p)
        if (lastPublishedPresence == true && !p.screenTimeoutIgnorePresence) {
            lastActivityMs = System.currentTimeMillis(); return
        }
        if (System.currentTimeMillis() - lastActivityMs >= p.screenTimeoutMinutes * 60_000L) {
            Log.i(TAG, "screen timeout: ${p.screenTimeoutMinutes}m idle — sleeping screen")
            ScreenControl.sleep()
        }
    }

    /**
     * Show or hide the photo frame. Runs on the same 15 s tick as the screen timeout, so idle
     * detection is accurate to about that — fine for a countdown measured in minutes.
     *
     * Ordering with screen-off is deliberate and needs no extra setting: presence already resets
     * [lastActivityMs], so while somebody is in the room the screen never sleeps and the photos
     * simply stay up; once the room empties, the existing timeout sleeps the screen and the
     * !screenOn branch below takes the frame down. Photos while you're there, dark when you're not.
     */
    private fun checkScreensaver() {
        val p = prefs ?: return
        if (!p.screensaverEnabled || p.screensaverUrl.isBlank()) {
            // isStaged, not isShowing: a prestaged page is invisible but still a live WebView,
            // so switching the feature off must tear it down rather than leak it.
            if (screensaver.isStaged) screensaver.hide()
            return
        }
        // Anything that owns the screen or the mic outranks a slideshow. Same guard list as the
        // other overlays: a call, a cast, or an assistant turn must never be covered by photos.
        // ★dashboardForeground is essential, not tidiness: the overlay swallows every touch, so
        // appearing over a settings screen makes the UI unusable — fields can't be focused and
        // the keyboard never opens. Only the dashboard feeds lastInteractionMs (via
        // onUserInteraction), so any other screen would look idle and summon photos over itself.
        // ★An assistant turn only had to tear the photos down because they'd cover her UI. With
        // music playing that's no longer true — the listening bar is added after these overlays so
        // it lands on top regardless — and tearing down meant the screensaver vanished mid-track
        // and then came BACK on top of the now-playing screen.
        // NB it has to be exempted from BOTH tests: falcon's activity is brought to the front for
        // a turn, which fires setDashboardForeground(false), so !dashboardForeground takes the
        // photos down on its own even when the turn isn't counted as busy.
        val musicUp = nowPlayingOverlay?.isShowing == true
        val assistantTurn = micYieldedForWake || falconPlaying()
        val keepForMusic = musicUp && assistantTurn
        val busy = inCall || ringing || dialServer?.appRunning == true || (assistantTurn && !keepForMusic)
        if (!screenOn || busy || (!dashboardForeground && !keepForMusic)) {
            if (screensaver.isShowing) {
                Log.i(TAG, "screensaver: hiding (screenOn=$screenOn busy=$busy " +
                    "fg=$dashboardForeground musicUp=$musicUp turn=$assistantTurn)")
                screensaver.hide()
            }
            return
        }
        if (screensaver.isShowing) return
        // Held off by a recent dismiss — someone is looking at the dashboard on purpose.
        if (System.currentTimeMillis() < screensaverHoldUntilMs) return
        // fleet (2026-11-22): HA's person/dog hold (portal/<id>/photos/hold) - someone is in view, no photos.
        if (System.currentTimeMillis() < photoHoldUntilMs) return
        // With presence off there's no better signal, so the idle timer alone drives it.
        if (p.screensaverPresenceOnly && p.presenceEnabled && lastPublishedPresence != true) return
        if (System.currentTimeMillis() - lastInteractionMs < p.screensaverIdleSecs * 1000L) return
        screensaver.show(p.screensaverUrl) { exitScreensaver() }
        // Photos were just added, so they're on top — rebuild the stack above them, bottom-up:
        // now playing, then the talk buttons, which must never end up buried.
        nowPlayingOverlay?.bringToFront()
        raiseTalkButtons()
    }

    /** Centre tap: drop the photos and restart both countdowns so it doesn't reappear at once. */
    private fun exitScreensaver() {
        lastInteractionMs = System.currentTimeMillis()
        // The photo frame is its own window, so its taps never reach the dashboard's
        // dispatchTouchEvent — but a centre tap is unambiguously a person, and it should count
        // as one if they go somewhere else next.
        lastInputMs = System.currentTimeMillis()
        lastActivityMs = System.currentTimeMillis()
        screensaver.hide()
    }

    /** HA switch: turn the whole feature on or off. Off takes any showing photos down at once. */
    private fun handleScreensaverCommand(payload: String, p: Prefs) {
        val on = payload.equals("ON", ignoreCase = true)
        if (on != p.screensaverEnabled) p.screensaverEnabled = on
        if (!on) screensaver.hide()
        publishScreensaverState(p)
        Log.i(TAG, "screensaver: HA set enabled=$on")
    }

    /**
     * Dismiss now, from HA — per-device or fleet-wide. This is a "get out of the way" for a
     * motion-triggered camera pop-up, not a way to switch the feature off (that's the switch).
     * Harmless when nothing is showing, which matters for the fleet topic: every Portal receives
     * it, and most of them won't have photos up.
     *
     * The photos are then held off for a window, not merely re-counted-down: restarting the idle
     * timer alone would cover the cameras again the moment it elapsed. [payload] may carry a
     * number of seconds to override the configured default for one press (e.g. publish "300" to
     * hold five minutes); anything else uses [Prefs.screensaverDismissHoldSecs].
     */
    /** Ava's exported AvaControlReceiver closes every Ava full-screen overlay (incl. the setup tip). Never touches the camera. */
    private fun closeAvaOverlays(from: String) {
        runCatching {
            sendBroadcast(Intent("com.example.ava.ACTION_EXIT_FULLSCREEN_OVERLAYS")
                .setComponent(android.content.ComponentName("com.example.ava", "com.example.ava.receivers.AvaControlReceiver")))
        }.onSuccess { Log.i(TAG, "ava: close overlays sent ($from)") }
            .onFailure { Log.w(TAG, "ava: close overlays failed ($from): ${it.message}") }
    }

    private fun dismissScreensaverFromHa(payload: String, p: Prefs) {
        val hold = payload.trim().toIntOrNull()?.coerceIn(0, 3600) ?: p.screensaverDismissHoldSecs
        val wasShowing = screensaver.isShowing
        screensaverHoldUntilMs = System.currentTimeMillis() + hold * 1000L
        exitScreensaver()
        Log.i(TAG, "screensaver: dismissed by HA (showing=$wasShowing, held ${hold}s)")
    }

    // ── Navigate: put any HA page on this Portal, then come back ───────────────────
    // The page a navigate is showing ("" = home). Published as the Navigate entity's state.
    @Volatile private var navPath = ""
    @Volatile private var navSinceMs = 0L
    @Volatile private var cameraRestoreScheduled = false
    private val navReturn = Runnable { returnFromNavigate(timed = true) }

    /** A parsed navigate payload. [path] "" = go home. [seconds] 0 = stay until told otherwise. */
    private data class NavRequest(val path: String, val seconds: Int, val dismiss: Boolean)

    /**
     * "/x", "home", "" or {"path":"/x","seconds":180,"dismiss":true}. null = not a path (another
     * scheme, bad JSON) - refused. dismiss defaults to true.
     */
    private fun parseNavigate(payload: String): NavRequest? {
        val s = payload.trim()
        var raw = s
        var seconds = 0
        var dismiss = true
        if (s.startsWith("{")) {
            val o = runCatching { org.json.JSONObject(s) }.getOrNull() ?: return null
            raw = o.optString("path", "")
            seconds = o.optInt("seconds", 0)
            dismiss = o.optBoolean("dismiss", true)
        }
        if (raw.trim().equals("home", ignoreCase = true)) raw = ""
        val path = DashboardUrls.cleanPath(raw) ?: return null
        return NavRequest(path, seconds.coerceIn(0, 86_400), dismiss)
    }

    /**
     * HA "Navigate" (per Portal, or the fleet topic): show a page of the same Home Assistant in
     * the dashboard's own WebView - a camera view when the doorbell rings, say - and optionally
     * return home after `seconds`.
     *
     * With dismiss (the default) it is a proper "look at this": the screen wakes, the photos go
     * and are held off for `seconds` (the dismiss-hold default when 0), and the dashboard comes
     * to the front. dismiss=false only moves the page, silently - no wake, photos left alone.
     *
     * ★Camera-safe by construction: it is the dashboard's own WebView and activity, never a new
     * activity or another app, so the dashboard stays the foreground activity and Camera 0 keeps
     * streaming. And it stays out of the way of what outranks it: never during a call (ringing
     * included - bringing the dashboard forward PiPs the call UI) and never over a YouTube cast.
     */
    private fun handleNavigateCommand(payload: String, p: Prefs) {
        // "youtube" / "youtube:<video id>": open the YouTube screen (same as the HA button).
        youtubeNavigate(payload)?.let { video -> openYouTube("navigate", video.ifEmpty { null }); return }
        val req = parseNavigate(payload)
        if (req == null) { Log.w(TAG, "navigate: refused '$payload' (not a path)"); return }
        if (desktopMode) {
            if (req.path.isEmpty() || !isAlertNavigate(req)) {
                Log.i(TAG, "navigate: ignored '${req.path.ifEmpty { "home" }}' - desktop mode is on (not an alert)"); return
            }
            Log.i(TAG, "navigate: alert '${req.path}' - ending desktop mode first")
            wakeHandler.post { endDesktopNow("alert ${req.path}", bringBack = false) }   // the navigate below brings us back
        }
        if (req.path.isEmpty()) {
            if (TvAppActivity.isShowing()) { Log.i(TAG, "navigate: 'home' ignored - YouTube is showing"); return }
            wakeHandler.post { returnFromNavigate(timed = false) }; return
        }
        if (inCall || ringing) { Log.i(TAG, "navigate: ignored '${req.path}' - a call has the screen"); return }
        if (TvAppActivity.isShowing() || dialServer?.appRunning == true) {
            // An ALERT (doorbell, intruder: a timed "look at this" - the alerts always send seconds -
            // or any /portal-alerts page) outranks YouTube: close it, then show the page. Anything else waits.
            if (!isAlertNavigate(req)) {
                Log.i(TAG, "navigate: ignored '${req.path}' - YouTube is showing (not an alert)"); return
            }
            Log.i(TAG, "navigate: alert '${req.path}' - closing YouTube first")
            dialServer?.appRunning = false
            TvAppActivity.close("alert ${req.path}")
        }
        val url = DashboardUrls.page(p.haUrl, req.path)
        if (url.isEmpty()) { Log.w(TAG, "navigate: no Home Assistant URL set"); return }
        Log.i(TAG, "navigate: $url (seconds=${req.seconds}, dismiss=${req.dismiss})")
        navPath = req.path
        navSinceMs = SystemClock.elapsedRealtime()
        publishNavigateState(p)
        wakeHandler.post {
            wakeHandler.removeCallbacks(navReturn)
            // Target first: if the dashboard has to be (re)created below, its onCreate loads it.
            DashboardActivity.navigate(url)
            if (req.dismiss) {
                val now = System.currentTimeMillis()
                val holdSecs = if (req.seconds > 0) req.seconds else p.screensaverDismissHoldSecs
                // Hold BEFORE waking: the screen-on that the wake causes honours it, so
                // wake-to-photos can't put the photos straight back over the page.
                screensaverHoldUntilMs = maxOf(screensaverHoldUntilMs, now + holdSecs * 1000L)
                lastInteractionMs = now   // restart the slideshow countdown too
                lastActivityMs = now      // and the screen-off one
                screensaver.hide()
                ScreenControl.wake(this)
                // Mid assistant turn the assistant must keep the front (its mic is silenced in
                // the background); the end of the turn brings the dashboard back, on this page.
                if (!micYieldedForWake) bringDashboardToFront()
                wakeHandler.postDelayed({
                    if (navPath.isNotEmpty() && screensaver.isShowing &&
                        System.currentTimeMillis() < screensaverHoldUntilMs) screensaver.hide()
                }, NAV_PHOTO_RECHECK_MS)
            }
            if (req.seconds > 0) wakeHandler.postDelayed(navReturn, req.seconds * 1000L)
        }
    }

    /** An alert-style navigate: shown with dismiss and either timed (seconds) or a /portal-alerts page. */
    private fun isAlertNavigate(req: NavRequest): Boolean =
        req.dismiss && (req.seconds > 0 || req.path.startsWith("/portal-alerts"))

    /** "youtube" -> "", "youtube:<id>" (or a JSON path of either) -> the id; null = not a YouTube request. */
    private fun youtubeNavigate(payload: String): String? {
        var s = payload.trim()
        if (s.startsWith("{")) s = runCatching { org.json.JSONObject(s).optString("path", "") }.getOrDefault("").trim()
        s = s.trimStart('/')
        if (s.equals("youtube", ignoreCase = true)) return ""
        if (s.startsWith("youtube:", ignoreCase = true)) {
            val id = s.substring(8).trim()
            return if (TvAppActivity.isVideoId(id)) id else ""
        }
        return null
    }

    // -- YouTube screen (TvAppActivity standalone) ----------------------------------
    private fun handleYoutubeCommand(payload: String) {
        val s = payload.trim()
        when {
            s.equals("open", true) || s.equals("on", true) -> openYouTube("HA button")
            s.startsWith("open:", true) -> openYouTube("HA", s.substring(5).trim())
            s.equals("close", true) || s.equals("off", true) -> closeYouTube("HA button")
            else -> Log.w(TAG, "youtube: unknown command '${s.take(40)}'")
        }
    }

    /**
     * Open the YouTube screen. One of OUR activities, in the dashboard's task: the camera keeps
     * streaming and the keep-alive parks Ava next to it. Never over a call or an alert page.
     */
    private fun openYouTube(why: String, video: String? = null) {
        wakeHandler.post {
            if (inCall || ringing) { Log.i(TAG, "youtube: open refused ($why) - a call has the screen"); return@post }
            if (navPath.startsWith("/portal-alerts")) { Log.i(TAG, "youtube: open refused ($why) - an alert page is showing ($navPath)"); return@post }
            if (navPath.isNotEmpty()) returnFromNavigate(timed = false)   // the dashboard waits at home underneath
            Log.i(TAG, "youtube: open ($why${if (video != null) ", video $video" else ""})")
            val now = System.currentTimeMillis()
            lastActivityMs = now; lastInteractionMs = now
            screensaver.hide()
            ScreenControl.wake(this)
            runCatching { TvAppActivity.launchStandalone(this, video) }
                .onFailure { Log.w(TAG, "youtube: open failed: ${it.message}") }
        }
    }

    // -- Watch together (WatchTogether + SyncClock) ------------------------------------
    val watch: WatchTogether by lazy {
        WatchTogether(object : WatchTogether.Host {
            override val slug: String get() = WatchTogether.slugOf(prefs?.deviceName ?: "")
            override val calibrationMs: Int get() = prefs?.watchCalibrationMs ?: 0
            override fun publishFleet(json: String) { commandExecutor.submit { publishRaw(WatchTogether.TOPIC, json, 1) } }
            override fun publishMember(slug: String, json: String) {
                commandExecutor.submit { publishRaw(WatchTogether.MEMBERS_PREFIX + slug, json, 1, retained = true) }
            }
            override fun publishState(state: String, attrs: org.json.JSONObject) {
                val p = prefs ?: return
                commandExecutor.submit {
                    publishRaw(HaDiscovery.watchStateTopic(p.deviceId), state, 1, retained = true)
                    publishRaw(HaDiscovery.watchAttributesTopic(p.deviceId), attrs.toString(), 1, retained = true)
                }
            }
            override fun openYouTube() = this@BridgeService.openYouTube("watch together")
            override fun closeYouTube(why: String) = this@BridgeService.closeYouTube(why)
        })
    }

    private fun closeYouTube(why: String) {
        if (!TvAppActivity.isShowing()) { Log.i(TAG, "youtube: close ($why) - not showing"); publishYoutubeStateAsync(); return }
        dialServer?.appRunning = false
        TvAppActivity.close(why)
    }

    private fun publishYoutubeStateAsync() { prefs?.let { p -> commandExecutor.submit { runCatching { publishYoutubeState(p) } } } }

    private fun publishYoutubeState(p: Prefs) {
        val showing = TvAppActivity.isShowing()
        publishRaw(HaDiscovery.youtubeStateTopic(p.deviceId), if (showing) "ON" else "OFF", 1, retained = true)
        val attrs = org.json.JSONObject()
            .put("mode", TvAppActivity.mode().ifEmpty { "none" })
            .put("playing", TvAppActivity.isReallyPlaying())
            .put("video", TvAppActivity.videoId())
        publishRaw(HaDiscovery.youtubeAttributesTopic(p.deviceId), attrs.toString(), 1, retained = true)
    }

    /** Back to the dashboard path. [timed]: the navigate's own timer, which waits out active use. */
    private fun returnFromNavigate(timed: Boolean) {
        wakeHandler.removeCallbacks(navReturn)
        if (timed) {
            val touched = lastTouchElapsedMs
            val since = SystemClock.elapsedRealtime() - touched
            if (touched > 0L && since < NAV_RETURN_TOUCH_GRACE_MS) {
                wakeHandler.postDelayed(navReturn, NAV_RETURN_TOUCH_GRACE_MS - since)
                return
            }
        }
        val was = navPath
        navPath = ""
        DashboardActivity.navigate(null)
        Log.i(TAG, "navigate: home (${if (timed) "timer" else "asked"}; was '$was')")
        prefs?.let { p -> commandExecutor.submit { publishNavigateState(p) } }
    }

    private fun publishNavigateState(p: Prefs) =
        publishRaw(HaDiscovery.navigateStateTopic(p.deviceId), navPath, 1, retained = true)

    /**
     * Take (or hand back) the system screensaver slot.
     *
     * Meta's power policy starts a dream at the screen timeout no matter what
     * `screensaver_enabled`, `screensaver_activate_on_sleep` or `screensaver_activate_on_dock`
     * say — all three were measured being ignored — and a TYPE_DREAM window sits above every
     * overlay we can draw, so it cannot be hidden either. The only way to stop the launcher's
     * screensaver appearing on every wake is for OUR dream to be the one that runs.
     *
     * Both keys are set: `screensaver_components` is what runs, and `screensaver_default_component`
     * is what the framework falls back to. The previous pair is remembered so switching this off
     * restores exactly what was there.
     */
    /**
     * Watch the screensaver slot and take it back if anything else claims it.
     *
     * Claiming once at startup is not enough on a real Portal: the launcher owns this setting too,
     * and Immortal rewrites it to its own PhotoDreamService every time its home screen runs —
     * which is every boot and every HOME kick. Reconciling only at service start meant we lost
     * the slot within minutes and never noticed, so the wake-flash fix quietly stopped working.
     *
     * A ContentObserver makes us the last writer without polling. Our own write fires this too,
     * but the reconcile no-ops when the value already reads as ours, so it settles immediately
     * rather than echoing.
     */
    private fun startDreamWatch() {
        if (dreamObserver != null) return
        val obs = object : android.database.ContentObserver(wakeHandler) {
            override fun onChange(selfChange: Boolean) {
                val p = prefs ?: return
                if (p.claimDreamSlot) reconcileDreamSlot(p)
            }
        }
        runCatching {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(DREAM_COMPONENTS), false, obs)
            dreamObserver = obs
            Log.i(TAG, "dream: watching the screensaver slot")
        }.onFailure { Log.w(TAG, "dream: could not watch the slot: ${it.message}") }
    }

    private fun reconcileDreamSlot(p: Prefs) {
        runCatching {
            val ours = "$packageName/.BlankDreamService"
            val cr = contentResolver
            val cur = Settings.Secure.getString(cr, DREAM_COMPONENTS) ?: ""
            if (p.claimDreamSlot) {
                if (cur == ours) return
                // Anti-thrash. Claiming is normally a one-off, but the slot is shared with
                // whatever launcher is installed and Immortal rewrites it every time its home
                // screen runs. If something ever wrote back instantly and forever, two apps
                // would spin on this key; refusing to write twice in quick succession bounds
                // that to a slow alternation instead of a hot loop.
                val now = System.currentTimeMillis()
                if (now - lastDreamClaimMs < DREAM_RECLAIM_MIN_MS) {
                    if (!dreamFightLogged) {
                        dreamFightLogged = true
                        Log.w(TAG, "dream: something keeps taking the screensaver slot back ('$cur') — backing off")
                    }
                    return
                }
                lastDreamClaimMs = now
                // Only record the first time, or a second pass would save our own value as the
                // thing to restore and the original would be lost forever.
                if (p.dreamRestoreComponents.isBlank()) {
                    p.dreamRestoreComponents = cur
                    p.dreamRestoreDefault = Settings.Secure.getString(cr, DREAM_DEFAULT) ?: ""
                }
                Settings.Secure.putString(cr, DREAM_COMPONENTS, ours)
                Settings.Secure.putString(cr, DREAM_DEFAULT, ours)
                Log.i(TAG, "dream: claimed the screensaver slot (was '$cur')")
            } else if (p.dreamRestoreComponents.isNotBlank()) {
                Settings.Secure.putString(cr, DREAM_COMPONENTS, p.dreamRestoreComponents)
                Settings.Secure.putString(cr, DREAM_DEFAULT, p.dreamRestoreDefault)
                Log.i(TAG, "dream: released the slot back to '${p.dreamRestoreComponents}'")
                p.dreamRestoreComponents = ""
                p.dreamRestoreDefault = ""
            }
        }.onFailure { Log.w(TAG, "dream slot reconcile failed: ${it.message}") }
    }

    /**
     * Shorten (or restore) Portal OS's own screen timeout — its "ambient display" setting, which
     * is plain `system screen_off_timeout` and ships at five minutes.
     *
     * It does nothing while our dashboard is in front, because FLAG_KEEP_SCREEN_ON blocks the
     * timeout path outright; it only applies in the windows where something else owns the screen,
     * after a boot or a foreground steal. Reported from the field: dropping it to a minute was
     * what let the app be "left alone on top of the launcher", because the OS reaches its
     * ambient/sleep decision sooner and the launcher stops sitting there.
     *
     * Off by default and fully reversible — the previous value is remembered and put back — since
     * this is a system-wide setting the owner may have chosen deliberately. Needs WRITE_SETTINGS,
     * which the app already holds for the brightness slider.
     */
    private fun reconcileOsTimeout(p: Prefs) {
        runCatching {
            val cur = Settings.System.getInt(contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, -1)
            if (p.shortenOsTimeout) {
                if (cur == OS_TIMEOUT_SHORT_MS) return
                // Record once, or a second pass would save our own value as the thing to restore.
                if (p.osTimeoutRestore < 0 && cur > 0) p.osTimeoutRestore = cur
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, OS_TIMEOUT_SHORT_MS)
                Log.i(TAG, "os timeout: shortened to ${OS_TIMEOUT_SHORT_MS}ms (was ${cur}ms)")
            } else if (p.osTimeoutRestore >= 0) {
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, p.osTimeoutRestore)
                Log.i(TAG, "os timeout: restored to ${p.osTimeoutRestore}ms")
                p.osTimeoutRestore = -1
            }
        }.onFailure { Log.w(TAG, "os timeout reconcile failed: ${it.message}") }
    }

    private fun handleScreensaverBrightnessCommand(payload: String, p: Prefs) {
        val pct = payload.trim().toFloatOrNull()?.toInt() ?: return
        p.screensaverBrightness = pct
        screensaver.brightnessPct = p.screensaverBrightness
        publishScreensaverState(p)
        Log.i(TAG, "screensaver: photo brightness set to ${p.screensaverBrightness}%")
    }

    private fun handleScreensaverHoldCommand(payload: String, p: Prefs) {
        val secs = payload.trim().toFloatOrNull()?.toInt() ?: return
        p.screensaverDismissHoldSecs = secs
        publishScreensaverState(p)
        Log.i(TAG, "screensaver: dismiss hold set to ${p.screensaverDismissHoldSecs}s")
    }

    private fun publishScreensaverState(p: Prefs) {
        publishRaw(HaDiscovery.screensaverStateTopic(p.deviceId),
            if (p.screensaverEnabled) "ON" else "OFF", 1, retained = true)
        publishRaw(HaDiscovery.screensaverHoldStateTopic(p.deviceId),
            p.screensaverDismissHoldSecs.toString(), 1, retained = true)
        publishRaw(HaDiscovery.screensaverBrightnessStateTopic(p.deviceId),
            p.screensaverBrightness.toString(), 1, retained = true)
        publishRaw(HaDiscovery.screensaverShowingStateTopic(p.deviceId),
            if (screensaver.isShowing) "ON" else "OFF", 1, retained = true)
    }

    private fun publishDisplayStates(p: Prefs) {
        publishScreensaverState(p)
        publishRaw(HaDiscovery.presenceEnableStateTopic(p.deviceId), if (p.presenceEnabled) "ON" else "OFF", 1, retained = true)
        publishRaw(HaDiscovery.screenTimeoutStateTopic(p.deviceId), if (p.screenTimeoutEnabled) "ON" else "OFF", 1, retained = true)
        publishRaw(HaDiscovery.screenTimeoutMinsStateTopic(p.deviceId), p.screenTimeoutMinutes.toString(), 1, retained = true)
    }

    // Bring the HA motion entities and switch states in line with the current
    // motion/stream prefs. Camera ownership (RTSP vs motion) is handled
    // separately by applyCameraState.
    private fun applyFeatureState(p: Prefs) {
        if (p.motionEnabled) {
            publishRaw(HaDiscovery.motionDiscoveryTopic(p.deviceId),
                HaDiscovery.motionConfigPayload(p.deviceId, p.deviceName), 1, retained = true)
            publishRaw(HaDiscovery.motionSensitivityDiscoveryTopic(p.deviceId),
                HaDiscovery.motionSensitivityConfigPayload(p.deviceId, p.deviceName), 1, retained = true)
            publishMotionSensitivityState(p)
        } else {
            motionDetector.reset()
            motionPublished = false
            HaDiscovery.motionEntityTopics(p.deviceId).forEach { publishRaw(it, "", 1, retained = true) }
        }

        publishFeatureSwitchStates(p)
    }

    private fun publishFeatureSwitchStates(p: Prefs) {
        publishRaw(HaDiscovery.motionEnableStateTopic(p.deviceId), if (p.motionEnabled) "ON" else "OFF", 1, retained = true)
        publishRaw(HaDiscovery.streamEnableStateTopic(p.deviceId), if (p.streamEnabled) "ON" else "OFF", 1, retained = true)
    }

    // ── State publishers ──────────────────────────────────────────────────────

    fun publishState(state: String) {
        val p = prefs ?: Prefs(this)
        publishRaw(HaDiscovery.stateTopic(p.deviceId), state, 1, retained = true)
    }

    private fun publishSensitivityState(p: Prefs) =
        publishRaw(HaDiscovery.sensitivityStateTopic(p.deviceId), "%.1f".format(p.tapThreshold), 1, retained = true)

    private fun publishMicState(p: Prefs) =
        publishRaw(HaDiscovery.micMuteStateTopic(p.deviceId),
            if (getSystemService(AudioManager::class.java).isMicrophoneMute) "ON" else "OFF", 1, retained = true)

    private fun publishVolumeState(p: Prefs) {
        lastVolumePercent = currentVolumePercent()
        publishRaw(HaDiscovery.volumeStateTopic(p.deviceId), lastVolumePercent.toString(), 1, retained = true)
    }

    private fun publishVolumeMuteState(p: Prefs) {
        val muted = getSystemService(AudioManager::class.java).isStreamMute(AudioManager.STREAM_MUSIC)
        lastVolumeMuted = muted
        publishRaw(HaDiscovery.volumeMuteStateTopic(p.deviceId), if (muted) "ON" else "OFF", 1, retained = true)
    }

    private fun publishBrightnessState(p: Prefs) {
        lastBrightnessPercent = currentBrightnessPercent()
        publishRaw(HaDiscovery.brightnessStateTopic(p.deviceId), lastBrightnessPercent.toString(), 1, retained = true)
    }

    private fun publishMotionSensitivityState(p: Prefs) =
        publishRaw(HaDiscovery.motionSensitivityStateTopic(p.deviceId), p.motionSensitivity.toString(), 1, retained = true)

    // ── Device state helpers ──────────────────────────────────────────────────

    private fun currentVolumePercent(): Int {
        val am = getSystemService(AudioManager::class.java)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max > 0) am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max else 0
    }

    private fun currentBrightnessPercent(): Int =
        (Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) * 100 / 255).coerceIn(0, 100)

    // ── Camera overlay (keeps process in "visible" state for background camera) ─

    private fun showCameraOverlay() {
        if (cameraOverlay != null) return
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted — run: adb shell appops set $packageName SYSTEM_ALERT_WINDOW allow")
            return
        }
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val wm = getSystemService(WindowManager::class.java)
                val v = View(this)
                val params = WindowManager.LayoutParams(
                    1, 1,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT
                ).also { it.alpha = 0f }
                wm.addView(v, params)
                cameraOverlay = v
                Log.i(TAG, "Camera overlay shown — process is now in visible state")
            }.onFailure { Log.w(TAG, "Could not show camera overlay: ${it.message}") }
        }
    }

    private fun hideCameraOverlay() {
        val v = cameraOverlay ?: return
        cameraOverlay = null
        Handler(Looper.getMainLooper()).post {
            runCatching { getSystemService(WindowManager::class.java).removeView(v) }
        }
    }

    // ── MQTT helpers ──────────────────────────────────────────────────────────

    // fleet (2026-11-09, audit bridge-code.3): publishRaw no longer blocks its caller. It used Paho's synchronous
    // publish on the CALLER's thread - a QoS-1 publish waits for the PUBACK up to timeToWait (30 s): on the main thread
    // (screensaver callback), inside applyCameraState's monitor, on the single command thread (Coffee Area 11-07: a
    // self-heal stream restart sat 12 s behind the 20 s re-publish burst). Now ONE publisher thread sends in order with
    // a 5 s wait per message ([PUB_WAIT_MS]; after that the message stays in flight inside Paho, only the wait ends).
    // Retained topics are coalesced (a newer value replaces a still-queued older one = last value wins); events are
    // never coalesced. With no session up a publish is dropped as before - now counted (status line 'mqttpub ...').
    // The connect burst on the MQTT thread itself (availability, purges, subscribes, discovery, first states) stays
    // synchronous with the 30 s wait: order matters there and slow links (Office) need it.
    private fun publishRaw(topic: String, payload: String, qos: Int = 0, retained: Boolean = false) {
        if (Thread.currentThread() === mqttThread || Thread.currentThread() === pubThread) {
            runCatching {
                val msg = MqttMessage(payload.toByteArray()).also { it.qos = qos; it.isRetained = retained }
                val q = if (Thread.currentThread() === mqttThread) burstTokens else null
                val c = mqtt
                if (q != null && c != null) {
                    // Connect burst with burst_pipeline on (review b1-02): no PUBACK wait per state, up to PIPELINE_WINDOW in flight.
                    while (q.size >= PIPELINE_WINDOW) runCatching { q.removeFirst().waitForCompletion(c.timeToWait) }
                    q.addLast(c.getTopic(topic).publish(msg))
                } else c?.publish(topic, msg)
            }
            return
        }
        enqueuePublish(topic, payload.toByteArray(), qos, retained)
    }

    // fleet (2026-11-20, review b1-02): set (MQTT thread only) while the connect burst sends its first states with the
    // burst_pipeline toggle on; null = the old synchronous publish.
    @Volatile private var burstTokens: ArrayDeque<IMqttDeliveryToken>? = null

    // publishRaw that tells whether the message was handed over while a session is CONNECTED (false = dropped).
    private fun publishRawSent(topic: String, payload: String, qos: Int = 0, retained: Boolean = false): Boolean {
        val c = mqtt
        if (c == null || !c.isConnected) return false
        publishRaw(topic, payload, qos, retained)
        return true
    }

    private class PendingPub(val topic: String, @Volatile var payload: ByteArray, @Volatile var qos: Int, val retained: Boolean)
    private val pubLock = Object()
    private val pubQueue = ArrayDeque<PendingPub>()
    private val pubRetained = HashMap<String, PendingPub>()
    @Volatile private var pubThread: Thread? = null
    private val pubQueued = java.util.concurrent.atomic.AtomicLong()
    private val pubSent = java.util.concurrent.atomic.AtomicLong()
    private val pubSlow = java.util.concurrent.atomic.AtomicLong()
    private val pubCoalesced = java.util.concurrent.atomic.AtomicLong()
    private val pubDroppedState = java.util.concurrent.atomic.AtomicLong()
    private val pubDroppedEvent = java.util.concurrent.atomic.AtomicLong()
    private val pubFailed = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var pubMaxDepth = 0
    @Volatile private var pubLastProblem = ""
    @Volatile private var pubLastProblemLogMs = 0L

    private fun pubStatus(): String = synchronized(pubLock) {
        "mqttpub queued=${pubQueued.get()} sent=${pubSent.get()} slow=${pubSlow.get()} coalesced=${pubCoalesced.get()} " +
            "dropped_state=${pubDroppedState.get()} dropped_event=${pubDroppedEvent.get()} failed=${pubFailed.get()} " +
            "depth=${pubQueue.size} max_depth=$pubMaxDepth last_problem='$pubLastProblem'"
    }

    private fun ensurePublisher() {
        if (pubThread?.isAlive == true) return
        synchronized(pubLock) {
            if (pubThread?.isAlive == true) return
            pubThread = Thread(::publishLoop, "portal-ha-mqtt-pub").also { it.isDaemon = true; it.start() }
        }
    }

    private fun enqueuePublish(topic: String, payload: ByteArray, qos: Int, retained: Boolean) {
        ensurePublisher()
        synchronized(pubLock) {
            if (retained) {
                val q = pubRetained[topic]
                if (q != null) { q.payload = payload; q.qos = qos; pubCoalesced.incrementAndGet(); return }
            }
            if (pubQueue.size >= PUB_QUEUE_MAX) {
                (if (retained) pubDroppedState else pubDroppedEvent).incrementAndGet()
                pubProblem("queue full ($PUB_QUEUE_MAX) - dropped ${if (retained) "state" else "event"} $topic")
                return
            }
            val e = PendingPub(topic, payload, qos, retained)
            pubQueue.addLast(e)
            if (retained) pubRetained[topic] = e
            pubQueued.incrementAndGet()
            if (pubQueue.size > pubMaxDepth) pubMaxDepth = pubQueue.size
            pubLock.notifyAll()
        }
    }

    private fun pubProblem(what: String) {
        pubLastProblem = what
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - pubLastProblemLogMs > 10_000L) { pubLastProblemLogMs = now; Log.w(TAG, "mqtt-pub: $what (${pubStatusNoLock()})") }
    }

    private fun pubStatusNoLock(): String =
        "sent=${pubSent.get()} slow=${pubSlow.get()} dropped_state=${pubDroppedState.get()} dropped_event=${pubDroppedEvent.get()} failed=${pubFailed.get()}"

    // fleet (2026-11-20, review b1-02): with the burst_pipeline toggle on the publisher keeps up to PUB_WINDOW messages in
    // flight instead of waiting for each PUBACK (stop-and-wait = one message per round trip: ~3/s on Office's link).
    // Same order on the wire (one sender thread), same QoS; each message still gets its PUB_WAIT_MS before it counts as
    // slow. Toggle off = the old one-at-a-time wait. Publisher thread only.
    private class InFlight(val tok: IMqttDeliveryToken, val topic: String, val sentAt: Long)
    private val pubInFlight = ArrayDeque<InFlight>()

    private fun settleInFlight(keep: Int) {
        while (pubInFlight.size > keep) {
            val f = pubInFlight.removeFirst()
            val left = PUB_WAIT_MS - (android.os.SystemClock.elapsedRealtime() - f.sentAt)
            try {
                f.tok.waitForCompletion(left.coerceAtLeast(1L))
                pubSent.incrementAndGet()
            } catch (t: org.eclipse.paho.client.mqttv3.MqttException) {
                if (t.reasonCode == org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CLIENT_TIMEOUT.toInt()) {
                    pubSlow.incrementAndGet(); pubProblem("no ack within ${PUB_WAIT_MS / 1000} s for ${f.topic} (still in flight)")
                } else { pubFailed.incrementAndGet(); pubProblem("publish failed (${t.reasonCode} ${t.message}) - ${f.topic}") }
            }
        }
    }

    private fun publishLoop() {
        while (true) {
            var next: PendingPub? = null
            synchronized(pubLock) {
                // Block only when nothing is queued AND nothing is in flight; otherwise settle the in-flight ones first.
                if (pubInFlight.isEmpty()) {
                    while (pubQueue.isEmpty()) {
                        try { pubLock.wait() } catch (ie: InterruptedException) { return }
                    }
                }
                if (pubQueue.isNotEmpty()) {
                    val e = pubQueue.removeFirst()
                    if (e.retained && pubRetained[e.topic] === e) pubRetained.remove(e.topic)
                    next = e
                }
            }
            val e = next
            if (e == null) { runCatching { settleInFlight(0) }; continue }
            runCatching { sendQueued(e) }.onFailure { pubFailed.incrementAndGet(); pubProblem("send crashed: ${it.message}") }
        }
    }

    private fun sendQueued(e: PendingPub) {
        var tries = 0
        while (true) {
            val c = mqtt
            if (c == null || !c.isConnected) {
                // As before: a state is re-sent with the next connect burst; an event while offline is lost - counted.
                if (e.retained) pubDroppedState.incrementAndGet()
                else { pubDroppedEvent.incrementAndGet(); pubProblem("no MQTT session - dropped event ${e.topic}") }
                return
            }
            try {
                val window = prefs?.toggle("burst_pipeline") == true
                if (window) settleInFlight(PUB_WINDOW - 1) else settleInFlight(0)
                val tok = c.getTopic(e.topic).publish(MqttMessage(e.payload).also { it.qos = e.qos; it.isRetained = e.retained })
                if (window) { pubInFlight.addLast(InFlight(tok, e.topic, android.os.SystemClock.elapsedRealtime())); return }
                try {
                    tok.waitForCompletion(PUB_WAIT_MS)
                    pubSent.incrementAndGet()
                } catch (t: org.eclipse.paho.client.mqttv3.MqttException) {
                    if (t.reasonCode == org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_CLIENT_TIMEOUT.toInt()) {
                        pubSlow.incrementAndGet(); pubProblem("no ack within ${PUB_WAIT_MS / 1000} s for ${e.topic} (still in flight)")
                    } else throw t
                }
                return
            } catch (ex: org.eclipse.paho.client.mqttv3.MqttException) {
                if (ex.reasonCode == org.eclipse.paho.client.mqttv3.MqttException.REASON_CODE_MAX_INFLIGHT.toInt() && tries++ < 25) {
                    runCatching { Thread.sleep(200L) }; continue
                }
                pubFailed.incrementAndGet()
                pubProblem("publish failed (${ex.reasonCode} ${ex.message}) - ${if (e.retained) "state" else "EVENT"} ${e.topic}")
                return
            }
        }
    }

    // Binary publish for the intercom (raw PCM frames, presence, lock). Never
    // called from the Paho callback thread — only the capture + MQTT threads.
    private fun publishBytes(topic: String, payload: ByteArray, qos: Int, retained: Boolean) {
        runCatching {
            mqtt?.publish(topic, MqttMessage(payload).also { it.qos = qos; it.isRetained = retained })
        }
    }

    // ── Intercom PTT overlays (named floating buttons) ────────────────────────

    // PTT press with 2-way on: show the orb ORANGE for the announce itself — the
    // "channel ready, you're live" cue, in the same visual language as holding the
    // floor during the hands-free reply phase. Without 2-way the old minimal look
    // (red button only) is kept. Never over a live call.
    private fun onPttTalkStarted() {
        if (intercom?.twoWayEnabled != true || inCall) return
        wakeHandler.post {
            if (twoWayOrb == null) twoWayOrb = AnnounceOrbOverlay(this, blue = true, interactive = true)
                .also { it.onTap = { intercom?.closeTwoWayChannel() } }   // tap the Portal to hang up
            twoWayOrb?.show()
            twoWayOrb?.setLive(true)
            twoWayOrb?.setTransmitting(true)   // blue base warms to orange ≈ instantly
        }
    }

    // PTT release: broadcast announces hand the SAME orb to the reply channel that
    // stopTalk() just opened (it cools orange→blue = "listening for replies");
    // direct/peer announces have no reply channel, so their orb goes away.
    private fun onPttTalkStopped(target: String?) {
        val handsOffToReply = intercom?.twoWayEnabled == true &&
            (target.isNullOrEmpty() || target == "all")
        wakeHandler.post {
            twoWayOrb?.setTransmitting(false)
            // Keep the orb if an (earlier) reply channel still owns it.
            if (!handsOffToReply && !twoWayChannelOpen) { twoWayOrb?.hide(); twoWayOrb = null }
        }
    }

    // Show the configured talk buttons only while: the feature is on, this Portal
    // can transmit (not receive-only), AND the dashboard is in front. Otherwise
    // hide them — they don't float over other apps / the home screen.
    private fun reconcileIntercomOverlays() {
        val p = prefs ?: return
        // The wake-handoff cover counts as "dashboard in front": the buttons float above
        // the cover for the whole handoff, so hiding them here would blink them out.
        val show = p.intercomOverlayEnabled && intercom?.canTransmit() == true &&
            (dashboardForeground || wakeCoverView != null)
        if (!show) { hideIntercomOverlays(); return }

        // Seed a default "Talk → Everyone" button only on first-ever use — NOT after the
        // user deliberately deletes them all (else a deleted last button keeps coming back).
        val buttons = p.getIntercomButtons().ifEmpty {
            if (p.intercomButtonsConfigured()) mutableListOf()
            else mutableListOf(IntercomButton("Talk", "all")).also { p.setIntercomButtons(it) }
        }
        // Converge to the current config: rebuild only when it actually changed. Replaces a
        // fragile "already up → return" that left removed buttons on screen as touch traps.
        val sig = buttons.joinToString("|") { "${it.name}/${it.target}/${it.x}/${it.y}" }
        if (sig == shownOverlaySignature && intercomOverlays.size == buttons.size) return
        hideIntercomOverlays()
        shownOverlaySignature = sig
        buttons.forEachIndexed { i, b ->
            IntercomOverlay(
                this, b.name, b.x, b.y, i,
                onDown = {
                    val ok = intercom?.startTalk(b.target) == true
                    if (ok) onPttTalkStarted()
                    ok
                },
                onUp = { intercom?.stopTalk(); onPttTalkStopped(b.target) },
                onMoved = { x, y -> saveIntercomButtonPosition(i, x, y) },
                onMoveMode = { active -> onOverlayMoveMode(active) },
                overDeleteZone = { cx, cy -> hitTestDeleteZone(cx, cy) },
                onDelete = { deleteIntercomButton(i) }
            ).also { intercomOverlays.add(it); it.show() }
        }
    }

    private fun saveIntercomButtonPosition(index: Int, x: Int, y: Int) {
        val p = prefs ?: return
        val list = p.getIntercomButtons()
        if (index in list.indices) {
            list[index] = list[index].copy(x = x, y = y)
            p.setIntercomButtons(list)
            // Keep the signature in sync so a later reconcile doesn't needlessly rebuild.
            shownOverlaySignature = list.joinToString("|") { "${it.name}/${it.target}/${it.x}/${it.y}" }
        }
    }

    // Delete-target geometry (bottom-centre) — shared by the visual target and the hit test.
    private fun deleteZone(): Triple<Int, Int, Int> {
        val dm = resources.displayMetrics
        val r = (44 * dm.density).toInt()
        return Triple(dm.widthPixels / 2, dm.heightPixels - (64 * dm.density).toInt(), r)
    }

    // A talk button entered/left move mode — show the delete target while any is moving.
    private fun onOverlayMoveMode(active: Boolean) {
        movingCount = (movingCount + if (active) 1 else -1).coerceAtLeast(0)
        if (movingCount > 0) {
            if (deleteTarget == null) {
                val (cx, cy, r) = deleteZone()
                deleteTarget = DeleteTargetOverlay(this, cx, cy, r * 2).also { it.show() }
            }
        } else {
            deleteTarget?.hide(); deleteTarget = null
        }
    }

    // True if a dragged button's centre is over the delete target; highlights it too.
    private fun hitTestDeleteZone(cx: Int, cy: Int): Boolean {
        val (zx, zy, r) = deleteZone()
        val dx = (cx - zx).toDouble(); val dy = (cy - zy).toDouble()
        val hit = dx * dx + dy * dy <= (r * 1.5) * (r * 1.5)   // generous drop radius
        deleteTarget?.setActive(hit)
        return hit
    }

    private fun deleteIntercomButton(index: Int) {
        val p = prefs ?: return
        val list = p.getIntercomButtons()
        if (index in list.indices) { list.removeAt(index); p.setIntercomButtons(list) }
        hideIntercomOverlays()          // clears move state + delete target
        reconcileIntercomOverlays()     // rebuild from the trimmed config
    }

    private fun hideIntercomOverlays() {
        intercomOverlays.forEach { it.hide() }
        intercomOverlays.clear()
        movingCount = 0
        deleteTarget?.hide(); deleteTarget = null
        shownOverlaySignature = null
    }

    private fun retained(payload: String) =
        MqttMessage(payload.toByteArray()).also { it.qos = 1; it.isRetained = true }

    private fun emptyRetained() =
        MqttMessage(ByteArray(0)).also { it.qos = 1; it.isRetained = true }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL, "Portal HA Bridge", NotificationManager.IMPORTANCE_LOW)
        ch.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun notification(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle("Portal HA Bridge")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) =
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))

    private fun sleep(ms: Long) =
        try { Thread.sleep(ms) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
}
