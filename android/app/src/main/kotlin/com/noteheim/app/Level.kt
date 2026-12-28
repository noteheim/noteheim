package com.noteheim.app

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** The power of loud syllables afterwards. */
private const val LOUD = .05
/** 36 decibels. With more of it there is only noise. */
private const val MOST = 63.0
/** Nothing quieter than this is speech. */
private const val SILENCE = 1e-7

/** How much a recording is amplified, so that speech is as loud from every microphone. The same as in web/src/lib/level.ts. */
class Level {
    private var before = listOf(0.0, 0.0, 0.0, 0.0)
    private var noise = 0.0
    private var speech = 0.0

    /** Gets the power of the next 50 ms, says how many times bigger the wave has to be. */
    fun next(now: Double): Double {
        // The middle one of five, so that a knock on the microphone doesn't make everything after it quiet.
        val power = (before + now).sorted()[2]
        before = before.drop(1) + now
        // A microphone that is only starting gives zeros.
        if (power > 1e-10) noise = maxOf(SILENCE, minOf(power, if (noise > 0) noise * 1.005 else power))
        // Only speech changes it. A fan is always the same, and in a pause the noise doesn't grow.
        if (power > noise * 8) speech = if (power > speech) power else speech * (power / speech).pow(.02)
        return if (speech > 0) minOf(MOST, sqrt(LOUD / speech)) else 1.0
    }
}

/** What nothing gets over, so that it's never distorted. */
private const val TOP = .85
/** So many blocks later it comes out, so that a word is already as loud as it should be when it starts. */
private const val AHEAD = 6
private const val STEPS = 10

/** Makes mono sound of 16 bits as loud as it should be, 50 ms at a time. */
class Louder(rate: Int) {
    private val step = rate / 20 / STEPS
    val block = step * STEPS
    private val level = Level()
    private val waiting = ArrayDeque<DoubleArray>()
    private var wanted = 1.0
    private var smooth = 1.0
    private var limit = 1.0
    private var gain = 1.0

    // A filter for what is under a voice: rumble and the hand on the phone. Under 80 Hz, from the Audio EQ Cookbook.
    private val w = 2 * PI * 80 / rate
    private val alpha = sin(w) / sqrt(2.0)
    private val b = (1 + cos(w)) / 2 / (1 + alpha)
    private val a1 = -2 * cos(w) / (1 + alpha)
    private val a2 = (1 - alpha) / (1 + alpha)
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0
    private fun voice(x: Double): Double {
        val y = b * (x - 2 * x1 + x2) - a1 * y1 - a2 * y2
        x2 = x1
        x1 = x
        y2 = y1
        y1 = y
        return y
    }

    /** Takes a block and gives an older one, or nothing at the beginning. */
    fun next(sound: ShortArray): ShortArray? {
        val x = DoubleArray(block) { voice(sound[it] / 32768.0) }
        waiting += x
        wanted = level.next(x.sumOf { it * it } / block)
        return if (waiting.size > AHEAD) out() else null
    }

    /** How high a peak that has just come in will be. So a knock isn't the only thing in the waveform. */
    fun loud(peak: Double) = minOf(TOP, peak * wanted)

    /** The rest. */
    fun end() = List(waiting.size) { out() }

    private fun peak(x: DoubleArray?, i: Int): Double {
        var top = 1e-9
        if (x != null) for (n in i * step until (i + 1) * step) top = maxOf(top, abs(x[n]))
        return top
    }

    private fun out(): ShortArray {
        val x = waiting.removeFirst()
        val result = ShortArray(block)
        for (i in 0 until STEPS) {
            smooth += (wanted - smooth) * .15
            // Between two steps it's a straight line, and at both ends low enough for the peaks on both sides. So it's low enough everywhere.
            val next = if (i + 1 < STEPS) peak(x, i + 1) else peak(waiting.firstOrNull(), 0)
            limit = minOf(limit * 1.05, TOP / maxOf(peak(x, i), next))
            val to = minOf(smooth, limit)
            for (n in 0 until step) result[i * step + n] = (x[i * step + n] * (gain + (to - gain) * n / step) * 32767).roundToInt().coerceIn(-32767, 32767).toShort()
            gain = to
        }
        return result
    }
}
