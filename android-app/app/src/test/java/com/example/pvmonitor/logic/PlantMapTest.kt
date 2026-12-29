package com.example.pvmonitor.logic

import com.example.pvmonitor.data.MapItem
import com.example.pvmonitor.data.PlantMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlantMapTest {
    private val row = MapItem("T1", "Tracker 1", x = 40.0, y = 10.0, w = 2.0, h = 60.0, s = "warning")
    private val calm = MapItem("T2", "Tracker 2", x = 60.0, y = 10.0, w = 2.0, h = 60.0, s = "ok")
    private val inv = MapItem("I1", "TX1-01", x = 42.0, y = 80.0, s = "critical")
    private val map = PlantMap("p", w = 100.0, h = 100.0, rows = listOf(row, calm), inverters = listOf(inv))

    @Test fun wholePlantFitsAndTapsFindWhatIsUnderTheFinger() {
        val view = fit(map, 400f, 800f)                       // 4 px per metre, centred
        assertEquals(4.0, view.scale, 0.0)
        assertEquals(200f, view.x(50.0, 400f), 0f)
        assertEquals(240f, view.y(10.0, 800f), 0f)
        assertEquals("T1", hit(map, view, 400f, 800f, 164f, 300f, 24f)?.id)     // on the row
        assertEquals("T1", hit(map, view, 400f, 800f, 155f, 300f, 24f)?.id)     // a thin row: just beside it still counts
        assertEquals("I1", hit(map, view, 400f, 800f, 175f, 515f, 24f)?.id)     // near the inverter
        assertNull(hit(map, view, 400f, 800f, 20f, 700f, 24f))                  // empty ground
    }

    @Test fun zoomKeepsThePointUnderTheFingersAndStopsAtTheWholePlant() {
        val view = fit(map, 400f, 800f)
        val closer = view.moved(map, 400f, 800f, 100f, 200f, 0f, 0f, 2f)
        assertEquals(8.0, closer.scale, 0.0)
        assertEquals(100f, closer.x(25.0, 400f), 1e-3f)       // world x 25 was under the fingers and still is
        assertEquals(4.0, view.moved(map, 400f, 800f, 100f, 200f, 0f, 0f, 0.1f).scale, 0.0)
        assertEquals(60f, view.moved(map, 400f, 800f, 200f, 400f, 40f, 0f, 1f).x(10.0, 400f) - view.x(10.0, 400f) + 20f, 1e-3f)
        val on = view.on(inv, map, 400f, 800f)
        assertEquals(Triple(42.0, 80.0, 20.0), Triple(on.cx, on.cy, on.scale))
    }

    @Test fun faultsListCriticalFirstAndLeaveTheHealthyOut() {
        assertEquals(listOf("I1", "T1"), faults(map).map { it.id })
        // By category: a structure with a stopped tracker and healthy strings is a tracker fault only.
        val stuck = row.copy(se = "ok", st = "warning")
        val split = map.copy(rows = listOf(stuck), inverters = listOf(inv.copy(se = "critical")))
        assertEquals(listOf("T1"), faults(split, "t").map { it.id })
        assertEquals(listOf("I1"), faults(split, "e").map { it.id })
    }
}
