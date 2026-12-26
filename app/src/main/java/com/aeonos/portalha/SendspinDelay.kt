package com.aeonos.portalha

/**
 * fleet (2026-12-26): how much EARLIER than the server's time this model must play (ms, + = earlier), so that every room is heard
 * together. One constant per model, measured by microphone on 2026-12-26; it holds until somebody sets a value (sendspin_delay_ms).
 */
object SendspinDelay {
    const val KEY = "sendspin_delay_ms"
    val RANGE = -500..1500

    fun modelDefault(device: String): Int = when (device.lowercase(java.util.Locale.ROOT)) {
        "aloha" -> -28          // Portal+
        "crown" -> 10           // Echo Show 8
        else -> 0               // omni, ripley (Portal TV), cipher, anything new
    }

    /** What plays: the kept value, else the model's. */
    fun effective(kept: Int?, device: String): Int = kept ?: modelDefault(device)

    /** The kept value after 'sendspin_delay_ms[:arg]': a number in range = set, 'default' = nothing kept, anything else = as it was. */
    fun after(kept: Int?, arg: String): Int? {
        val a = arg.trim()
        if (a.equals("default", true)) return null
        return a.toIntOrNull()?.takeIf { it in RANGE } ?: kept
    }

    fun line(kept: Int?, device: String): String =
        "$KEY=${effective(kept, device)} (${if (kept == null) "default" else "set"}; model default ${modelDefault(device)}; + = plays earlier; live)"
}
