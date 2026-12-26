package com.aeonos.portalha

/**
 * fleet (2026-12-25): our own FLAC decoder for the Sendspin player. One packet in, its samples out, at once, nothing kept between two packets -
 * so a block can never come out under another block's time.
 *
 * WHY: the Portals only have Qualcomm's (OMX.qti.audio.decoder.flac; the Portal+ has no other). It keeps 1-3 blocks back and
 * gives them the times of later packets, unevenly (control/set flac_test shows content against time). The player cuts and pads by those times: every
 * room was 0.1-0.3 s late and lost / repeated whole 104 ms blocks, once a second with the Apple TV's sound.
 *
 * Complete for the FLAC subset a server may send (all block sizes, 1-2 channels, stereo modes, fixed / LPC / constant / verbatim, both
 * Rice codings, wasted bits), both checksums tested. Output 16-bit little endian interleaved. No Android in here: tested on the laptop
 * against FFmpeg (fleet-tests/flac_cases.py).
 */
class FlacFrames(header: ByteArray?, private val defBits: Int = 16) {

    class BadFrame(m: String) : Exception(m)

    private var hdrBits = 0
    private var maxBlock = 4608

    private var d = ByteArray(0)
    private var pos = 0
    private var end = 0
    private var cache = 0L
    private var cnt = 0
    private var ch = Array(2) { IntArray(4608) }
    private val coef = IntArray(32)

    /** Of the last frame. */
    var blockSize = 0; private set
    var channels = 0; private set
    /** Samples per channel of the last good packet (what a broken one is replaced with). */
    var lastFrames = 0; private set

    init {
        // "fLaC", then metadata blocks; STREAMINFO is the first
        if (header != null && header.size >= 8 + 18 && header[0] == 'f'.code.toByte() && (header[4].toInt() and 0x7F) == 0) {
            val b = { i: Int -> header[8 + i].toInt() and 0xFF }
            maxBlock = (b(2) shl 8) or b(3)
            hdrBits = (((b(12) and 1) shl 4) or (b(13) ushr 4)) + 1
        }
        if (maxBlock in 1..65535) ch = Array(2) { IntArray(maxBlock) }
    }

    private fun fill(n: Int) {
        while (cnt < n) {
            if (pos >= end) throw BadFrame("packet too short")
            cache = (cache shl 8) or (d[pos++].toLong() and 0xFF)
            cnt += 8
        }
    }

    private fun bits(n: Int): Int {
        if (n == 0) return 0
        fill(n)
        cnt -= n
        return ((cache ushr cnt) and ((1L shl n) - 1)).toInt()
    }

    private fun signed(n: Int): Int = if (n == 0) 0 else (bits(n) shl (32 - n)) shr (32 - n)

    private fun unary(): Int {
        var q = 0
        while (true) {
            if (cnt == 0) { fill(1); while (cnt <= 48 && pos < end) { cache = (cache shl 8) or (d[pos++].toLong() and 0xFF); cnt += 8 } }
            val v = cache and ((1L shl cnt) - 1)
            if (v == 0L) { q += cnt; cnt = 0; continue }
            val z = java.lang.Long.numberOfLeadingZeros(v) - (64 - cnt)
            cnt -= z + 1
            return q + z
        }
    }

    /** Where the next unread byte is (the reader may have taken whole bytes ahead). Only on a byte boundary. */
    private fun bytePos(): Int = pos - cnt / 8

    /** All frames of one packet -> PCM. Throws [BadFrame]; the next packet starts afresh. */
    fun decode(packet: ByteArray): ByteArray {
        d = packet; pos = 0; end = packet.size; cache = 0; cnt = 0
        var out = frame()
        while (end - bytePos() >= 6) out += frame()
        lastFrames = out.size / 2 / channels
        return out
    }

