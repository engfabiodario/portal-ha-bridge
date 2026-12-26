// FlacFrames against FFmpeg's encoder: every packet alone, bit for bit; broken packets never hang and never spoil the next one.
import java.io.DataInputStream
import java.util.zip.CRC32

fun flacCases(file: String): Int {
    var bad = 0
    DataInputStream(java.io.File(file).inputStream().buffered()).use { d ->
        fun blob() = ByteArray(d.readInt()).also { d.readFully(it) }
        val rnd = java.util.Random(3); var broken = 0; var caught = 0; var slipped = 0
        repeat(d.readInt()) {
            val name = String(blob()); val hdr = blob(); val bits = d.readInt(); val ch = d.readInt()
            val pk = List(d.readInt()) { Triple(blob(), d.readInt(), d.readInt()) }
            val f = FlacFrames(hdr, bits); var wrong = 0
            fun ok(i: Int): Boolean = try { val o = f.decode(pk[i].first); o.size == pk[i].second && CRC32().also { c -> c.update(o) }.value.toInt() == pk[i].third && f.channels == ch } catch (e: Exception) { println("  $e"); false }
            for (i in pk.indices) if (!ok(i)) wrong++
            for (i in pk.indices.reversed()) if (!ok(i)) wrong++                                       // any order: nothing is kept between packets
            for (i in pk.indices) {
                val p = pk[i].first.copyOf(); p[rnd.nextInt(p.size)] = rnd.nextInt().toByte(); val q = if (i % 3 == 0) p.copyOf(1 + rnd.nextInt(p.size)) else p
                if (q.contentEquals(pk[i].first)) continue
                broken++; try { val o = f.decode(q); if (CRC32().also { c -> c.update(o) }.value.toInt() != pk[i].third) slipped++ } catch (e: Exception) { caught++ }
                if (!ok(i)) wrong++
            }
            println((if (wrong == 0) "ok   " else "FAIL ") + "flac: $name" + if (wrong > 0) " - $wrong wrong" else ""); if (wrong > 0) bad++
        }
        println((if (slipped == 0) "ok   " else "FAIL ") + "flac: $broken broken packets, $caught refused, $slipped passed as good"); if (slipped > 0) bad++
    }
    return bad
}
