// The page engine of "watch together" (TvAppActivity.kt WATCH_JS) against a made-up player, page and clock. Run by run.py.
'use strict';
const fs = require('fs'), path = require('path'), vm = require('vm'), assert = require('assert');
const kt = fs.readFileSync(path.join(__dirname, '../app/src/main/java/com/aeonos/portalha/TvAppActivity.kt'), 'utf8');
const SRC = kt.match(/WATCH_JS = """([\s\S]*?)"""/)[1];
let T = 1_000_000, ids = 0; const queue = [];
const run = (ms) => { const end = T + ms; for (;;) { queue.sort((a, b) => a.at - b.at); const q = queue[0]; if (!q || q.at > end) break; queue.shift(); T = Math.max(T, q.at); q.f(); } T = end; };

/** gate = texts of a sign-in page, tiles = texts of the account picker, focus = the tile the remote is on */
function screen(gate, tiles, focus) {
  const lag = 700, reports = [], taps = [], keys = [], place = [];
  const v = { t: 0, at: T, from: 0, r: 1, paused: true, ended: false, seeking: false, readyState: 4,
    get currentTime() { return this.paused || T < this.from ? this.t : this.t + (T - Math.max(this.at, this.from)) / 1000 * this.r; }, mark() { this.t = this.currentTime; this.at = T; },
    get playbackRate() { return this.r; }, set playbackRate(x) { this.mark(); this.r = x; } };
  const p = { playVideo() { if (v.paused) { v.mark(); v.paused = false; v.from = T + lag; } }, pauseVideo() { v.mark(); v.paused = true; }, seekTo(x) { v.mark(); v.t = x; if (!v.paused) v.from = T + 300; } };
  const s = { v, gate, tiles, focus, reports, taps, keys };
  const el = (text) => { if (!place.includes(text)) place.push(text); return { children: [], textContent: text, getBoundingClientRect: () => ({ width: 100, height: 20, left: 0, top: place.indexOf(text) * 100 }), closest: () => null }; };
  s.hit = () => taps.map((y) => place[Math.floor(y / 100)]); s.states = () => reports.map((r) => r.state).filter((x, i, a) => x !== a[i - 1]);
  const picker = () => ({ ...el(''), querySelector: () => (s.focus ? { contains: (e) => e.textContent === s.focus } : null), querySelectorAll: () => s.tiles.map(el) });
  const document = { querySelector: (q) => (q === 'video' ? v : q === '.html5-video-player' ? p : q === 'ytlr-account-selector' && s.tiles ? picker() : null),
    querySelectorAll: () => (s.gate || s.tiles || []).map(el), body: { get innerText() { return (s.gate || []).join('\n'); } } };
  const win = { innerWidth: 1280 }, D = class extends Date { static now() { return Math.round(T); } };
  vm.runInContext(SRC.replace('while(Date.now()<until){}', ''), vm.createContext({ window: win, document, location: { hash: '' }, localStorage: { getItem: () => null, setItem() { } }, Date: D, Math, JSON, Array,
    PortalWatch: { report: (j) => reports.push(JSON.parse(j)), tap: (x, y) => taps.push(y), key: (k) => keys.push(k) },
    setTimeout: (f, ms) => { const id = ++ids; queue.push({ at: T + Math.max(0, ms), f, id }); return id; }, clearTimeout: (id) => { const k = queue.findIndex((q) => q.id === id); if (k >= 0) queue.splice(k, 1); } }));
  s.W = win.__phaW; return s;
}
const off = (s, at) => Math.abs(s.v.currentTime - (T - at) / 1000) * 1000;
const tests = {
  'signed in: starts at the agreed time, in step'() { const s = screen(); s.W.cue('abcdefghijk', 0); run(4000); assert.strictEqual(s.states().at(-1), 'ready'); const at = T + 3000; s.W.playAt(at, 0, 0); run(20000); assert(off(s, at) < 20, 'off by ' + off(s, at)); assert.deepStrictEqual(s.taps, []); },
  'signed out, start page: to the code, never the guest tile, plays after the sign-in'() {
    const s = screen(['Get started', 'Watch as guest']); s.W.cue('abcdefghijk', 0); run(12000); assert.deepStrictEqual(s.states(), ['signin']); assert(s.taps.length && s.hit().every((x) => x === 'Get started'), 'tapped ' + s.hit());
    s.gate = ['Enter the code', 'SRS-MJZ-TVWF', 'yt.be/activate', 'Get started', 'Watch as guest']; const n = s.taps.length, at = T + 3000; s.W.playAt(at, 0, 0); run(60000);
    assert.strictEqual(s.taps.length, n, 'with the code there nothing is tapped'); assert(s.v.paused); s.gate = null; run(15000); assert(off(s, at) < 20, 'off by ' + off(s, at)); },
  'signed out, account picker: the guest tile is not an account, also when the remote is on it'() {
    const s = screen(null, ['Watch as guest', 'Add account', 'Add a kid account'], 'Watch as guest'); s.W.cue('abcdefghijk', 0); run(30000);
    assert.deepStrictEqual(s.states(), ['signin']); assert.deepStrictEqual(s.keys, []); assert(s.taps.length && s.hit().every((x) => x === 'Add account'), 'tapped ' + s.hit()); },
  'signed in, account picker: the account, never the guest tile'() {
    const s = screen(null, ['Watch as guest', 'Fabio', 'Add account'], 'Watch as guest'); s.W.cue('abcdefghijk', 0); run(1000); assert.deepStrictEqual(s.states(), ['profile']); assert.deepStrictEqual(s.hit(), ['Fabio']);
    s.focus = 'Fabio'; run(4000); assert.deepStrictEqual(s.keys, ['ok']); s.tiles = null; run(6000); assert.strictEqual(s.states().at(-1), 'ready'); },
  'the accounts load late: Add account is not tapped meanwhile'() { const s = screen(null, ['Add account']); s.W.cue('abcdefghijk', 0); run(2500); assert.deepStrictEqual(s.taps, []); s.tiles = ['Fabio', 'Add account']; run(1500); assert.deepStrictEqual(s.hit(), ['Fabio']); },
};
let bad = 0;
for (const [name, f] of Object.entries(tests)) { queue.length = 0; try { f(); console.log('ok   page: ' + name); } catch (e) { bad++; console.log('FAIL page: ' + name + ' - ' + e.message); } }
process.exit(bad ? 1 : 0);
