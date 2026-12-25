package com.aeonos.portalha

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The YouTube screen: the TV web client (youtube.com/tv) in a WebView. Two ways in:
 *
 *  - CAST (upstream): a phone casts over DIAL; all control happens on the phone.
 *  - STANDALONE (fleet): HA opens it (button "YouTube", navigate "youtube", adb DEBUG_CONFIG
 *    --ez youtube true). youtube.com/tv is remote-driven, so a translucent touch pad (arrows, OK,
 *    back, play/pause, close) sends key events into the WebView. Sign-in is the TV one: the page
 *    shows a code, enter it at youtube.com/activate on a phone (once per Portal); the session lives
 *    in this app's WebView profile (cookies + localStorage on disk, flushed on every pause/exit),
 *    so it survives Bridge restarts and updates (not a reinstall/clear data).
 *
 * The Leanback client gates on user agent, so we present a Tizen smart-TV UA
 * (verified fine on the Portal's Chromium-131 WebView: 1080p MSE, smooth).
 *
 * Camera-safe: this is one of OUR activities (same uid as the camera owner), in the dashboard's own
 * task, so the process stays foreground and Camera 0 keeps streaming under it. Ava keep-alive: the
 * parked sliver is allowed next to this screen (AvaKeepAlive parks over it, the corner cover copies
 * THIS window), so Ava keeps hearing while YouTube shows.
 *
 * Exit paths back to the HA dashboard:
 *  - Close on the pad, HA "YouTube Close", DEBUG_CONFIG --ez youtube false, Show Dashboard,
 *  - an ALERT navigate (doorbell / intruder: a navigate with seconds) - BridgeService closes us first,
 *  - standalone: no touch AND nothing playing for [STANDALONE_IDLE_EXIT_MS]; the screen going off,
 *  - cast: the phone disconnects (loungeStatus remote count 0 with nothing playing), nothing played
 *    for [CAST_IDLE_EXIT_MS], a long-press outside the pad, an explicit DIAL DELETE /run.
 */
class TvAppActivity : Activity() {

    companion object {
        private const val TAG = "PortalHA"
        private const val EXTRA_QUERY = "launch_query"
        private const val EXTRA_STANDALONE = "standalone"
        private const val EXTRA_VIDEO = "video"
        private const val TV_URL = "https://www.youtube.com/tv"
        // A UA youtube.com/tv accepts; without it the page bounces to youtube.com.
        private const val TV_UA =
            "Mozilla/5.0 (SMART-TV; LINUX; Tizen 6.0) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) 76.0.3809.146/6.0 TV Safari/537.36"

        private const val POLL_MS = 5_000L          // playback/exit re-check cadence
        private const val DISCONNECT_GRACE_MS = 10_000L  // remotes==0 + not playing this long → exit
        private const val CAST_IDLE_EXIT_MS = 5 * 60_000L         // cast: nothing played this long → exit
        private const val STANDALONE_IDLE_EXIT_MS = 20 * 60_000L  // standalone: no touch AND nothing played
        // "Playing" = a video was seen playing within this long (three polls, so one slow or
        // missed evaluateJavascript round doesn't flip it).
        private const val PLAYING_FRESH_MS = 3 * POLL_MS
        private const val STATUS_LOG_MS = 60_000L
        private const val COOKIE_FLUSH_MS = 60_000L
        private const val PAD_HIDE_MS = 10_000L
        private const val KEY_REPEAT_DELAY_MS = 400L
        private const val KEY_REPEAT_MS = 140L
        private const val LONG_PRESS_MS = 600L

        // A YouTube video id (what "youtube:<id>" / --es youtubeVideo may carry).
        private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{6,20}$")

        // Live instance so BridgeService can close us (same pattern as BridgeService.instance).
        @Volatile private var instance: TvAppActivity? = null
        // Between onStart and onStop: the screen is up on the display (Android 9: also while a
        // keep-alive park merely pauses it).
        @Volatile private var visibleNow = false

        /** True while the YouTube screen exists (DIAL app state for the phone, HA binary sensor). */
        fun isShowing(): Boolean = instance != null

        /** True while the YouTube screen is visible on the display (keep-alive parks next to it). */
        fun isVisible(): Boolean = instance != null && visibleNow

        /** "standalone" / "cast" / "" (not showing). */
        fun mode(): String = instance?.let { if (it.standalone) "standalone" else "cast" } ?: ""

        /** The video id the page is on ("" = browsing / unknown), from the last poll. */
        fun videoId(): String = instance?.lastVideoId ?: ""

        /**
         * True while the YouTube screen is up and a video is actually playing (or just about to:
         * a fresh launch counts from its launch). The on-device screen-off timer holds off for
         * this - FLAG_KEEP_SCREEN_ON only stops the OS timeout, not ours. A video left paused
         * lets the countdown run again from the last moment it played.
         */
        fun isPlayingVideo(): Boolean {
            val a = instance ?: return false
            return System.currentTimeMillis() - a.lastPlayingMs < PLAYING_FRESH_MS
        }

        /** Bring up the YouTube screen with the DIAL launch params (pairingCode=…). */
        fun launch(ctx: Context, query: String) {
            ctx.startActivity(Intent(ctx, TvAppActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
                .putExtra(EXTRA_QUERY, query))
        }

        /** Open the YouTube screen from HA (no phone): the touch pad drives it. [video] = optional id. */
        fun launchStandalone(ctx: Context, video: String? = null) {
            val v = video?.trim()?.takeIf { VIDEO_ID.matches(it) }
            ctx.startActivity(Intent(ctx, TvAppActivity::class.java)
                // NO_USER_ACTION: the dashboard must not read this start as "the user left for
                // another app" (that would switch the dashboard's auto-return and the keep-alive off).
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
                .putExtra(EXTRA_STANDALONE, true)
                .apply { if (v != null) putExtra(EXTRA_VIDEO, v) })
        }

        fun isVideoId(s: String): Boolean = VIDEO_ID.matches(s.trim())

        /** Close the YouTube screen (HA close, DIAL stop, an alert). Safe from any thread. */
        fun close(reason: String = "dial stop") {
            instance?.let { a -> a.runOnUiThread { a.exitToDashboard(reason) } }
        }

        /** adb / HA test hook: press a pad key ("up", "down", "left", "right", "ok", "back", "playpause"). */
        fun pressKey(name: String): Boolean {
            val a = instance ?: return false
            a.runOnUiThread { a.padKey(name.trim().lowercase()) }
            return true
        }

        /**
         * Fleet (Portal TV "ripley", 2026-10-19): the remote, from ScreenAccessibility's key filter. On Android 9
         * the parked Ava keep-alive window takes the input focus (this screen is merely paused next to it), so
         * the remote's keys never reached the page. While this screen is up: D-pad / OK go into the page
         * (D-pad repeats too), play/pause = the pad's (the whole group in a watch session); Back in a watch
         * session = THIS Portal leaves it (the rest play on) and its dashboard comes back; Back otherwise =
         * the page's own Back (Escape), held = close. [repeat] = KeyEvent.repeatCount. True = taken.
         */
        fun remoteKey(code: Int, repeat: Int): Boolean {
            val a = instance ?: return false
            if (!visibleNow || a.exiting) return false
            BridgeService.noteTouch()
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT ->
                    a.runOnUiThread { a.lastTouchMs = System.currentTimeMillis(); a.sendKey(code) }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                    if (repeat == 0) a.runOnUiThread { a.lastTouchMs = System.currentTimeMillis(); a.sendKey(KeyEvent.KEYCODE_ENTER) }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE ->
                    if (repeat == 0) a.runOnUiThread { a.padKey("playpause") }
                KeyEvent.KEYCODE_BACK -> {
                    val inSession = BridgeService.watchSessionMembers().isNotEmpty()
                    if (repeat == 0) {
                        if (inSession) {
                            Log.i(TAG, "youtube: remote Back in a watch session - this Portal leaves")
                            a.runOnUiThread { a.exitToDashboard("remote Back - left the watch session") }
                        } else a.runOnUiThread { a.lastTouchMs = System.currentTimeMillis(); a.sendKey(KeyEvent.KEYCODE_ESCAPE) }
                    } else if (repeat == 1 && !inSession) a.runOnUiThread { a.exitToDashboard("remote Back held") }
                }
                else -> return false
            }
            return true
        }

        /** Touch mode changed (DEBUG_CONFIG youtubeTouch): applies to the showing screen at once. */
        fun setTouchMode(mode: String) {
            instance?.let { a -> a.runOnUiThread { a.touchMode = mode; a.applyTouchMode() } }
        }

        /**
         * Watch-together engine, injected into youtube.com/tv (see WatchTogether). Runs its own loop so the
         * control timing doesn't depend on evaluateJavascript round trips. Server time = Date.now() + off
         * (off pushed from SyncClock). Reports go to PortalWatch.report(json); a profile picker on a cold
         * start gets the remote's OK (PortalWatch.key) - the focused tile is the last-used profile.
         */
        private const val WATCH_JS = """
(function(){
 if (window.__phaW) return;
 var W = window.__phaW = {off:0, mode:'idle', video:'', pos:0, at:0, calib:0, lead:800, seekLead:0.3,
   lastKey:0, lastRep:0, pauseAt:0, settleAt:0, fix:'', seeks:0, out:0};
 try { var L = JSON.parse(localStorage.getItem('__phaWlearn2')||'{}'); if (L.lead) { W.lead=L.lead; W.leadN=1; } if (L.seekLead!=null) W.seekLead=L.seekLead; } catch(e){}
 function save(){ try{ localStorage.setItem('__phaWlearn2', JSON.stringify({lead:W.lead, seekLead:W.seekLead})); }catch(e){} }
 function now(){ return Date.now() + W.off; }
 function P(){ return document.querySelector('.html5-video-player'); }
 function V(){ return document.querySelector('video'); }
 function vis(e){ if(!e) return false; var r=e.getBoundingClientRect(); return r.width>0 && r.height>0; }
 function byText(t){ var all=document.querySelectorAll('yt-formatted-string,span,div'); for (var i=0;i<all.length;i++){ var e=all[i];
   if (e.children.length===0 && e.textContent.trim()===t && vis(e)) return e; } return null; }
 function tap(e){ var r=e.getBoundingClientRect(); PortalWatch.tap(r.left+r.width/2, r.top+r.height/2, window.innerWidth); }
 var NOT_ACCOUNTS = {'Add account':1, 'Add a kid account':1, 'Add a kids profile':1, 'Watch as guest':1, 'Guest':1, 'Sign in':1};   /* 'Watch as guest' is a tile like an account */
 /* Account / sign-in screens before a video can play. null = none showing; else a state to report. Signed in:
    tap the focused account (else the first) - never 'Add account'. Signed out: 'signin', and the page is led to YouTube's screen
    with the code (yt.be/activate). NEVER as a guest: ads break the sync (Fabio 2026-12-25). Same as the Rolling TV app's watch.js. */
 function code(){ return /\b[A-Z0-9]{3,4}-[A-Z0-9]{3,4}(-[A-Z0-9]{3,4})?\b/.test((document.body&&document.body.innerText)||''); }
 /* 3 s first: the accounts of a signed-in Portal may still be loading beside 'Add account' */
 function signin(e){ if (!W.out) W.out=Date.now(); if (e && !code() && Date.now()-W.out>3000 && Date.now()-W.lastKey>4000) { W.lastKey=Date.now(); tap(e); } return 'signin'; }
 function gate(){
  var sel=document.querySelector('ytlr-account-selector');
  if (vis(sel)) {
   var names=Array.prototype.filter.call(sel.querySelectorAll('ytlr-carousel-account yt-formatted-string'), function(e){ var t=e.textContent.trim(); return t && !NOT_ACCOUNTS[t] && vis(e) && !/^@/.test(t) && !/Premium/.test(t); });
   if (names.length) { var f=sel.querySelector('.zylon-focus'); var foc=null;
     for (var i=0;i<names.length;i++) if (f && f.contains(names[i])) foc=names[i];
     /* the remote's OK on the focused real account (a tap on a tile only focuses it); none focused: tap the first */
     if (Date.now()-W.lastKey>3000) { W.lastKey=Date.now(); if (foc) PortalWatch.key('ok'); else tap(names[0].closest('ytlr-tile-renderer')||names[0]); }
     return 'profile'; }
   var ad=byText('Add account'); return signin(ad && (ad.closest('ytlr-tile-renderer')||ad));
  }
  var gs=byText('Get started'), act=document.body && document.body.innerText.indexOf('yt.be/activate')>=0;
  if (!gs && !act) return null;
  return signin(gs);
 }
 function curId(){ var m=(location.hash||'').match(/[?&]v=([A-Za-z0-9_-]+)/); return m?m[1]:''; }
 function rep(state, extra){ try{ var v=V(); var o={state:state, t: v?Math.round(v.currentTime*1000)/1000:-1, rate: v?v.playbackRate:1, lead:W.lead, seekLead:W.seekLead, seeks:W.seeks};
   for (var k in (extra||{})) o[k]=extra[k]; PortalWatch.report(JSON.stringify(o)); }catch(e){} }
 function tick(){ clearTimeout(W.timer); var d; try { d = step(); } catch(e) { d = 500; } if (d!=null) W.timer=setTimeout(tick, d); }
 W.kick = tick;
 W.cue = function(video,pos){ W.mode='cue'; W.video=video; W.pos=pos; W.at=0; W.pauseAt=0; tick(); };
 W.playAt = function(at,pos,calib){ W.mode='armed'; W.at=at; W.pos=pos; W.calib=calib||0; W.pauseAt=0; tick(); };
 W.pauseAtT = function(at){ W.pauseAt=at; tick(); };
 W.stop = function(){ W.mode='idle'; clearTimeout(W.timer); var v=V(); if(v) v.playbackRate=1; };
 function step(){
  var v=V(), p=P(), n=now();
  if (W.mode==='idle') return null;
  var g=gate(); if (g!=='signin') W.out=0; if (g) { rep(g); return g==='signin' ? 2000 : 500; }
  if (W.mode==='cue' || W.mode==='ready') {
    if (curId()!==W.video) { location.hash='#/watch?v='+W.video; rep('loading'); return 800; }
    if (!v || !p || v.readyState<1) { rep('loading'); return 400; }
    if (!v.paused) p.pauseVideo();
    if (Math.abs(v.currentTime-W.pos)>0.25) { if (!v.seeking) p.seekTo(W.pos,true); rep('loading'); return 500; }
    if (v.readyState>=3 && v.paused) { if (W.mode!=='ready'){ W.mode='ready'; rep('ready'); } return 1000; }
    rep('loading'); return 300;
  }
  if (W.mode==='armed') {
    if (!v || !p) return 200;
    if (curId()!==W.video) { location.hash='#/watch?v='+W.video; return 800; }
    var hold = W.at - W.lead - 300;
    if (n < hold) {
      if (!v.paused) p.pauseVideo();
      if (Math.abs(v.currentTime-W.pos)>0.05 && !v.seeking) p.seekTo(W.pos,true);
      return Math.max(20, Math.min(200, hold-n));
    }
    var wait = W.at - W.lead - n;
    if (wait > 4) return Math.min(wait-2, 50);
    if (wait > 0) { var until=Date.now()+wait; while(Date.now()<until){} }
    p.playVideo(); W.mode='playing'; W.settleAt = n + 2500; W.playCall = n; W.startPos = v.currentTime; W.advWatch = true; rep('playing'); return 50;
  }
  if (W.mode==='paused') return null;
  if (W.mode==='ended') {   // the client autoplays the next video unsynced: keep it paused until the group plays again
    // Only the autoplay right after the end (30 s): a video someone picks by hand later is left alone.
    if (Date.now()-W.endedAt > 30000) return 5000;
    if (v && p && curId()!==W.video && !v.paused) p.pauseVideo();
    return 1000;
  }
  if (W.mode==='playing') {
    if (!v || !p) return 250;
    if (v.ended || curId()!==W.video) { W.mode='ended'; W.endedAt=Date.now(); v.playbackRate=1; rep('ended'); return 500; }
    if (W.pauseAt && n >= W.pauseAt - 2) { p.pauseVideo(); v.playbackRate=1; W.mode='paused'; W.pauseAt=0; rep('paused'); return null; }
    if (W.pauseAt && W.pauseAt - n < 250) return Math.max(1, W.pauseAt - n - 2);
    if (v.paused && !v.seeking && v.readyState>=3) p.playVideo();
    if (W.advWatch && v.currentTime > W.startPos + 0.05) {
      // The leanback player needs ~0.8 s from playVideo() to moving frames (measured on Mudroom): learn
      // this Portal's real start latency from the first advance, back-extrapolated, and start that early next time.
      var lat = (n - (v.currentTime - W.startPos)*1000) - W.playCall;
      if (lat > 0 && lat < 3000) { W.lead = W.leadN ? Math.round(0.6*W.lead + 0.4*lat) : Math.round(lat); W.leadN = 1; save(); }
      W.advWatch = false;
    }
    if (v.readyState < 3 || v.seeking) return 100;
    var target = W.pos + (n - W.at)/1000 + W.calib/1000;
    var err = v.currentTime - target;               // + = this Portal is ahead
    if (n < W.settleAt) return W.advWatch ? 50 : 100;
    if (W.fix) {                                    // learn from the first settled error after a start / seek
      if (W.fix==='seek' && Math.abs(err) < 1.0) { W.seekLead = Math.max(0, Math.min(1.5, W.seekLead - 0.5*err)); save(); }
      W.fix='';
    }
    if (Math.abs(err) > 0.5) { p.seekTo(target + W.seekLead, true); v.playbackRate=1; W.seeks++; W.settleAt = n + 1500; W.fix='seek'; rep('playing',{err:Math.round(err*1000), seek:1}); return 300; }
    var lim = Math.abs(err) > 0.1 ? 0.06 : 0.03;
    var r = Math.abs(err) < 0.010 ? 1 : 1 - Math.max(-lim, Math.min(lim, err/1.5));
    if (Math.abs(v.playbackRate - r) > 0.002) v.playbackRate = r;
    if (Date.now()-W.lastRep > 2000) { W.lastRep=Date.now(); rep('playing',{err:Math.round(err*1000)}); }
    return 250;
  }
  return 500;
 }
})();
"""

        // Watch-together calls arriving before the screen (or its page) is up wait here.
        private val pendingWatch = ArrayList<String>()

        private fun watchJs(call: String) {
            val off = SyncClock.wallOffsetMs() ?: 0L
            val js = "(function(){var W=window.__phaW;if(!W)return 0;W.off=$off;$call;return 1;})()"
            val a = instance
            if (a == null || !a.pageReady) { synchronized(pendingWatch) { pendingWatch.add(js) }; return }
            a.runOnUiThread { a.runWatch(js) }
        }

        fun watchCue(video: String, pos: Double) = watchJs("W.cue('$video',$pos)")
        fun watchPlayAt(at: Long, pos: Double, calibMs: Int) = watchJs("W.playAt($at,$pos,$calibMs)")
        fun watchPauseAt(at: Long) = watchJs("W.pauseAtT($at)")
        fun watchStop() { if (instance != null) watchJs("W.stop()") else synchronized(pendingWatch) { pendingWatch.clear() } }

        /** A video actually seen playing (no launch grace) - HA's 'playing' attribute and the wake-word guard. */
        fun isReallyPlaying(): Boolean = instance?.playingNow == true

        /** One status line (DEBUG_CONFIG --ez youtubeStatus true, and once a minute while showing). */
        fun status(): String = instance?.statusLine() ?: "youtube: status not showing"

        /**
         * The keep-alive's corner cover while this screen is in front: the pixels of OUR window
         * behind the parked sliver (same contract as DashboardActivity.copyRegion).
         */
        fun copyRegion(src: Rect, cb: (android.graphics.Bitmap?) -> Unit) {
            val act = instance
            if (act == null || !visibleNow || src.width() <= 0 || src.height() <= 0) { cb(null); return }
            runCatching {
                val v = act.window.peekDecorView()
                if (v == null || !v.isAttachedToWindow) { cb(null); return }
                // src is in SCREEN px; PixelCopy wants window px (they differ under `wm overscan`).
                val loc = IntArray(2); v.getLocationOnScreen(loc)
                val r = Rect(src).apply { offset(-loc[0], -loc[1]) }
                if (r.left < 0 || r.top < 0 || v.width < r.right || v.height < r.bottom) { cb(null); return }
                val bmp = android.graphics.Bitmap.createBitmap(r.width(), r.height(), android.graphics.Bitmap.Config.ARGB_8888)
                android.view.PixelCopy.request(act.window, r, bmp, { result ->
                    cb(if (result == android.view.PixelCopy.SUCCESS) bmp else null)
                }, Handler(Looper.getMainLooper()))
            }.onFailure { cb(null) }
        }
    }

    private lateinit var webView: WebView
    private lateinit var gestures: GestureDetector
    private val handler = Handler(Looper.getMainLooper())

    // Connected-remote tracking, fed by the lounge bind channel via CastBridge.
    // Starts at 1: in cast mode we exist because a phone just cast to us.
    @Volatile private var remotes = 1
    @Volatile private var lastRemoteSeenMs = 0L   // last time remotes was > 0
    @Volatile private var lastPlayingMs = 0L      // last time a video was actually playing
    @Volatile private var lastTouchMs = 0L        // last touch on this screen (wall clock)
    // Sticky: once HA opened us, a phone that casts and leaves doesn't close the screen.
    @Volatile private var standalone = false
    private var exiting = false

    // Last poll (for the status line, HA attributes and the frame-drop check).
    @Volatile private var lastVideoId = ""
    @Volatile private var lastPoll = ""
    @Volatile private var playingNow = false
    // The TV client finished loading at least once (the watch engine is injected then).
    @Volatile private var pageReady = false
    private var lastStatusLogMs = 0L
    private var lastCookieFlushMs = 0L

    // Touch pad.
    private lateinit var pad: LinearLayout
    private lateinit var padHandle: TextView
    private var padShown = true
    private var gestureOnPad = false
    // How touches on the page drive it (Prefs.youtubeTouch): "touch" / "native" / "pad".
    private var touchMode = "touch"
    // touch mode: the gesture in progress.
    private var tDownX = 0f
    private var tDownY = 0f
    private var tAccX = 0f
    private var tAccY = 0f
    private var tLastX = 0f
    private var tLastY = 0f
    private var tDragging = false
    // Long-press on a tile = the watch-together picker for that video.
    private var tLongFired = false
    private val longPress = Runnable { onLongPress() }
    private var rootLayout: FrameLayout? = null
    private var picker: WatchPicker? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableImmersive()

        webView = WebView(this)
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(webView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        buildPad(root)
        rootLayout = root
        setContentView(root)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            userAgentString = TV_UA
        }
        // The TV sign-in (youtube.com/activate code) is kept in this profile's cookies and
        // localStorage, which WebView keeps on disk; accept them (third-party too: the sign-in
        // hops through accounts.google.com) and flush on every pause and exit.
        runCatching {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        }
        webView.addJavascriptInterface(CastBridge(), "PortalCast")
        webView.addJavascriptInterface(WatchBridge(), "PortalWatch")
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView, request: WebResourceRequest
            ): Boolean = false   // keep everything in the TV client

            // fleet: an unhandled renderer death kills the WHOLE app (camera, MQTT, dashboard) -
            // close the TV screen instead; the dashboard handles its own renderer loss.
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                android.util.Log.w("PortalHA", "youtube: WebView renderer gone (crash=${detail.didCrash()}) - closing the TV screen")
                finish()   // onDestroy tears the WebView down
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                view.evaluateJavascript(loungeShimJs(), null)
            }

            override fun onPageFinished(view: WebView, url: String) {
                view.evaluateJavascript(loungeShimJs(), null)
                view.evaluateJavascript(WATCH_JS, null)
                view.requestFocus()
                pageReady = true
                val queued = synchronized(pendingWatch) { ArrayList(pendingWatch).also { pendingWatch.clear() } }
                queued.forEach { runWatch(it) }
            }
        }

        // Escape hatch (cast mode, upstream): a long-press outside the pad exits to the dashboard.
        gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onLongPress(e: MotionEvent) { if (!standalone && !gestureOnPad) exitToDashboard("long-press") }
        })

        touchMode = runCatching { Prefs(this).youtubeTouch }.getOrDefault("touch")
        applyTouchMode()
        loadFromIntent(intent, fresh = true)
        handler.postDelayed(pollRunnable, POLL_MS)
        BridgeService.youtubeStateChanged()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        loadFromIntent(intent, fresh = false)   // a new cast / open while already showing
    }

    private fun loadFromIntent(intent: Intent?, fresh: Boolean) {
        val now = System.currentTimeMillis()
        val wantsStandalone = intent?.getBooleanExtra(EXTRA_STANDALONE, false) == true
        val video = intent?.getStringExtra(EXTRA_VIDEO).orEmpty()
        lastTouchMs = now; lastPlayingMs = now                     // fresh grace period
        if (wantsStandalone) {
            standalone = true
            applyTouchMode()
            when {
                video.isNotEmpty() -> load("$TV_URL#/watch?v=$video")
                fresh -> load(TV_URL)
                else -> Log.i(TAG, "youtube: open requested - already showing, page kept")
            }
            BridgeService.youtubeStateChanged()
            return
        }
        val query = intent?.getStringExtra(EXTRA_QUERY).orEmpty()
        remotes = 1; lastRemoteSeenMs = now
        load(if (query.isBlank()) TV_URL else "$TV_URL?$query")
        BridgeService.youtubeStateChanged()
    }

    private fun load(url: String) {
        Log.i(TAG, "${if (standalone) "youtube" else "cast"}: loading ${url.substringBefore('?')}${if (url.contains('?')) "?..." else ""}")
        webView.loadUrl(url)
        webView.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        visibleNow = true
    }

    override fun onResume() {
        super.onResume()
        enableImmersive()
        BridgeService.youtubeInFront()     // the keep-alive re-parks Ava next to this screen
    }

    override fun onPause() {
        super.onPause()
        flushCookies()
    }

    override fun onStop() {
        super.onStop()
        visibleNow = false
        if (exiting || isChangingConfigurations) return
        if (!standalone) return
        // Fully hidden (a call, the screen off): YouTube is a foreground-only thing on a wall.
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive ?: true
        if (!interactive) {
            exitToDashboard("screen off")
        } else {
            webView.evaluateJavascript("(function(){var v=document.querySelector('video');if(v&&!v.paused)v.pause();})()", null)
            Log.i(TAG, "youtube: hidden by something else - video paused")
        }
    }

    // ── Exit policy + status ──────────────────────────────────────────────────

    private val pollJs =
        "(function(){var v=document.querySelector('video');var m=(location.hash||'').match(/[?&]v=([A-Za-z0-9_-]+)/);" +
            "var q=v&&v.getVideoPlaybackQuality?v.getVideoPlaybackQuality():null;" +
            "return JSON.stringify({p:(v&&!v.paused&&!v.ended&&v.currentTime>0)?1:0,t:v?Math.round(v.currentTime*10)/10:-1," +
            "d:v&&isFinite(v.duration)?Math.round(v.duration):-1,w:v?v.videoWidth:0,h:v?v.videoHeight:0," +
            "dr:q?q.droppedVideoFrames:-1,tf:q?q.totalVideoFrames:-1,mu:v?(v.muted?1:0):-1,vol:v?Math.round(v.volume*100):-1," +
            "id:m?m[1]:''});})()"

    // fleet (2026-11-21, review b5-11): polls sent with no answer yet. The next poll used to be posted only from inside
    // the JS callback - a page that stopped answering stopped the idle-exit timer and could hold a wall for good.
    private var pollsUnanswered = 0
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            if (pollsUnanswered >= 3) {
                Log.w(TAG, "youtube: page not answering ($pollsUnanswered polls) - back to the dashboard")
                pollsUnanswered = 0
                exitToDashboard("page not answering")
                return
            }
            pollsUnanswered++
            handler.removeCallbacks(this)
            handler.postDelayed(this, POLL_MS)
            webView.evaluateJavascript(pollJs) { result ->
                pollsUnanswered = 0
                val now = System.currentTimeMillis()
                val o = runCatching {
                    val s = org.json.JSONTokener(result ?: "").nextValue() as? String ?: return@runCatching null
                    org.json.JSONObject(s)
                }.getOrNull()
                val playing = o?.optInt("p", 0) == 1
                if (playing) lastPlayingMs = now
                if (o != null) {
                    lastPoll = "t=${o.optDouble("t")}/${o.optInt("d")}s res=${o.optInt("w")}x${o.optInt("h")} " +
                        "dropped=${o.optInt("dr")}/${o.optInt("tf")} muted=${o.optInt("mu")} vol=${o.optInt("vol")}"
                    val id = o.optString("id", "")
                    if (id != lastVideoId || playing != playingNow) {
                        lastVideoId = id; playingNow = playing
                        BridgeService.youtubeStateChanged()
                    }
                }
                if (now - lastStatusLogMs >= STATUS_LOG_MS) { lastStatusLogMs = now; Log.i(TAG, statusLine()) }
                if (now - lastCookieFlushMs >= COOKIE_FLUSH_MS) flushCookies()
                SyncClock.wallOffsetMs()?.let { off ->
                    webView.evaluateJavascript("(function(){var W=window.__phaW;if(W&&W.mode!=='idle'){W.off=$off;}})()", null)
                }
                val remoteGone = !standalone && remotes == 0 &&
                    now - lastRemoteSeenMs > DISCONNECT_GRACE_MS &&
                    now - lastPlayingMs > DISCONNECT_GRACE_MS
                val idle = if (standalone)
                    now - lastPlayingMs > STANDALONE_IDLE_EXIT_MS && now - lastTouchMs > STANDALONE_IDLE_EXIT_MS
                else now - lastPlayingMs > CAST_IDLE_EXIT_MS
                when {
                    remoteGone -> { handler.removeCallbacks(this); exitToDashboard("phone disconnected") }
                    idle -> { handler.removeCallbacks(this); exitToDashboard("idle") }
                    else -> {}   // the next poll is already posted (above)
                }
            }
        }
    }

    private fun statusLine(): String {
        val now = System.currentTimeMillis()
        return "youtube: status mode=${if (standalone) "standalone" else "cast"} visible=$visibleNow " +
            "playing=${isPlayingVideo()} video=${lastVideoId.ifEmpty { "-" }} $lastPoll " +
            "touch=${(now - lastTouchMs) / 1000}s ago played=${(now - lastPlayingMs) / 1000}s ago pad=${if (padShown) "shown" else "hidden"} touchMode=$touchMode"
    }

    private fun flushCookies() {
        lastCookieFlushMs = System.currentTimeMillis()
        runCatching { CookieManager.getInstance().flush() }
    }

    /** All exits land here: bring the HA dashboard back, then finish. */
    private fun exitToDashboard(reason: String) {
        if (exiting) return
        exiting = true
        Log.i(TAG, "${if (standalone) "youtube" else "cast"}: exit ($reason) → dashboard")
        flushCookies()
        runCatching { webView.evaluateJavascript("(function(){var v=document.querySelector('video');if(v)v.pause();})()", null) }
        runCatching {
            startActivity(Intent(this, DashboardActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION))
        }
        finish()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        BridgeService.noteTouch()   // activity for the screen-off timer
        lastTouchMs = System.currentTimeMillis()
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            gestureOnPad = onPad(ev)
            if (padShown) schedulePadHide()
        }
        if (picker?.isShowing == true) return super.dispatchTouchEvent(ev)   // the picker's own chips / buttons
        gestures.onTouchEvent(ev)
        if (gestureOnPad) return super.dispatchTouchEvent(ev)
        if (touchMode == "native") return super.dispatchTouchEvent(ev)
        if (touchMode == "touch") return touchGesture(ev)
        // youtube.com/tv is remote-driven: a touch on the page itself only brings the pad up
        // (a click would switch the Leanback client into its pointer mode).
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && !padShown) showPad()
        return true
    }

    // ── Touch ("touch" mode, default) ─────────────────────────────────────────
    // Measured on Mudroom 2026-10-02: youtube.com/tv takes a TAP natively (tap a tile = it opens, tap a
    // button = it presses), but ignores swipes (no touch scrolling). So a tap goes to the page as it is,
    // and a drag is taken back from the page (ACTION_CANCEL) and turned into D-pad moves along the drag:
    // swipe left = next item to the right, swipe up = the row below - like a phone's carousel.

    private fun touchGesture(ev: MotionEvent): Boolean {
        val step = dp(110).toFloat()      // finger travel per D-pad move
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tDownX = ev.x; tDownY = ev.y; tLastX = ev.x; tLastY = ev.y
                tAccX = 0f; tAccY = 0f; tDragging = false; tLongFired = false
                handler.removeCallbacks(longPress)
                handler.postDelayed(longPress, LONG_PRESS_MS)
                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (tLongFired) return true
                if (!tDragging && Math.hypot((ev.x - tDownX).toDouble(), (ev.y - tDownY).toDouble()) > dp(24)) {
                    handler.removeCallbacks(longPress)
                    tDragging = true
                    val c = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    super.dispatchTouchEvent(c); c.recycle()          // the page never sees it as a tap
                    tLastX = tDownX; tLastY = tDownY
                }
                if (!tDragging) return super.dispatchTouchEvent(ev)
                tAccX += tLastX - ev.x; tAccY += tLastY - ev.y
                tLastX = ev.x; tLastY = ev.y
                // One axis at a time: the dominant one.
                if (Math.abs(tAccX) >= step && Math.abs(tAccX) >= Math.abs(tAccY)) {
                    sendKey(if (tAccX > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
                    tAccX -= Math.signum(tAccX) * step; tAccY = 0f
                    BridgeService.youtubeFrontChanged()
                } else if (Math.abs(tAccY) >= step) {
                    sendKey(if (tAccY > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP)
                    tAccY -= Math.signum(tAccY) * step; tAccX = 0f
                    BridgeService.youtubeFrontChanged()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                if (tLongFired) { tLongFired = false; return true }
                val was = tDragging
                tDragging = false
                if (was) {
                    // A short flick that never reached a full step still moves once.
                    if (ev.actionMasked == MotionEvent.ACTION_UP && Math.abs(tAccX) + Math.abs(tAccY) > dp(40)) {
                        if (Math.abs(tAccX) >= Math.abs(tAccY)) sendKey(if (tAccX > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
                        else sendKey(if (tAccY > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP)
                    }
                    return true
                }
                BridgeService.youtubeFrontChanged()
                return super.dispatchTouchEvent(ev)
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /**
     * Long-press (600 ms, finger still) on the page: the page loses the touch (no click), the tile under the
     * finger gives its video id (the thumbnail URL /vi/<id>/ - the TV client keeps no id attribute; measured
     * 2026-10-03), else the video playing now; then the watch-together picker for it.
     */
    private fun onLongPress() {
        if (tDragging || picker?.isShowing == true) return
        tLongFired = true
        val t = SystemClock.uptimeMillis()
        val c = MotionEvent.obtain(t, t, MotionEvent.ACTION_CANCEL, tDownX, tDownY, 0)
        super.dispatchTouchEvent(c); c.recycle()
        val js = "(function(px,py,w){var k=window.innerWidth/w;var e=document.elementFromPoint(px*k,py*k);" +
            "var t=e&&e.closest?e.closest('ytlr-tile-renderer'):null;var id='',ti='';" +
            "if(t){var m=t.outerHTML.match(new RegExp('/vi(?:_webp)?/([A-Za-z0-9_-]{11})/'));if(m)id=m[1];" +
            "var f=t.querySelectorAll('yt-formatted-string');for(var i=0;i<f.length;i++){var s=f[i].textContent.trim();if(s.length>ti.length&&!/^[0-9:]+$/.test(s))ti=s;}}" +
            "if(!id){var h=(location.hash||'').match(/[?&]v=([A-Za-z0-9_-]{11})/);if(h)id=h[1];}" +
            "return JSON.stringify({id:id,title:ti.slice(0,120)});})(${tDownX},${tDownY},${webView.width})"
        webView.evaluateJavascript(js) { r -> pickerFrom(r) }
    }

    private fun pickerFrom(result: String?) {
        val o = runCatching { org.json.JSONObject(org.json.JSONTokener(result ?: "").nextValue() as String) }.getOrNull()
        val id = o?.optString("id").orEmpty()
        if (!isVideoId(id)) { Log.i(TAG, "youtube: long-press - no video there (and none playing)"); return }
        openPicker(id, o?.optString("title").orEmpty())
    }

    private fun openClosePicker(group: List<Pair<String, String>>) {
        val root = rootLayout ?: return
        picker?.close()
        picker = WatchPicker(this, root, "", "", group, BridgeService.watchSelf(),
            onStart = { picked -> BridgeService.watchCloseRequest(picked) },
            onClose = { picker = null }, closeMode = true).also { it.show() }
    }

    /** The watch-together picker for [video] (also the pad's Together button, for the video playing now). */
    private fun openPicker(video: String, title: String) {
        val root = rootLayout ?: return
        picker?.close()
        Log.i(TAG, "youtube: watch-together picker for $video")
        picker = WatchPicker(this, root, video, title, BridgeService.watchMembers(), BridgeService.watchSelf(),
            onStart = { portals -> BridgeService.watchStartRequest(video, portals) },
            onClose = { picker = null }).also { it.show() }
    }

    /** Pad up front only in "pad" mode; the other modes keep it one tap away (the Remote handle). */
    fun applyTouchMode() {
        if (touchMode == "pad") showPad() else hidePadNow()
    }

    private fun hidePadNow() {
        handler.removeCallbacks(padHide)
        padShown = false
        pad.visibility = View.GONE
        padHandle.visibility = View.VISIBLE
    }

    private fun onPad(ev: MotionEvent): Boolean {
        val r = Rect()
        val v: View = if (padShown) pad else padHandle
        if (v.visibility != View.VISIBLE || !v.getGlobalVisibleRect(r)) return false
        return r.contains(ev.rawX.toInt(), ev.rawY.toInt())
    }

    // ── Touch pad ─────────────────────────────────────────────────────────────

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun padButton(label: String, key: String, sizeDp: Int = 64, repeat: Boolean = false): TextView {
        val b = TextView(this)
        b.text = label
        b.setTextColor(Color.WHITE)
        b.textSize = if (label.length > 2) 15f else 24f
        b.gravity = Gravity.CENTER
        b.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(Color.argb(150, 20, 20, 20))
            setStroke(dp(1), Color.argb(90, 255, 255, 255))
        }
        b.contentDescription = key
        val lp = LinearLayout.LayoutParams(dp(sizeDp), dp(56))
        lp.setMargins(dp(4), dp(4), dp(4), dp(4))
        b.layoutParams = lp
        var repeater: Runnable? = null
        b.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.alpha = 0.6f
                    padKey(key)
                    if (repeat) {
                        val r = object : Runnable {
                            override fun run() { padKey(key); handler.postDelayed(this, KEY_REPEAT_MS) }
                        }
                        repeater = r
                        handler.postDelayed(r, KEY_REPEAT_DELAY_MS)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 1f
                    repeater?.let { handler.removeCallbacks(it) }; repeater = null
                }
            }
            true
        }
        return b
    }

    private fun spacer(): View = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(64), dp(56)).also { it.setMargins(dp(4), dp(4), dp(4), dp(4)) } }

    private fun row(vararg v: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        v.forEach { addView(it) }
    }

    /**
     * Bottom-LEFT, on purpose: the bottom-right corner belongs to the Ava keep-alive's parked
     * sliver and its tap shield (never put a touch target near it).
     */
    private fun buildPad(root: FrameLayout) {
        pad = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.argb(70, 0, 0, 0))
            }
        }
        pad.addView(row(spacer(), padButton("▲", "up", repeat = true), spacer()))
        pad.addView(row(padButton("◀", "left", repeat = true), padButton("OK", "ok"), padButton("▶", "right", repeat = true)))
        pad.addView(row(spacer(), padButton("▼", "down", repeat = true), spacer()))
        pad.addView(row(padButton("Back", "back"), padButton("⏯", "playpause"), padButton("Close", "close")))
        pad.addView(row(padButton("Watch together", "together", sizeDp = 208)))
        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START)
        lp.setMargins(dp(20), dp(20), dp(20), dp(20))
        root.addView(pad, lp)

        padHandle = TextView(this).apply {
            text = "Remote"
            setTextColor(Color.argb(200, 255, 255, 255))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.argb(90, 0, 0, 0))
            }
            visibility = View.GONE
            setOnClickListener { showPad() }
        }
        val hlp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40), Gravity.BOTTOM or Gravity.START)
        hlp.setMargins(dp(20), dp(20), dp(20), dp(20))
        root.addView(padHandle, hlp)
    }

    private val padHide = Runnable {
        // Keep it up while nothing plays (browsing / the sign-in code screen): it's the only way around.
        // (playingNow = a video really seen playing - not the launch grace isPlayingVideo() counts.)
        if (!playingNow && touchMode == "pad") { schedulePadHide(); return@Runnable }
        padShown = false
        pad.visibility = View.GONE
        padHandle.visibility = View.VISIBLE
        BridgeService.youtubeFrontChanged()
    }

    private fun schedulePadHide() {
        handler.removeCallbacks(padHide)
        handler.postDelayed(padHide, PAD_HIDE_MS)
    }

    private fun showPad() {
        padShown = true
        pad.visibility = View.VISIBLE
        padHandle.visibility = View.GONE
        schedulePadHide()
        BridgeService.youtubeFrontChanged()
    }

    /** A pad key: a key event straight into the WebView (no window focus needed), or close. */
    fun padKey(key: String) {
        lastTouchMs = System.currentTimeMillis()
        val code = when (key) {
            "up" -> KeyEvent.KEYCODE_DPAD_UP
            "down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "ok", "enter", "select" -> KeyEvent.KEYCODE_ENTER
            // Leanback reads Escape (27) as Back; KEYCODE_BACK would be eaten by the WebView.
            "back", "escape" -> KeyEvent.KEYCODE_ESCAPE
            "playpause", "play", "pause" -> -1
            "close" -> {
                // In a watch-together session with others: ask which Portals to close (the rest play on).
                val group = BridgeService.watchSessionMembers()
                if (group.size > 1) { openClosePicker(group); return }
                exitToDashboard("closed on the pad"); return
            }
            "together" -> {
                webView.evaluateJavascript("(function(){var h=(location.hash||'').match(/[?&]v=([A-Za-z0-9_-]{11})/);" +
                    "return JSON.stringify({id:h?h[1]:'',title:''});})()") { r -> pickerFrom(r) }
                return
            }
            else -> { Log.w(TAG, "youtube: unknown pad key '$key'"); return }
        }
        if (code == -1) { if (!BridgeService.watchPadToggle()) playPause(); return }
        sendKey(code)
        BridgeService.youtubeFrontChanged()
    }

    private fun sendKey(code: Int) {
        if (!webView.hasFocus()) webView.requestFocus()
        val t = SystemClock.uptimeMillis()
        webView.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        webView.dispatchKeyEvent(KeyEvent(t, t + 40, KeyEvent.ACTION_UP, code, 0))
    }

    /** Media play/pause key first (the client's own handling, its UI follows); the video element itself if that didn't take. */
    private fun playPause() {
        val read = "(function(){var v=document.querySelector('video');return v?(v.paused?'paused':'playing'):'none';})()"
        webView.evaluateJavascript(read) { before ->
            sendKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            handler.postDelayed({
                webView.evaluateJavascript(read) { after ->
                    if (before != null && before == after && !before.contains("none")) {
                        webView.evaluateJavascript(
                            "(function(){var v=document.querySelector('video');if(!v)return;if(v.paused)v.play();else v.pause();})()", null)
                        Log.i(TAG, "youtube: play/pause by the video element (the media key didn't take)")
                    }
                }
            }, 700L)
        }
    }

    /** Run a watch-together call, injecting the engine first if the page was replaced since. */
    private fun runWatch(js: String) {
        webView.evaluateJavascript(WATCH_JS, null)
        webView.evaluateJavascript(js, null)
    }

    // The watch-together engine's reports and its one native need (the remote's OK on a profile picker).
    inner class WatchBridge {
        @JavascriptInterface
        fun report(json: String) { BridgeService.watchReport(json) }

        @JavascriptInterface
        fun key(name: String) { runOnUiThread { padKey(name) } }

        /** A real finger tap at a CSS-pixel point of the page (the TV client ignores script clicks). */
        @JavascriptInterface
        fun tap(cssX: Double, cssY: Double, cssWidth: Double) {
            runOnUiThread {
                if (cssWidth <= 0) return@runOnUiThread
                val k = webView.width / cssWidth
                val x = (cssX * k).toFloat(); val y = (cssY * k).toFloat()
                val t = SystemClock.uptimeMillis()
                val pp = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
                fun ev(a: Int, et: Long) = MotionEvent.obtain(t, et, a, 1, pp,
                    arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }),
                    0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                listOf(ev(MotionEvent.ACTION_DOWN, t), ev(MotionEvent.ACTION_UP, t + 60)).forEach { e ->
                    webView.dispatchTouchEvent(e); e.recycle()
                }
            }
        }
    }

    // Fed by the JS shim below with the number of connected remotes each time
    // the lounge bind channel reports a loungeStatus.
    inner class CastBridge {
        @JavascriptInterface
        fun remotes(n: Int) {
            remotes = n
            if (n > 0) lastRemoteSeenMs = System.currentTimeMillis()
        }
    }

    /**
     * Two jobs, injected before the client boots:
     *
     * 1. NAME: the lounge screen name is what the phone's cast menu shows, but
     *    the web client hardcodes "YouTube on TV" on its bind request (it
     *    ignores the name stored in localStorage — verified on-device).
     *    Rewrite the bind URL's name param to this Portal's device name.
     *
     * 2. DISCONNECT: the bind long-poll's streamed response carries lounge
     *    events; each loungeStatus lists the connected devices. Count the
     *    REMOTE_CONTROL entries in every new chunk and report to PortalCast —
     *    zero remotes = the phone disconnected (there is no DIAL DELETE for it).
     */
    private fun loungeShimJs(): String {
        val name = Prefs(this).deviceName
            .replace("\\", "\\\\").replace("'", "\\'")
        return """
            (function () {
              if (window.__phaShim) return; window.__phaShim = true;
              function fix(u) {
                try {
                  if (typeof u === 'string' && u.indexOf('/api/lounge/') > -1 && /[?&]name=/.test(u)) {
                    return u.replace(/([?&]name=)[^&]*/, '$1' + encodeURIComponent('$name'));
                  }
                } catch (e) {}
                return u;
              }
              function scan(xhr) {
                try {
                  var t = xhr.responseText || '';
                  var chunk = t.substring(xhr.__phaSeen || 0);
                  xhr.__phaSeen = t.length;
                  if (chunk.indexOf('loungeStatus') > -1 && window.PortalCast) {
                    var n = (chunk.match(/REMOTE_CONTROL/g) || []).length;
                    PortalCast.remotes(n);
                  }
                } catch (e) {}
              }
              var xo = XMLHttpRequest.prototype.open;
              XMLHttpRequest.prototype.open = function (m, u) {
                arguments[1] = fix(u);
                if (typeof arguments[1] === 'string' &&
                    arguments[1].indexOf('/api/lounge/bc/bind') > -1) {
                  var xhr = this;
                  xhr.addEventListener('progress', function () { scan(xhr); });
                  xhr.addEventListener('load', function () { scan(xhr); });
                }
                return xo.apply(this, arguments);
              };
              if (window.fetch) {
                var of = window.fetch;
                window.fetch = function (u, o) {
                  if (typeof u === 'string') u = fix(u); return of.call(this, u, o);
                };
              }
            })();
        """.trimIndent()
    }

    @Suppress("DEPRECATION")
    private fun enableImmersive() {
        window.decorView.systemUiVisibility =
            android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
            android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    override fun onDestroy() {
        if (instance === this) { instance = null; visibleNow = false }
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacks(padHide)
        flushCookies()
        BridgeService.castScreenClosed()
        BridgeService.watchScreenClosed()
        BridgeService.youtubeStateChanged()
        webView.destroy()
        super.onDestroy()
    }
}
