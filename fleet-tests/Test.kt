// The picker's rules (WatchPick) and the members / start message (WatchTogether), Android taken off by run.py.
import org.json.JSONObject
import kotlin.system.exitProcess

object Log { fun i(a: String, b: String) = 0; fun w(a: String, b: String) = 0 }
object SyncClock { val lastDelayMs = 2L; val server = ""; fun now(): Long? = 1L; fun start(h: String) {}; fun stop() {}; fun status() = "" }
object TvAppActivity { fun isVideoId(s: String) = s.length == 11; fun watchCue(v: String, p: Double) {}; fun watchPlayAt(at: Long, p: Double, c: Int) {}; fun watchPauseAt(at: Long) {}; fun watchStop() {} }

class Bridge(override val slug: String) : WatchTogether.Host {
    val sent = ArrayList<JSONObject>(); val said = ArrayList<JSONObject>()
    override val calibrationMs = 0
    override fun publishFleet(json: String) { sent += JSONObject(json) }
    override fun publishMember(slug: String, json: String) { said += JSONObject(json) }
    override fun publishState(state: String, attrs: JSONObject) {}
    override fun openYouTube() {}
    override fun closeYouTube(why: String) {}
    val w = WatchTogether(this)
    fun member(s: String, json: String) = w.onMember(WatchTogether.MEMBERS_PREFIX + s, json)
}
var bad = 0
fun same(a: Any?, b: Any?) { if (a != b) throw AssertionError("expected $b, got $a") }
fun test(name: String, f: () -> Unit) = try { f(); println("ok   rules: $name") } catch (e: Throwable) { bad++; println("FAIL rules: $name - ${e.message}") }
const val BAR = "portal_plus_bar"; const val DIN = "portal_dining_room"; const val GH = "portal_tv_great_hall"; const val RTV = "rolling_tv"

fun main(args: Array<String>) {
    test("members: the Rolling TV only while announced, our names for the two TVs, nothing else gets in") {
        val b = Bridge(DIN); same(b.w.members(), listOf(DIN to "Dining Room"))
        b.member(GH, """{"slug":"$GH","name":"Great Hall"}"""); b.member(BAR, """{"name":"Bar"}"""); b.member("fridge", """{"name":"x"}"""); b.member("rolling_tv_2", "{}")
        same(b.w.members().map { it.second }, listOf("Bar", "Dining Room", "Great Hall TV"))
        b.member(RTV, """{"slug":"rolling_tv","name":"TV"}"""); same(b.w.members().last(), RTV to "Rolling TV"); b.member(RTV, ""); same(b.w.members().any { it.first == RTV }, false)
        val g = Bridge(GH); g.w.announce(); same(g.said[0].getString("name"), "Great Hall TV")
    }
    test("sound delay: one default per model, a set value wins (0 too), 'default' forgets it, nonsense changes nothing") {
        val d = SendspinDelay
        same(listOf("aloha", "Aloha", "crown", "omni", "ripley", "cipher", "atlas", "").map { d.modelDefault(it) }, listOf(-28, -28, 10, 0, 0, 0, 0, 0))
        same(d.effective(null, "aloha"), -28); same(d.effective(-28, "aloha"), -28); same(d.effective(0, "aloha"), 0); same(d.effective(10, "crown"), d.effective(null, "crown"))
        same(d.after(null, "-15"), -15); same(d.after(-15, " default "), null); same(d.after(null, "default"), null); same(d.after(5, "0"), 0)
        same(listOf("", "status", "2000", "-501", "1.5").map { d.after(7, it) }, List(5) { 7 }); same(d.after(null, "9999"), null)
        same(d.line(null, "aloha").startsWith("sendspin_delay_ms=-28 (default;"), true); same(d.line(0, "aloha").startsWith("sendspin_delay_ms=0 (set; model default -28;"), true)
    }
    steerTests()
    val all = listOf(BAR, DIN, GH, RTV)
    test("picker: both TVs off, All never touches them, their own tap does") {
        val p = WatchPick(all, DIN, false); same(p.picked(), listOf(DIN)); same(p.isOn("*"), false)
        p.toggle("*"); same(p.picked(), listOf(BAR, DIN)); same(p.isOn("*"), true)
        p.toggle(GH); same(p.picked(), listOf(BAR, DIN, GH)); same(p.isOn("*"), true)
        p.toggle("*"); same(p.picked(), listOf(GH)); same(p.isOn("*"), false)
        p.toggle(BAR); p.toggle(DIN); same(p.isOn("*"), true); p.toggle(GH); same(p.picked(), listOf(BAR, DIN)); p.toggle(BAR); same(p.isOn("*"), false)
        same(WatchPick(listOf(GH, RTV), "x", false).isOn("*"), false)
    }
    test("close picker: everyone in the session, the TVs too") {
        val p = WatchPick(listOf(DIN, RTV), DIN, true); same(p.picked(), listOf(DIN, RTV)); same(p.isOn("*"), true); p.toggle(RTV); same(p.isOn("*"), false); p.toggle("*"); same(p.picked(), listOf(DIN, RTV))
    }
    test("start message: tvs always there") {
        val b = Bridge(DIN); b.w.startRequest("abcdefghijk", listOf(BAR, DIN)); same(b.sent[0].getJSONArray("tvs").length(), 0); same(b.sent[0].getJSONArray("portals").toList(), listOf(DIN, BAR))
        b.w.startRequest("abcdefghijk", all); same(b.sent[1].getJSONArray("tvs").toList(), listOf(GH, RTV)); same(b.sent[1].getJSONArray("portals").toList(), listOf(DIN, BAR, GH, RTV))
    }
    test("a session with the Rolling TV: it may leave, the rest play on") {
        val b = Bridge(DIN); b.w.handle("""{"cmd":"load","session":"s1","portals":["$DIN","$RTV"],"leader":"$DIN","video":"abcdefghijk","guest":true}""")
        same(b.w.sessionMembers().map { it.second }, listOf("Dining Room", "Rolling TV")); b.w.handle("""{"cmd":"leave","session":"s1","portals":["$RTV"]}"""); same(b.w.sessionMembers().size, 1); same(b.w.active, true)
    }
    bad += flacCases(args[0])
    exitProcess(if (bad > 0) 1 else 0)
}
