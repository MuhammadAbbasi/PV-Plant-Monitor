package com.example.pvmonitor.logic

import com.example.pvmonitor.data.HeatmapInverter
import com.example.pvmonitor.data.HeatmapResponse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeatmapTest {
    private val data = HeatmapResponse(
        time = listOf("10:00", "10:05"),
        inverters = listOf("A", "B", "C", "D").map { HeatmapInverter(it, 100.0) },
        kw = mapOf("A" to listOf(80.0, 80.0), "B" to listOf(0.0, null), "C" to listOf(60.0, 40.0), "D" to listOf(null, null)),
        source = mapOf("A" to "vl", "B" to "v-", "C" to "vv", "D" to "--"),
    )

    @Test fun rowOrder_worstFirst_noValueLeads() {
        assertEquals(listOf(0, 1, 2, 3), rowOrder(data, false))
        assertEquals(listOf(3, 1, 2, 0), rowOrder(data, true))
    }

    @Test fun rowOrder_commsLossRises_butStaysAHole() {
        val lost = HeatmapResponse(
            time = listOf("09:00", "13:00", "13:05"),
            inverters = listOf("low", "lost", "ok").map { HeatmapInverter(it, 100.0) },
            kw = mapOf("low" to listOf(50.0, 50.0, 50.0), "lost" to listOf(90.0, null, null), "ok" to listOf(80.0, 80.0, 80.0)),
        )
        assertEquals(listOf(1, 0, 2), rowOrder(lost, true))
        assertEquals(0.9, meanPower(lost, 1)!!, 1e-9) // the rank counts zeros; the value does not
        assertEquals(4, heatmapPixels(lost, listOf(1), false, Palette(1, 2, 3, 4))[2])
        // A gap the whole plant has is nobody's fault.
        val gap = lost.copy(kw = mapOf("low" to listOf(50.0, null, null), "lost" to listOf(90.0, null, null), "ok" to listOf(80.0, null, null)))
        assertEquals(listOf(0, 2, 1), rowOrder(gap, true))
    }

    @Test fun rowOrder_ignoresInvertersWithoutCapacity() {
        // Two rated inverters and three without kWp: one missing slot must still count against "lost".
        val data = HeatmapResponse(
            time = listOf("09:00", "13:00"),
            inverters = listOf(HeatmapInverter("ok", 100.0), HeatmapInverter("lost", 100.0)) +
                listOf(null, 0.0, null).mapIndexed { i, kwp -> HeatmapInverter("x$i", kwp) },
            kw = mapOf("ok" to listOf(50.0, 50.0), "lost" to listOf(90.0, null)),
        )
        assertEquals(listOf(1, 0), rowOrder(data, true).filter { it < 2 })
    }

    @Test fun medianDeviation_ofTheSlot() {
        // slot 0 values 0.8, 0.0, 0.6 -> median 0.6; slot 1 values 0.8, 0.4 -> median 0.6
        assertEquals(33.333, medianDeviation(data, 0, 0)!!, 0.01)
        assertEquals(-100.0, medianDeviation(data, 1, 0)!!, 0.01)
        assertEquals(-33.333, medianDeviation(data, 2, 1)!!, 0.01)
        assertNull(medianDeviation(data, 3, 0))
        val night = data.copy(kw = data.kw.mapValues { listOf(0.0, 0.0) })
        assertNull(medianDeviation(night, 0, 0))
    }

    @Test fun colourScale_followsTheDaysHighest() {
        val dull = HeatmapResponse(
            time = listOf("12:00", "12:05"), inverters = listOf(HeatmapInverter("a", 100.0), HeatmapInverter("b", 100.0)),
            kw = mapOf("a" to listOf(30.0, 15.0), "b" to listOf(null, 0.0)),
        )
        assertEquals(0.3, heatTop(dull), 1e-9)
        assertArrayEquals(
            intArrayOf(viridis(1f), viridis(0.5f), 4, viridis(0f)), heatmapPixels(dull, listOf(0, 1), false, Palette(1, 2, 3, 4)),
        )
        assertEquals(1.0, heatTop(dull.copy(kw = emptyMap())), 0.0)
    }

    @Test fun pixels_neverPaintNullAsZero() {
        val p = Palette(1, 2, 3, 4)
        assertArrayEquals(intArrayOf(viridis(0f), 4, 4, 4), heatmapPixels(data, listOf(1, 3), false, p))
        assertArrayEquals(intArrayOf(1, 2, 3, 3), heatmapPixels(data, listOf(0, 3), true, p))
    }

    @Test fun findCell_followsIdAndTime() {
        val day = data.copy(plant = "p", date = "2026-01-02")
        val picked = listOf("p", "2026-01-02", "B", "10:05")
        assertEquals(Cell(1, 1), findCell(day, listOf(0, 1, 2, 3), picked))
        assertEquals(Cell(1, 1), findCell(day, rowOrder(day, true), picked))
        assertEquals(Cell(3, 1), findCell(day, listOf(0, 2, 3, 1), picked))
        assertEquals(Cell(1, 0), findCell(day.copy(time = listOf("10:05")), listOf(0, 1, 2, 3), picked)) // first slot moved
        assertNull(findCell(day, listOf(0, 1, 2, 3), null))
        assertNull(findCell(day.copy(date = "2026-01-03"), listOf(0, 1, 2, 3), picked))
        assertNull(findCell(day.copy(plant = "q"), listOf(0, 1, 2, 3), picked))
        assertNull(findCell(day.copy(time = listOf("10:00")), listOf(0, 1, 2, 3), picked))
        assertNull(findCell(day.copy(inverters = day.inverters.take(1)), listOf(0), picked))
    }

    @Test fun edgeSpeed_growsTowardTheEdge() {
        fun at(p: Float) = edgeSpeed(p, 100f, 300f, 32f)
        assertEquals(0f, at(200f), 0f)
        assertEquals(0f, at(132f), 0f)
        assertEquals(-0.5f, at(116f), 1e-6f)
        assertEquals(0.5f, at(284f), 1e-6f)
        assertEquals(-1f, at(20f), 0f)
        assertEquals(1f, at(400f), 0f)
    }

    @Test fun cellAt_mapsTouch() {
        fun at(x: Float, y: Float) = cellAt(x, y, 40f, 20f, 15f, 0f, 10f, 18f, 5, 3)
        assertEquals(Cell(0, 1), at(40f, 20f))
        assertEquals(Cell(2, 4), at(74f, 73f))
        assertNull(at(39f, 30f)) // label column
        assertNull(at(50f, 19f)) // header
        assertNull(at(75f, 30f)) // right of the last slot
        assertNull(at(50f, 74f)) // below the last row
    }
}
