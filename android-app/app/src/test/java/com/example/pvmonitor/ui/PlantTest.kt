package com.example.pvmonitor.ui

import com.example.pvmonitor.data.EnergyDay
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class PlantTest {
    @Test
    fun chartWindowIsDaylightPlusHalfAnHour() {
        assertEquals(80..208, chartWindow("07:10", "16:50", 288))
        assertEquals(0..287, chartWindow(null, "nonsense", 288))
        assertEquals(0..287, chartWindow("00:10", "23:55", 288))
    }

    @Test
    fun chartWindowReachesNightLoggerRunsAndProduction() {
        val source = StringBuilder("v".repeat(288)).apply { for (i in 40 until 81) setCharAt(i, 'l') }.toString()
        val zeros = List<Double?>(288) { 0.0 }
        assertEquals(40..208, chartWindow("07:10", "16:50", 288, zeros, source))
        val late = zeros.toMutableList().also { it[20] = 5.0; it[250] = 1.0 }
        assertEquals(20..250, chartWindow("07:10", "16:50", 288, late, "v".repeat(288)))
        assertEquals(80..208, chartWindow("07:10", "16:50", 288, zeros, "v".repeat(288)))
        assertEquals(80..287, chartWindow("07:10", "16:50", 288, zeros, "v".repeat(287) + "l"))
    }

    @Test
    fun axisTicksAreRoundWithCapacityOnTop() {
        assertEquals(listOf(0.0, 2500.0, 5000.0, 7500.0, 10_000.0, 12_625.0), kwTicks(12_625.0))
        assertEquals(listOf(0.0, 2000.0, 4000.0, 6000.0, 7295.96), kwTicks(7295.96))
    }

    @Test
    fun axisTopIsRound() {
        assertEquals(1.0, niceCeil(0.0), 0.0)
        assertEquals(50_000.0, niceCeil(41_250.0), 0.0)
        assertEquals(25_000.0, niceCeil(25_000.0), 0.0)
    }

    @Test
    fun oneBannerNamesTheFirstFailure() {
        assertEquals(null, pollError(null, null))
        assertEquals("x", pollError("x", "y", "z"))
        assertEquals("Alerts not updating. y", pollError(null, "y", "z"))
        assertEquals("Some data sources are not updating. z", pollError(null, null, "z"))
    }

    @Test
    fun missingDaysStayMissing() {
        val days = everyDay(listOf(EnergyDay("2026-03-02", 5.0)), LocalDate.parse("2026-03-01"), 3)
        assertEquals(listOf("2026-03-01", "2026-03-02", "2026-03-03"), days.map { it.date })
        assertEquals(listOf(null, 5.0, null), days.map { it.energyKwh })
    }
}
