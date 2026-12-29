package com.example.pvmonitor.ui

import com.example.pvmonitor.data.ChartResponse
import com.example.pvmonitor.data.EnergyDay
import com.example.pvmonitor.data.HeatmapInverter
import com.example.pvmonitor.data.HeatmapResponse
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

    @Test
    fun inverterLinesFindTheMedianAndTheWeakest() {
        val heat = HeatmapResponse(
            date = "2026-03-01", time = listOf("10:00", "10:05"),
            inverters = listOf("A", "B", "C", "D").map { HeatmapInverter(it) },
            kw = mapOf("A" to listOf(100.0, 110.0), "B" to listOf(90.0, null), "C" to listOf(10.0, 20.0), "D" to listOf(null, null)),
        )
        val lines = InverterLines(heat)
        assertEquals(listOf(90.0, 110.0), lines.median)
        assertEquals("C", lines.ids[lines.outlier!!])        // D never reported: missing, not lowest
        assertEquals(1, lines.silent)
        assertEquals("C" to 20.0, lines.outlierAt(1))
        // Temperature: the hot one. A limit: the one that is not where the others are, and nobody when they agree.
        val rows = listOf(listOf(30.0, 31.0), listOf(30.0, 45.0), listOf(29.0, 31.0))
        val hot = InverterLines(listOf("A", "B", "C"), rows, 2, "high")
        assertEquals("B", hot.ids[hot.outlier!!])
        assertEquals("B" to 45.0, hot.outlierAt(1))
        val limit = InverterLines(listOf("A", "B", "C"), listOf(listOf(87.6), listOf(87.6), listOf(100.0)), 1, "differs")
        assertEquals("C" to 100.0, limit.outlierAt(0))
        assertEquals(null, InverterLines(listOf("A", "B"), listOf(listOf(87.6), listOf(87.6)), 1, "differs").outlier)
        // The axis starts at 0 unless everything is in the top half; insulation is read on decades.
        assertEquals(0.0 to 40.0, Axis(5.0, 38.0, false).let { it.bottom to it.top })
        assertEquals(140.0, Axis(0.0, 130.0, false).top, 1e-9)
        // The night before the first reading is not part of the graph; a pinch keeps what is under the fingers there.
        val late = InverterLines(listOf("A"), listOf(listOf(null, null, 1.0, 2.0, null)), 5)
        assertEquals(2 to 3, late.first to late.last)
        assertEquals(1.0 to 2.0, late.range(0, 4))
        assertEquals(0.25f to 0.75f, zoomed(0f, 1f, 2f, 0.5f, 0f, 0.1f))
        assertEquals(0f to 0.5f, zoomed(0f, 1f, 2f, 0f, 0f, 0.1f))
        assertEquals(0f to 1f, zoomed(0.2f, 0.6f, 0.01f, 0.5f, 0f, 0.1f))
        assertEquals(0.9f to 1f, zoomed(0.5f, 1f, 100f, 1f, -5f, 0.1f))
        assertEquals(80.0, Axis(87.6, 100.0, false).bottom, 0.0)
        assertEquals(10.0 to 100_000.0, Axis(43.0, 20_000.0, true).let { it.bottom to it.top })
        assertEquals(0.5f, Axis(10.0, 1000.0, true).at(100.0), 1e-6f)
        val chart = ChartResponse(date = "2026-03-01", time = listOf("09:55", "10:00", "10:05"), poaWm2 = listOf(1.0, 500.0, null))
        assertEquals(listOf(500.0, null), poaFor(heat, chart))
        assertEquals(null, poaFor(heat, chart.copy(date = "2026-02-28")))  // another day's irradiance is not drawn
    }

    @Test
    fun cabinShades_hueByCabinShadeByInverter() {
        // Both plants' ids: "TX2-01" and "2.1" sit in cabin 2; the shade runs from 0 to 1 inside a cabin.
        assertEquals(listOf(0 to 0f, 0 to 1f, 1 to 0.5f), cabinShades(listOf("TX1-01", "TX1-02", "TX2-01")))
        assertEquals(listOf(1 to 0f, 0 to 0.5f, 1 to 1f), cabinShades(listOf("2.1", "1.1", "2.3")))
        assertEquals("TX2", cabinOf("2.10"))
    }
}
