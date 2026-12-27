package com.aeonos.portalha

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What the sink does with the next chunk, from how far off it would be heard (> 0 = late). No Android in here: fleet-tests runs it.
 *  - beyond 25 ms: cut / fill at once (first chunk and after a dropout by one reading, else by three in a row and the smallest of them);
 *    At most MAX_PAD_US of silence in one go; NEW (2026-12-27): the rest of a longer one follows whatever its size. Start s1: some 420 ms were missing,
 *    both Portal 10" logged one fill of exactly 400 and 18 ms left over: below the 25 ms, so it glided away for 40 s;
 *  - NEW 5..25 ms after a start or a dropout: once the readings stand still, exactly that much is taken out or put in at 0.5 % speed
 *    (18 ms = 3.6 s, no cut; 0.5 % = 9 cents, 1 % would be 17 and a held piano note shows it). ONCE per start or dropout, a fixed amount: it cannot swing over;
 *  - the rest above 1.5 ms: the old gentle glide, 0.09 % per 5 ms, 0.27 % at most. That was meant per 25 ms of sound but counted per CHUNK: with FLAC
 *    (one chunk = 104 ms) it was 4 times weaker, 18 ms took over 40 s (rooms' own logs, start s1).
 */
class SendspinSteer(private val rate: Int) {
    companion object {
        const val HARD_US = 25_000L          // beyond this: trim / pad at once
        const val MAX_PAD_US = 400_000L      // silence in one go (a chunk that is seconds ahead is waited for)
        const val SOFT_US = 1_500L           // dead band of the gentle correction
        const val QUICK_US = 5_000L          // from here on the quick glide, after a start or a dropout
        const val QUICK_SHARE = 0.005        // speed of it
        const val QUICK_WITHIN_US = 10_000_000L // so long after the last cut / fill of a start or a dropout
        const val STILL_US = 2_000L          // the readings differ by less than this ...
        const val STILL_FOR_US = 300_000L    // ... for so long, and at least STILL_N of them
        const val STILL_N = 4
        private const val ERR_ALPHA = 0.2    // weight of a new reading
        private const val PIECE_S = 0.025    // the gentle glide counts its frames per 25 ms of sound
    }

    enum class Kind { PAD, CUT, PLAY }
    /** PAD: [us] of silence, then ask again with the same chunk. CUT: leave out the first [us]. PLAY: [frames] more (+) or fewer (-) in this chunk. */
    class Move(val kind: Kind, val us: Long = 0, val frames: Int = 0, val quick: Boolean = false)

    var aligned = false; private set
    var smoothUs = 0.0; private set
    var quickRuns = 0; private set           // for the log and the tests
    private var filling = false              // a fill was longer than MAX_PAD_US: its rest comes next
    private var hardStreak = 0
    private var hardMinUs = 0L
    private var played = 0L                  // us of sound since the last cut / fill / dropout
    private var armed = false                // the quick glide of this start / dropout is still to come
    private var left = 0                     // frames of it still to do, signed
    private val still = ArrayDeque<Long>()

    fun reset() { lost(); smoothUs = 0.0; hardStreak = 0; hardMinUs = 0; filling = false }

    /** Start, flush, dropout: the next reading counts at once. */
    fun lost() { aligned = false; rearm() }

    private fun rearm() { armed = true; played = 0; left = 0; still.clear() }

    fun next(errUs: Long, chunkFrames: Long, canGlide: Boolean): Move {
        if (filling) {
            filling = false
            if (errUs < -SOFT_US) return pad(-errUs)
        }
        smoothUs = if (aligned) smoothUs * (1 - ERR_ALPHA) + errUs * ERR_ALPHA else errUs.toDouble()
        val hard = if (!aligned) errUs else {
            if (abs(errUs) > HARD_US && (hardStreak == 0 || (errUs > 0) == (hardMinUs > 0))) {
                hardMinUs = if (hardStreak == 0 || abs(errUs) < abs(hardMinUs)) errUs else hardMinUs
                hardStreak++
            } else { hardStreak = 0; hardMinUs = 0 }
            if (hardStreak >= 3) hardMinUs.also { hardStreak = 0; hardMinUs = 0 } else 0L
        }
        aligned = true
        if (abs(hard) > HARD_US) {
            smoothUs = 0.0
            rearm()                          // what is left over after a cut or a fill is up to 25 ms: that is what the quick glide is for
            return if (hard < 0) pad(-hard) else Move(Kind.CUT, us = hard)
        }
        val chunkUs = chunkFrames * 1_000_000L / rate
        played += chunkUs
        if (!canGlide || chunkFrames <= 64) return Move(Kind.PLAY)
        if (left == 0 && armed) plan(errUs, chunkUs)
        if (left != 0) {
            val most = (chunkFrames * QUICK_SHARE).toInt().coerceAtLeast(1)
            val f = left.coerceIn(-most, most)
            left -= f
            smoothUs = left * 1e6 / rate * -1    // what is still to come; the readings before it say nothing any more
            return Move(Kind.PLAY, frames = f, quick = true)
        }
        if (abs(smoothUs) > SOFT_US) {
            val k = min((abs(smoothUs) / 5_000.0).toInt() + 1, 3)
            val f = (k * chunkFrames / (rate * PIECE_S)).roundToInt().coerceAtLeast(1)
            return Move(Kind.PLAY, frames = if (smoothUs > 0) -f else f)
        }
        return Move(Kind.PLAY)
    }

    private fun pad(us: Long): Move { filling = us > MAX_PAD_US; aligned = true; return Move(Kind.PAD, us = min(us, MAX_PAD_US)) }

    private fun plan(errUs: Long, chunkUs: Long) {
        if (played > QUICK_WITHIN_US) { armed = false; still.clear(); return }
        still.addLast(errUs)
        val need = maxOf(STILL_N, ((STILL_FOR_US + chunkUs - 1) / chunkUs.coerceAtLeast(1)).toInt())
        while (still.size > need) still.removeFirst()
        if (still.size < need || still.max() - still.min() > STILL_US) return
        val mid = still.sorted()[need / 2]
        if (abs(mid) < QUICK_US) return
        armed = false; still.clear(); quickRuns++
        left = -(mid * rate / 1_000_000.0).roundToInt()      // late = fewer frames
    }
}
