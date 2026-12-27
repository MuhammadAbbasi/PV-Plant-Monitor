package com.example.pvmonitor.logic

import kotlin.math.roundToInt

private val ANCHORS = intArrayOf(
    0x440154, 0x472D7B, 0x3B528B, 0x2C728E, 0x21918C, 0x28AE80, 0x5EC962, 0xADDC30, 0xFDE725,
)

/** Opaque ARGB on the viridis scale; t is clamped to 0..1. */
fun viridis(t: Float): Int {
    val x = (if (t.isNaN()) 0f else t.coerceIn(0f, 1f)) * (ANCHORS.size - 1)
    val i = x.toInt().coerceAtMost(ANCHORS.size - 2)
    val f = x - i
    fun channel(shift: Int): Int {
        val a = (ANCHORS[i] shr shift) and 0xFF
        val b = (ANCHORS[i + 1] shr shift) and 0xFF
        return (a + (b - a) * f).roundToInt() shl shift
    }
    return (0xFF shl 24) or channel(16) or channel(8) or channel(0)
}
