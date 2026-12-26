"""FLAC packets as Music Assistant makes them (FFmpeg through PyAV) and a few it never sends, for FlacFrames: flac_cases.py <out file>.
int count, then per case: name, header, bits, channels, packets (length, bytes, length of its PCM, CRC32 of its PCM)."""
import struct, sys, zlib
import av, numpy as np

rng = np.random.default_rng(7)
def signal(kind, n, rate, full):
    t = np.arange(n) / rate
    if kind == "music": x = .4 * np.sin(2 * np.pi * 220 * t) + .3 * np.sin(2 * np.pi * 1337 * t) * np.sin(2 * np.pi * .7 * t) + rng.normal(0, .02, n)
    elif kind == "noise": x = rng.uniform(-1, 1, n)
    elif kind == "silence": x = np.zeros(n)
    elif kind == "loud": x = np.sign(np.sin(2 * np.pi * 97 * t))
    elif kind == "steps": x = np.round(np.sin(2 * np.pi * 50 * t) * 20) / 20           # low bits empty = 'wasted bits'
    elif kind == "clicks": x = (rng.random(n) < .001) * rng.uniform(-1, 1, n)
    return np.clip(np.round(x * full), -full - 1, full)

def case(kind, rate, bits, ch, level, blocks=12, size=None):
    e = av.AudioCodecContext.create("flac", "w"); e.sample_rate = rate; e.layout = "stereo" if ch == 2 else "mono"; e.format = "s16" if bits == 16 else "s32"
    e.options = {"compression_level": str(level)}; e.open(); N = e.frame_size; full = 2 ** (bits - 1) - 1
    a = signal(kind, N * blocks, rate, full); b = np.roll(a, 11) * .7 if kind != "loud" else -a
    st = np.stack([a, np.round(b)][:ch], 1).astype(np.int64)
    if kind == "steps": st = st // 64 * 64
    raw = (st << (32 - bits)).astype("<i4") if bits != 16 else st.astype("<i2"); want = (st >> (bits - 16)).astype("<i2")
    hdr = bytes(e.extradata); hdr = b"fLaC\x80" + len(hdr).to_bytes(3, "big") + hdr; out = []; frames = []
    cut = [N] * blocks
    if size: cut[-1] = size                                      # a short last block
    p = 0
    for n in cut:
        f = av.AudioFrame(format=e.format.name, layout=e.layout.name, samples=n); f.sample_rate = rate; f.planes[0].update(raw[p:p + n].tobytes().ljust(f.planes[0].buffer_size, b"\0"))
        frames += [bytes(x) for x in e.encode(f)]; out.append(want[p:p + n].tobytes()); p += n
    frames += [bytes(x) for x in e.encode(None) if bytes(x)] if size else []
    frames = frames[:blocks]                                     # the end adds a packet without samples
    assert len(frames) == len(out), (kind, len(frames))
    return f"{kind} {rate} Hz {bits} bit {ch} ch level {level}" + (f" last {size}" if size else ""), hdr, bits, ch, list(zip(frames, out))

cases = [case(k, r, 16, 2, 5) for r in (44100, 48000) for k in ("music", "noise", "silence", "loud", "steps", "clicks")]
cases += [case("music", 44100, 16, 2, lv) for lv in (0, 1, 2, 8, 12)] + [case("music", 44100, 16, 1, 5), case("music", 48000, 24, 2, 5), case("noise", 48000, 24, 2, 5), case("music", 96000, 24, 2, 8)]
cases += [case("music", 44100, 16, 2, 5, size=n) for n in (4608 // 3, 17, 1)]
with open(sys.argv[1], "wb") as f:
    B = lambda b: struct.pack(">I", len(b)) + b
    f.write(struct.pack(">I", len(cases)))
    for name, hdr, bits, ch, pk in cases:
        f.write(B(name.encode()) + B(hdr) + struct.pack(">III", bits, ch, len(pk)) + b"".join(B(p) + struct.pack(">II", len(w), zlib.crc32(w)) for p, w in pk))
print(len(cases), "FLAC cases,", sum(len(c[4]) for c in cases), "packets")
