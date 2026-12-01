package com.fancywan.fabriclink.ui

import java.util.Locale
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

private val UNITS = listOf("B", "KB", "MB", "GB", "TB")

/** 1536 → "1.5 KB" (binary multiples, as on the desktop). */
fun formatBytes(n: Long): String {
    var v = maxOf(0L, n).toDouble()
    var i = 0
    while (v >= 1024 && i < UNITS.size - 1) {
        v /= 1024
        i++
    }
    val digits = if (i == 0 || v >= 100) 0 else if (v >= 10) 1 else 2
    return String.format(Locale.ROOT, "%.${digits}f %s", v, UNITS[i])
}

fun formatRate(bytesPerSecond: Long) = "${formatBytes(bytesPerSecond)}/s"

/** Seconds → "05:07" or "1:05:07". */
fun formatDuration(seconds: Long): String {
    val s = maxOf(0L, seconds)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec) else String.format(Locale.ROOT, "%02d:%02d", m, sec)
}

/** A "nice" axis maximum at or above [v] (1, 2, 5 × 10^n), at least 1 KB/s. */
fun niceMax(v: Long): Long {
    if (v <= 1024) return 1024
    val exp = 10.0.pow(floor(log10(v.toDouble())))
    for (m in listOf(1, 2, 5, 10)) if (m * exp >= v) return (m * exp).toLong()
    return (10 * exp).toLong()
}

/** The forbidden directive named in a `profile_rejected` message ("...: line 3: up (runs a program)"). */
fun rejectedDirective(message: String): String =
    Regex(""":\s*line \d+:\s*(\S+)""").find(message)?.groupValues?.get(1) ?: message

/** A round trip as the desktop shows it: "4.21 ms", "42.1 ms", "421 ms"; "–" when unknown. */
fun formatMs(ms: Double?): String {
    if (ms == null || !ms.isFinite()) return "–"
    val digits = if (ms < 10) 2 else if (ms < 100) 1 else 0
    return String.format(Locale.ROOT, "%.${digits}f ms", ms)
}

/** A loss percentage: "25", "33.3". */
fun formatLoss(v: Double): String = if (v == floor(v)) v.toLong().toString() else String.format(Locale.ROOT, "%.1f", v)

/** Local wall-clock time "14:03:27" of epoch milliseconds. */
fun formatClock(millis: Long): String = java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(java.util.Date(millis))
