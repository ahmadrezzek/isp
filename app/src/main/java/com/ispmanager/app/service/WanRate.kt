package com.ispmanager.app.service

internal fun wanRate(bits: Long): String {
    val (scale,unit) = when {
        bits >= 1_000_000_000 -> 1e9 to "Gb/s"
        bits >= 1_000_000 -> 1e6 to "Mb/s"
        bits >= 1000 -> 1e3 to "Kb/s"
        else -> return "$bits b/s"
    }
    val value = bits / scale
    return java.lang.String.format(java.util.Locale.US, if (value < 10) "%.1f %s" else "%.0f %s", value, unit)
}
