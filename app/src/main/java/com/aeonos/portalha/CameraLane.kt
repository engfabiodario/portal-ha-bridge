package com.aeonos.portalha

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

// fleet (2026-12-22, review b3-01): the pieces that keep a camera that does not answer away from the wall's commands.
// No Android import on purpose: tests/camera-lane/ runs this file on a plain JVM.

/** One single worker thread that knows what it is doing and since when (the command, control and camera threads). */
class WatchedExecutor(private val name: String, private val now: () -> Long, private val warn: (String) -> Unit) {
    @Volatile var thread: Thread? = null
        private set
    @Volatile var busySince = 0L      // [now] when the running task started; 0 = idle
        private set
    @Volatile var busyLabel = ""
        private set
    private val waiting = HashSet<String>()
    private val ex = Executors.newSingleThreadExecutor { r -> Thread(r, name).also { it.isDaemon = true; thread = it } }

    /**
     * [once]: skipped while a task with the same label still WAITS (it reads the settings when it runs, so one is enough).
     * Without it a hung camera collected one restart per self-heal tick / rotation and ran them all when it came back.
     */
    fun submit(label: String = "internal task", once: Boolean = false, task: () -> Unit): Future<*>? {
        if (once) synchronized(waiting) { if (!waiting.add(label)) return null }
        return try {
            ex.submit(Runnable {
                if (once) synchronized(waiting) { waiting.remove(label) }
                busyLabel = label; busySince = now()
                try { task() } finally { busySince = 0L }
            })
        } catch (e: RejectedExecutionException) {
            if (once) synchronized(waiting) { waiting.remove(label) }
            warn("$name: '$label' dropped - the executor is stopped"); null
        }
    }

    fun isWaiting(label: String): Boolean = synchronized(waiting) { label in waiting }
    fun busyMs(): Long = busySince.let { if (it == 0L) 0L else now() - it }
    fun busyLine(short: String): String = busyMs().let { if (it == 0L) "$short idle" else "$short busy ${it / 1000}s on '$busyLabel'" }
    fun shutdownNow() { ex.shutdownNow() }
    fun awaitTermination(ms: Long): Boolean = runCatching { ex.awaitTermination(ms, TimeUnit.MILLISECONDS) }.getOrDefault(false)
}

/** What to do about a thread that is still in the same task. Pure: called every 15 s with the task's start and the time. */
class StuckWatch(private val logMs: Long, private val dumpMs: Long, private val restartMs: Long = Long.MAX_VALUE, private val restartEveryMs: Long = 60_000L) {
    enum class Step { NONE, LOG, DUMP, RESTART, FREE }
    private var logged = 0L
    private var dumped = 0L
    private var restartAt = 0L
    var stuck = false
        private set

    fun step(since: Long, now: Long): Step {
        if (since == 0L || (stuck && since != dumped)) {     // idle, or already in the next task = the stuck one ended
            if (stuck) { stuck = false; restartAt = 0L; return Step.FREE }
            if (since == 0L) return Step.NONE
        }
        val age = now - since
        if (age > dumpMs && dumped != since) { dumped = since; logged = since; stuck = true; return Step.DUMP }
        if (age > restartMs && now - restartAt >= restartEveryMs) { restartAt = now; return Step.RESTART }
        if (age > logMs && logged != since) { logged = since; return Step.LOG }
        return Step.NONE
    }
}

/**
 * Runs a call that waits for an answer that may never come. After [deadlineMs] a helper thread calls [free] once (it
 * releases the lock the call waits on) and [run] returns false: the call timed out, even if it "succeeded" after that.
 */
class OpenGuard(private val deadlineMs: Long, private val free: () -> Unit) {
    fun run(call: () -> Unit): Boolean {
        val state = AtomicInteger(0)              // 0 = open, 1 = answered, 2 = timed out; whoever is first wins
        val done = CountDownLatch(1)
        Thread({
            if (!done.await(deadlineMs, TimeUnit.MILLISECONDS) && state.compareAndSet(0, 2)) free()
        }, "portal-ha-camera-deadline").also { it.isDaemon = true; it.start() }
        try { call() } finally { done.countDown() }
        return state.compareAndSet(0, 1)
    }
}
