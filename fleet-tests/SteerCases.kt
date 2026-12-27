// SendspinSteer against the rooms' own log lines of 2026-12-27 (starts s1..s5, dropouts a3 / a4): the old rule must give the logged numbers, the new one the wanted ones.
import kotlin.math.abs

/** the rule as it was: 1-3 frames per CHUNK */
private class OldSteer { var smooth = 0.0; var first = true
    fun next(err: Double): Int { smooth = if (first) err else smooth * .8 + err * .2; first = false
        return if (abs(smooth) > 1500) ((abs(smooth) / 5000).toInt() + 1).coerceAtMost(3) * (if (smooth > 0) -1 else 1) else 0 } }

/** One room: how far off it really is, what its (noisy) readings say. frames per chunk: FLAC 4608 = 104 ms, PCM 1102 = 25 ms */
class SteerRoom(startMs: Double, val chunk: Long = 4608, val noiseMs: Double = 0.3, seed: Int = 1, val driftPpm: Double = 0.0) {
    val rnd = kotlin.random.Random(seed); var off = startMs * 1000; var t = 0.0; var cuts = 0; var fastest = 0.0; var flips = 0
    val s = SendspinSteer(44100).also { it.next(0, chunk, true); it.reset(); }
    private val old = OldSteer()
    var extra: (Double) -> Double = { 0.0 }        // ms wrong in the reading at a time
    fun read() = off + (rnd.nextDouble() * 2 - 1) * noiseMs * 1000 + extra(t) * 1000
    private fun move(frames: Int) { off += frames * 1e6 / 44100 + chunk / 44100.0 * driftPpm; fastest = maxOf(fastest, abs(frames) / chunk.toDouble()); t += chunk / 44100.0 }
    fun oldRun(sec: Double): Double { val e = t + sec; while (t < e) move(old.next(read())); return off / 1000 }
    fun run(sec: Double): Double { val e = t + sec
        while (t < e) { val m = s.next(read().toLong(), chunk, true)
            when (m.kind) { SendspinSteer.Kind.PLAY -> move(m.frames); SendspinSteer.Kind.PAD -> { off += m.us; cuts++ }; SendspinSteer.Kind.CUT -> { off -= m.us; cuts++ } } }
        return off / 1000 }
    /** s until it is within [ms] and stays there for the next 20 s */
    fun until(ms: Double, limit: Double = 60.0): Double { val b = t; var ok = -1.0
        while (t < b + limit) { run(chunk / 44100.0); if (abs(off) <= ms * 1000) { if (ok < 0) ok = t } else ok = -1.0; if (ok >= 0 && t > ok + 20) break }
        return if (ok < 0) 999.0 else ok - b }
}

private fun near(a: Double, b: Double, by: Double, what: String) { if (abs(a - b) > by) throw AssertionError("$what: expected $b, got ${"%.2f".format(a)}") }
private fun less(a: Double, b: Double, what: String) { if (a > b) throw AssertionError("$what: ${"%.2f".format(a)} is more than $b") }

/** Music Assistant moves its timetable by [jump] ms two seconds after the start (receiver log "is A ms ahead: asks for / is B ms ahead now"): what is left once the hole is filled */
private fun oldRest(jump: Double): Double { var left = jump; while (left > 25) left -= minOf(left, 400.0); return -left }

