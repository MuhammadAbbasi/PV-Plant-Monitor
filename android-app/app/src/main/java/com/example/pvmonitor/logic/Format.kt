package com.example.pvmonitor.logic

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlin.math.abs

private const val DASH = "—"

private val PICTOGRAMS = Regex("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{FE0F}\\x{200D}]")

/** Server text without emoji and other pictograms: the app marks severity with its own icons. */
fun plain(text: String): String = text.replace(PICTOGRAMS, "").replace(Regex("[ \\t]{2,}"), " ").trim()

fun ageLabel(ageS: Long?): String = when {
    ageS == null -> "no data"
    ageS < 60 -> "just now"
    ageS < 3600 -> "${ageS / 60} min ago"
    else -> "${ageS / 3600} h ago"
}

fun kw(v: Double?): String = when {
    v == null -> DASH
    v >= 10_000 -> String.format(Locale.US, "%.1f MW", v / 1000)
    else -> String.format(Locale.US, "%,.0f kW", if (abs(v) < 0.5) 0.0 else v) // never "-0 kW"
}

fun energy(kwh: Double?): String = when {
    kwh == null -> DASH
    kwh >= 1000 -> String.format(Locale.US, "%.1f MWh", kwh / 1000)
    else -> String.format(Locale.US, "%.0f kWh", kwh)
}

/** kW per kWp, clamped to 0..1; null (also for an unusable capacity) stays null. */
fun specificPower(kw: Double?, kwp: Double?): Float? =
    if (kw == null || kwp == null || kwp <= 0) null else (kw / kwp).toFloat().coerceIn(0f, 1f)

/** The plants are in Italy: "today" is theirs, whatever the phone is set to. */
fun plantToday(): LocalDate = LocalDate.now(ZoneId.of("Europe/Rome"))

/** A server timestamp (naive Europe/Rome); null when there is no usable one. */
fun serverTime(iso: String?): LocalDateTime? = try {
    iso?.let { LocalDateTime.parse(it) }
} catch (e: DateTimeParseException) {
    null
}

/** "09:40" for today, "15 Dec 09:40" otherwise; null when there is no usable timestamp. */
fun clock(iso: String?, today: LocalDate = plantToday()): String? {
    val t = serverTime(iso) ?: return null
    return t.format(DateTimeFormatter.ofPattern(if (t.toLocalDate() == today) "HH:mm" else "d MMM HH:mm", Locale.US))
}
