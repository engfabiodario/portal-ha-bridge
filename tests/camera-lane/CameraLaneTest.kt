// Offline test of CameraLane.kt on a plain JVM (no Android, no Gradle): tests/camera-lane/run.sh
import com.aeonos.portalha.OpenGuard
import com.aeonos.portalha.StuckWatch
import com.aeonos.portalha.StuckWatch.Step
import com.aeonos.portalha.WatchedExecutor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

var failed = 0
fun check(what: String, ok: Boolean) { println((if (ok) "ok    " else "FAIL  ") + what); if (!ok) failed++ }
fun ms(f: () -> Unit): Long { val t = System.nanoTime(); f(); return (System.nanoTime() - t) / 1_000_000 }
val clock = { System.nanoTime() / 1_000_000 + 1 }

fun main() {
    // A camera task that hangs does not hold up a command, and says what it hangs on.
    val warned = ArrayList<String>()
    val cam = WatchedExecutor("cam", clock) { warned.add(it) }
    val cmd = WatchedExecutor("cmd", clock) { warned.add(it) }
    val hang = CountDownLatch(1); val started = CountDownLatch(1)
    cam.submit("restore") { started.countDown(); hang.await() }
    started.await()
    val answered = CountDownLatch(1)
    check("a command runs while the camera hangs", ms { cmd.submit { answered.countDown() }; answered.await(2, TimeUnit.SECONDS) } < 500 && answered.count == 0L)
    Thread.sleep(30)
    check("the camera thread says what it is in", cam.busyMs() > 0 && cam.busyLabel == "restore" && cam.busyLine("camera").startsWith("camera busy 0s on 'restore'"))
    val runs = AtomicInteger(); val last = CountDownLatch(1)
    repeat(5) { cam.submit("self-heal", once = true) { runs.incrementAndGet() } }
    check("a waiting restart is known", cam.isWaiting("self-heal") && !cam.isWaiting("restore"))
    cam.submit("last") { last.countDown() }
    hang.countDown(); last.await(2, TimeUnit.SECONDS)
    check("5 restarts asked during the hang = 1 after it", runs.get() == 1)
    val again = CountDownLatch(1)
    cam.submit("self-heal", once = true) { again.countDown() }
    check("and the next one runs again", again.await(2, TimeUnit.SECONDS))
    val thrown = CountDownLatch(1)
    cam.submit("boom") { throw IllegalStateException("x") }
    cam.submit("after") { thrown.countDown() }
    check("a task that throws does not end the thread", thrown.await(2, TimeUnit.SECONDS)); Thread.sleep(30)
    check("idle again", cam.busyMs() == 0L && cam.busyLine("camera") == "camera idle")
    cam.shutdownNow()
    check("after the stop a task is dropped, not thrown", cam.submit("late", once = true) {} == null && warned.any { "late" in it } && !cam.isWaiting("late"))
    check("the stopped thread ends", cam.awaitTermination(1000))

    // The library's open: waits on a lock without a limit; the answer comes, never comes, or comes at the last moment.
    var lock = Semaphore(0); var freed = 0
    val t = ms { check("answer in time", OpenGuard(2000) { freed++; lock.release() }.run { lock.release(); lock.acquireUninterruptibly() }) }
    check("... at once and nothing freed", t < 500 && freed == 0)
    lock = Semaphore(0); freed = 0
    val t2 = ms { check("no answer = timed out", !OpenGuard(200) { freed++; lock.release() }.run { lock.acquireUninterruptibly() }) }
    check("... after the deadline, freed once", t2 in 150..1500 && freed == 1)
    var both = 0
    repeat(300) {                                          // answer and deadline at the same moment: exactly one of the two
        val l = Semaphore(0); val f = AtomicInteger()
        val ok = OpenGuard(3) { f.incrementAndGet(); l.release() }.run { Thread.sleep(3); l.release(); l.acquireUninterruptibly() }
        Thread.sleep(1)
        if (ok == (f.get() == 1) || f.get() > 1) both++
    }
    check("answer and deadline together: always one winner", both == 0)
    var threw = false
    runCatching { OpenGuard(200) {}.run { throw IllegalStateException("x") } }.onFailure { threw = true }
    check("an error of the call comes through", threw)

    // The 15 s look at a thread.
    val w = StuckWatch(logMs = 60_000, dumpMs = 90_000, restartMs = 180_000)
    val seen = (0..16).map { w.step(1_000, 1_000 + it * 15_000L) }
    check("60 s = one line, 90 s = one dump, from 180 s a restart try a minute", seen.withIndex().filter { it.value != Step.NONE }.map { it.index to it.value } ==
        listOf(5 to Step.LOG, 7 to Step.DUMP, 13 to Step.RESTART))
    check("... again a minute later", w.step(1_000, 1_000 + 17 * 15_000L) == Step.RESTART && w.stuck)
    check("free when the next task runs", w.step(500_000, 500_100) == Step.FREE && !w.stuck && w.step(500_000, 500_200) == Step.NONE)
    check("idle = nothing", w.step(0, 900_000) == Step.NONE)
    val w2 = StuckWatch(60_000, 90_000)
    val s2 = (0..40).map { w2.step(7, 7 + it * 15_000L) }
    check("the command thread never asks for a restart", Step.RESTART !in s2 && Step.DUMP in s2)
    println(if (failed == 0) "all passed" else "$failed FAILED"); kotlin.system.exitProcess(if (failed == 0) 0 else 1)
}