fun steerTests() {
    test("steer: the hole of every start (Music Assistant's timetable jumps by B - A): the whole of it is filled, the old rule left the rest above 400 ms") {
        for ((name, jump) in listOf("s1" to 418.0, "s2" to 269.0, "s3" to 281.0, "s4" to 353.0, "s5" to 444.0, "longest" to 1210.0)) {
            // s1: the log says 428, read to about a packet; 418 = the one fill of 400 + the 18 ms both rooms logged
            val r = SteerRoom(0.0); r.run(2.0); r.off -= jump * 1000; r.run(1.0)
            println("     $name jump $jump ms: left after the fill: old rule ${"%.1f".format(oldRest(jump))} ms, new ${"%.1f".format(r.off / 1000)} ms, ${r.cuts} pieces, quick runs ${r.s.quickRuns}")
            less(abs(r.off / 1000), 1.0, name); same(r.s.quickRuns, 0); same(r.cuts, (jump / 400).toInt() + 1) } }
    test("steer: the OLD rule gives the logged numbers (s1 Downstairs, Living, a3 Kitchen) - so the model of a room is right") {
        for ((name, log) in listOf("s1 Downstairs" to listOf(-18.0, -11.3, -6.4, -3.4), "s1 Living" to listOf(-18.1, -11.5, -6.4, -3.3), "a3 Kitchen" to listOf(19.0, 12.8, 7.3, 3.7, 1.6))) {
            val r = SteerRoom(log[0]); val got = log.drop(1).map { r.oldRun(10.0) }
            println("     $name old rule, every 10 s: log ${log.drop(1)}  model ${got.map { "%.1f".format(it) }}"); got.zip(log.drop(1)).forEach { (g, l) -> near(g, l, 0.7, name) } } }
    test("steer: the same starts with the new rule: within 5 ms in 3.5 s, within 1.6 ms in 5.6 s, once, no cut, 0.5 % at most, never past the goal") {
        for ((name, ms) in listOf("s1 Kitchen" to -7.2, "s1 Downstairs" to -18.0, "s1 Living" to -18.1, "a3 Kitchen" to 19.0, "a4 Kitchen" to -16.0, "worst" to 24.0, "worst" to -24.0)) for (seed in 1..20) {
            val a = SteerRoom(ms, seed = seed); val five = a.until(5.0); val b = SteerRoom(ms, seed = seed); val two = b.until(1.6)
            if (seed == 1) println("     $name $ms ms: within 5 ms after ${"%.1f".format(five)} s, within 1.6 ms after ${"%.1f".format(two)} s, old rule after 10 s still ${"%.1f".format(SteerRoom(ms).oldRun(10.0))} ms")
            less(five, if (abs(ms) > 20) 4.7 else 3.5, "$name 5 ms"); less(two, 5.6, "$name 1.6 ms"); same(a.s.quickRuns, 1); same(a.cuts, 0); less(a.fastest, 0.005, "speed") } }
    test("steer: s2..s5 (0.0 to 0.3 ms at the first line): nothing is touched for 60 s") {
        for (ms in listOf(0.0, 0.1, 0.2, -0.3)) for (seed in 1..10) { val r = SteerRoom(ms, seed = seed); near(r.run(60.0), ms, 0.01, "moved"); same(r.s.quickRuns, 0) } }
    test("steer: every wanted distance -24..24 ms, FLAC and PCM chunks, noise up to 0.9 ms: right place, never over it by more than 1.6 ms") {
        for (chunk in listOf(4608L, 1102L)) for (noise in listOf(0.0, 0.5, 0.9)) for (ms in -24..24) { val r = SteerRoom(ms.toDouble(), chunk, noise, ms + 100)
            var over = 0.0; repeat(300) { r.run(0.1); if (ms != 0) over = maxOf(over, -r.off / 1000 * Integer.signum(ms)) }
            less(over, 1.6, "$ms ms, chunk $chunk, noise $noise: past the goal"); less(abs(r.off / 1000), 1.7, "$ms ms, chunk $chunk, noise $noise: rest"); less(r.s.quickRuns.toDouble(), 1.0, "runs"); same(r.cuts, 0) } }
    test("steer: readings that are wrong for a moment do not start it (1 wild one of 24 ms; the first second drifting to its place)") {
        val a = SteerRoom(0.0); a.extra = { if (it > 0.9 && it < 1.0) 24.0 else 0.0 }; a.run(30.0); same(a.s.quickRuns, 0); less(abs(a.off / 1000), 1.6, "wild one")
        val b = SteerRoom(0.0); b.extra = { if (it < 1.0) 20 * (1 - it) else 0.0 }; b.run(30.0); same(b.s.quickRuns, 0); less(abs(b.off / 1000), 1.6, "settling") }
    test("steer: later small drift only glides, 0.27 % at most, no quick run (30 ppm for 10 min; 12 ms appearing after 2 min)") {
        val a = SteerRoom(0.0, driftPpm = 30.0); a.run(600.0); same(a.s.quickRuns, 0); less(abs(a.off / 1000), 2.0, "drift"); less(a.fastest, 0.0028, "speed")
        val b = SteerRoom(0.0); b.run(120.0); b.off += 12_000; val s = b.until(1.7); println("     12 ms after 2 min: gone in ${"%.1f".format(s)} s by gliding"); same(b.s.quickRuns, 0); less(b.fastest, 0.0028, "speed"); less(s, 10.0, "glide") }
    test("steer: big ones as before: at once at the start, later only after 3 readings in a row; what is left after it goes quickly, once") {
        val a = SteerRoom(-400.0); a.run(1.0); same(a.cuts, 1); less(abs(a.off / 1000), 1.0, "fill")
        val b = SteerRoom(0.0); b.run(30.0); b.off += 200_000; same(b.s.next(b.read().toLong(), 4608, true).kind, SendspinSteer.Kind.PLAY); same(b.s.next(b.read().toLong(), 4608, true).kind, SendspinSteer.Kind.PLAY); same(b.s.next(b.read().toLong(), 4608, true).kind, SendspinSteer.Kind.CUT)
        val c = SteerRoom(0.0); c.run(60.0); c.s.lost(); c.off = -18_000.0; val s = c.until(5.0); less(s, 3.5, "after a dropout"); same(c.s.quickRuns, 1); c.s.lost(); c.off = 18_000.0; less(c.until(5.0), 3.5, "after the next one"); same(c.s.quickRuns, 2) }
}
