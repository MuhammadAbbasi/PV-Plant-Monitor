package com.example.pvmonitor.logic

enum class Source { VCOM, LOGGER, NONE }

data class Segment(val source: Source, val start: Int, val endExclusive: Int)

private fun sourceOf(c: Char) = when (c) {
    'v' -> Source.VCOM
    'l' -> Source.LOGGER
    else -> Source.NONE
}

/** Runs of equal source chars (one char per slot: v, l, -). */
fun segments(source: String): List<Segment> {
    val out = mutableListOf<Segment>()
    var start = 0
    for (i in 1..source.length) {
        if (i == source.length || source[i] != source[start]) {
            out += Segment(sourceOf(source[start]), start, i)
            start = i
        }
    }
    return out
}

/** "03:20–06:45" per logger run; the end is the next slot's start, or 24:00 at the last slot. */
fun loggerRanges(source: String, time: List<String>): List<String> =
    segments(source.take(time.size))
        .filter { it.source == Source.LOGGER }
        .map { "${time[it.start]}–${time.getOrElse(it.endExclusive) { "24:00" }}" }

/** Source of one heatmap column, ignoring missing values; null = mixed. */
fun slotMix(columnSources: List<Char>): Source? {
    val present = columnSources.map(::sourceOf).filter { it != Source.NONE }.distinct()
    return if (present.isEmpty()) Source.NONE else present.singleOrNull()
}