    private fun frame(): ByteArray {
        val start = bytePos()
        if (bits(15) != 0x7FFC) throw BadFrame("no frame start")            // 14 bits sync + 0
        bits(1)                                                             // fixed / variable block size: only the number's meaning
        val bs = bits(4); val sr = bits(4); val ca = bits(4); val ss = bits(3)
        if (bits(1) != 0) throw BadFrame("reserved bit")
        var x = bits(8)                                                     // frame / sample number, UTF-8 like
        if (x and 0x80 != 0) {
            var n = 0; while (x and (0x80 ushr n) != 0) n++
            if (n < 2 || n > 7) throw BadFrame("number")
            repeat(n - 1) { x = bits(8); if (x and 0xC0 != 0x80) throw BadFrame("number") }
        }
        blockSize = when (bs) {
            0 -> throw BadFrame("block size"); 1 -> 192; in 2..5 -> 576 shl (bs - 2); 6 -> bits(8) + 1; 7 -> bits(16) + 1; else -> 256 shl (bs - 8)
        }
        when (sr) { 12 -> bits(8); 13, 14 -> bits(16); 15 -> throw BadFrame("rate") }
        val bps = when (ss) { 0 -> if (hdrBits > 0) hdrBits else defBits; 1 -> 8; 2 -> 12; 4 -> 16; 5 -> 20; 6 -> 24; else -> throw BadFrame("sample size $ss") }
        val h = bytePos()
        if (crc8(start, h) != bits(8)) throw BadFrame("header checksum")
        channels = when { ca <= 1 -> ca + 1; ca in 8..10 -> 2; else -> throw BadFrame("channels $ca") }
        if (ch[0].size < blockSize) ch = Array(2) { IntArray(blockSize) }
        for (c in 0 until channels) subframe(ch[c], bps + if (ca == 8 && c == 1 || ca == 9 && c == 0 || ca == 10 && c == 1) 1 else 0)
        cnt -= cnt % 8                                                      // to the next byte
        val e = bytePos()
        if (crc16(start, e) != bits(16)) throw BadFrame("checksum")

        val a = ch[0]; val b = ch[1]; val n = blockSize
        when (ca) {
            8 -> for (i in 0 until n) b[i] = a[i] - b[i]
            9 -> for (i in 0 until n) a[i] = a[i] + b[i]
            10 -> for (i in 0 until n) { val s = b[i]; val m = (a[i] shl 1) or (s and 1); a[i] = (m + s) shr 1; b[i] = (m - s) shr 1 }
        }
        val out = ByteArray(n * channels * 2)
        var o = 0
        val sh = bps - 16
        for (i in 0 until n) for (c in 0 until channels) {
            val v = if (sh > 0) ch[c][i] shr sh else ch[c][i] shl -sh
            out[o++] = v.toByte(); out[o++] = (v shr 8).toByte()
        }
        return out
    }

    private fun subframe(s: IntArray, bits0: Int) {
        val n = blockSize
        if (bits(1) != 0) throw BadFrame("subframe")
        val type = bits(6)
        val wasted = if (bits(1) != 0) unary() + 1 else 0
        val bps = bits0 - wasted
        if (bps < 1) throw BadFrame("wasted bits")
        when {
            type == 0 -> { val v = signed(bps); java.util.Arrays.fill(s, 0, n, v) }
            type == 1 -> for (i in 0 until n) s[i] = signed(bps)
            type in 8..12 -> {
                val o = type - 8
                if (o > n) throw BadFrame("order")
                for (i in 0 until o) s[i] = signed(bps)
                residual(s, o)
                when (o) {
                    1 -> for (i in 1 until n) s[i] += s[i - 1]
                    2 -> for (i in 2 until n) s[i] += 2 * s[i - 1] - s[i - 2]
                    3 -> for (i in 3 until n) s[i] += 3 * s[i - 1] - 3 * s[i - 2] + s[i - 3]
                    4 -> for (i in 4 until n) s[i] += 4 * s[i - 1] - 6 * s[i - 2] + 4 * s[i - 3] - s[i - 4]
                }
            }
            type >= 32 -> {
                val o = type - 31
                if (o > n) throw BadFrame("order")
                for (i in 0 until o) s[i] = signed(bps)
                val prec = bits(4) + 1
                if (prec == 16) throw BadFrame("precision")
                val shift = signed(5)
                if (shift < 0) throw BadFrame("shift")
                val q = coef
                for (j in 0 until o) q[j] = signed(prec)
                residual(s, o)
                for (i in o until n) {
                    var sum = 0L
                    for (j in 0 until o) sum += q[j].toLong() * s[i - 1 - j]
                    s[i] += (sum shr shift).toInt()
                }
            }
            else -> throw BadFrame("subframe type $type")
        }
        if (wasted > 0) for (i in 0 until n) s[i] = s[i] shl wasted
    }

    private fun residual(s: IntArray, order: Int) {
        val method = bits(2)
        if (method > 1) throw BadFrame("residual coding")
        val pBits = if (method == 0) 4 else 5
        val esc = (1 shl pBits) - 1
        val po = bits(4)
        val len = blockSize ushr po
        if (len shl po != blockSize || len < order) throw BadFrame("partitions")
        var i = order
        for (p in 0 until (1 shl po)) {
            val stop = (p + 1) * len
            val k = bits(pBits)
            if (k == esc) {
                val w = bits(5)
                while (i < stop) s[i++] = signed(w)
            } else while (i < stop) {
                val u = (unary() shl k) or bits(k)
                s[i++] = (u ushr 1) xor -(u and 1)
            }
        }
    }

    private fun crc8(a: Int, b: Int): Int { var c = 0; for (i in a until b) c = CRC8[c xor (d[i].toInt() and 0xFF)]; return c }
    private fun crc16(a: Int, b: Int): Int { var c = 0; for (i in a until b) c = ((c shl 8) and 0xFFFF) xor CRC16[(c ushr 8) xor (d[i].toInt() and 0xFF)]; return c }

    private companion object {
        val CRC8 = IntArray(256) { var c = it; repeat(8) { c = if (c and 0x80 != 0) (c shl 1) xor 0x107 else c shl 1 }; c and 0xFF }
        val CRC16 = IntArray(256) { var c = it shl 8; repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x18005 else c shl 1 }; c and 0xFFFF }
    }
}
