package com.example.pvmonitor.logic

import com.example.pvmonitor.data.Alert
import com.example.pvmonitor.data.AlertCounts
import com.example.pvmonitor.data.AlertsResponse
import com.example.pvmonitor.data.Plant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {
    @Test fun account_whatAPersonMayDo() {
        val technician = com.example.pvmonitor.data.Me(role = "technician", perms = listOf("plan"))
        assertEquals(listOf(true, false, false), listOf("plan", "alerts", "read").map(technician::can))
        assertEquals(true, com.example.pvmonitor.data.Me().can("read")) // the shared login: an admin
    }

    @Test fun dueWords_saysWhenAContractTaskIsDue() {
        assertEquals(listOf("85 days late", "due today", "due in 5 days", "never done", ""),
            listOf(dueWords("late", -85), dueWords("soon", 0), dueWords("soon", 5), dueWords("never", null), dueWords("daily", null)))
    }

    @Test fun contractTask_givesThePlanFormItsKindAndPart() {
        assertEquals(listOf("meteo", "cabins", "panels", null), listOf("11. Stazione meteorologica e contatori",
            "7. Cabine/sottostazioni (inverter, MT, trasformatori, contatori, altri)", "1. Generatore fotovoltaico", "14. Reporting").map(::partOfSection))
        assertEquals(listOf("Cleaning", "Inspection", null), listOf("Pulizia", "Ispezione/Controllo", "Altro").map(::kindOfTask))
    }

    @Test fun plain_dropsPictograms() {
        assertEquals("TX1-INV07 PR low", plain("\uD83D\uDD34 TX1-INV07 \u26A0\uFE0F PR low"))
        assertEquals("Power 12 kW → 0 kW", plain("Power 12 kW → 0 kW")) // arrows and units stay
    }

    @Test fun segments_splitRuns() {
        assertEquals(listOf(Segment(Source.NONE,0,2), Segment(Source.VCOM,2,4), Segment(Source.LOGGER,4,6), Segment(Source.VCOM,6,7)),
            segments("--vvllv"))
        assertEquals(emptyList<Segment>(), segments(""))
    }

    @Test fun loggerRanges_namesEachRun() {
        val time = listOf("03:10","03:15","03:20","03:25","03:30","03:35")
        assertEquals(listOf("03:15–03:25"), loggerRanges("vllvvv", time))                 // slots 1..2, end = next slot start
        assertEquals(listOf("03:10–03:15", "03:30–03:35"), loggerRanges("lvvvlv", time))
        assertEquals(listOf("03:35–24:00"), loggerRanges("vvvvvl", time))                 // run reaching the last slot
        assertEquals(emptyList<String>(), loggerRanges("vvvvvv", time))
    }

    @Test fun slotMix_strip() {
        assertEquals(Source.VCOM, slotMix(listOf('v','v','-')))      // '-' does not make it mixed
        assertEquals(Source.LOGGER, slotMix(listOf('l','l')))
        assertNull(slotMix(listOf('v','l')))
        assertEquals(Source.NONE, slotMix(listOf('-','-')))
    }

    @Test fun sortAlerts_criticalFirstNewestFirst() {
        val xs = listOf(
            Alert(severity = "yellow", tripTime = "2026-12-25T10:00:00"),
            Alert(severity = "red", tripTime = "2026-12-25T08:00:00"),
            Alert(severity = "red", tripTime = "2026-12-25T09:00:00"),
            Alert(severity = "grey", tripTime = null),
        )
        assertEquals(
            listOf(
                "red" to "2026-12-25T09:00:00", "red" to "2026-12-25T08:00:00",
                "yellow" to "2026-12-25T10:00:00", "grey" to null,
            ),
            sortAlerts(xs).map { it.severity to it.tripTime },
        )
    }

    @Test fun ageLabel_() {
        assertEquals("just now", ageLabel(40)); assertEquals("2 min ago", ageLabel(120))
        assertEquals("3 h ago", ageLabel(3*3600+5)); assertEquals("no data", ageLabel(null))
    }

    @Test fun kw_energy_format() {
        assertEquals("8,420 kW", kw(8420.0)); assertEquals("12.4 MW", kw(12400.0)); assertEquals("—", kw(null))
        assertEquals("950 kWh", energy(950.0)); assertEquals("31.2 MWh", energy(31200.0))
    }

    @Test fun edgeCases() {
        assertEquals("0 kW", kw(-0.4))
        assertEquals(viridis(0f), viridis(Float.NaN))
        assertNull(specificPower(10.0, null)); assertNull(specificPower(10.0, 0.0))
        val today = java.time.LocalDate.of(2026, 12, 25)
        assertEquals("09:40", clock("2026-12-25T09:40:00", today))
        assertEquals("15 Dec 09:40", clock("2026-12-15T09:40:00", today))
        assertNull(clock(null, today)); assertNull(clock("garbage", today))
    }

    @Test fun plantStatus_andOrder() {
        val ok = Plant(id = "a", state = "ok", alerts = AlertCounts())
        val red = Plant(id = "b", state = "ok", alerts = AlertCounts(red = 1))
        val stale = Plant(id = "c", state = "stale", alerts = AlertCounts())
        assertEquals(Status.OK, plantStatus(ok))
        assertEquals(Status.CRITICAL, plantStatus(red))
        assertEquals(Status.STALE, plantStatus(stale))
        assertEquals(Status.WARNING, plantStatus(ok.copy(alerts = AlertCounts(yellow = 2))))
        assertEquals(Status.NIGHT, plantStatus(ok.copy(state = "night")))
        assertEquals(Status.NO_DATA, plantStatus(ok.copy(state = "nodata")))
        assertEquals(listOf("b", "c", "a"), sortPlants(listOf(ok, stale, red)).map { it.id })
    }

    @Test fun dedupeAlerts_eachOnceAndNeverInBothLists() {
        val t = "2026-12-25T09:00:00"
        val a = Alert(id = "A", plant = "plant1", origin = "watchdog", inverter = "TX1-01", type = "X", tripTime = t)
        val b = a.copy(id = "B") // same inverter, same time, different alert: both stay
        val noId = a.copy(id = "", message = "m")
        val out = dedupeAlerts(AlertsResponse(listOf(a, a, b, noId, noId.copy()), listOf(a, a.copy(tripTime = null), noId, b)))
        assertEquals(listOf(a, b, noId), out.active)
        assertEquals(listOf(a.copy(tripTime = null)), out.history)
    }

    @Test fun unknownAlerts_neverReadAsOk() {
        val p = Plant(id = "a", state = "ok")
        assertEquals(Status.UNKNOWN, plantStatus(p))
        assertEquals(Status.UNKNOWN, plantStatus(p.copy(state = "night")))
        assertEquals(Status.STALE, plantStatus(p.copy(state = "stale")))
    }

    @Test fun total_namesWhoIsMissing() {
        val ok = Plant(id = "a", name = "A", state = "ok", powerKw = 10.0)
        val staleZero = Plant(id = "b", name = "B", state = "stale", powerKw = 0.0)
        val noData = Plant(id = "c", name = "C", state = "nodata", powerKw = 5.0)
        val realZero = Plant(id = "d", name = "D", state = "ok", powerKw = 0.0)
        val t = total(listOf(ok, staleZero, noData, realZero)) { it.powerKw }
        assertEquals(10.0, t.value!!, 0.0)
        assertEquals(listOf("B", "C"), t.missing)
        assertNull(total(listOf(staleZero)) { it.powerKw }.value)
    }

    @Test fun viridis_endpoints() {
        assertEquals(0xFF440154.toInt(), viridis(0f)); assertEquals(0xFFFDE725.toInt(), viridis(1f)); assertEquals(viridis(1f), viridis(7f))
    }

    @Test fun specificPower_() {
        assertEquals(0.5f, specificPower(175.0, 350.0)); assertNull(specificPower(null, 350.0)); assertEquals(1f, specificPower(999.0, 350.0))
    }

    @Test fun offlineIsNeverOk() {
        val fine = Plant("a", state = "ok", alerts = AlertCounts())
        assertEquals(Status.OK, plantStatus(fine))
        assertEquals(Status.OFFLINE, plantStatus(fine, offline = true))
        assertEquals(Status.OFFLINE, plantStatus(fine.copy(state = "night"), offline = true))
        assertEquals(Status.CRITICAL, plantStatus(fine.copy(alerts = AlertCounts(red = 1)), offline = true))
        assertEquals(Status.UNKNOWN, plantStatus(fine.copy(alerts = null), offline = true))
    }

    @Test fun openAlerts_fallBackToThePlantCounts() {
        val a = Plant("a", alerts = AlertCounts(2, 1, 0))
        val b = Plant("b", alerts = AlertCounts(0, 1, 1))
        val list = listOf(Alert(severity = "red"))
        fun of(plants: List<Plant>, active: List<Alert>?, failing: Boolean) = openAlerts(plants, active, failing)
        assertEquals(AlertCounts(1, 0, 0), of(listOf(a, b), list, false).counts)
        of(listOf(a, b), list, true).let { // the old list gives way to the fresh counts
            assertEquals(AlertCounts(2, 2, 1), it.counts)
            assertEquals(true to false, it.fromPlants to it.partial)
        }
        assertEquals(true, of(listOf(a, b.copy(alerts = null)), null, true).partial)
        val blind = listOf(a.copy(alerts = null))
        assertNull(of(blind, null, true).counts) // unknown, not 0
        assertEquals(AlertCounts(1, 0, 0) to true, of(blind, list, true).let { it.counts to it.partial })
    }

    @Test fun groupAlerts_sameProblemOnSeveralInvertersIsOneRow() {
        val limit = Alert(plant = "plant1", origin = "power_limit", type = "not_following_ppc", severity = "red", tripTime = "t", message = "100% invece di 87.6%")
        val xs = (1..12).map { limit.copy(id = "PL_$it", inverter = "TX3-INV%02d".format(it)) } +
            limit.copy(id = "other", inverter = "TX1-INV01", message = "99% invece di 87.6%") +
            List(2) { limit.copy(inverter = null) } // nothing to tell them apart by: never merged
        val groups = groupAlerts(xs.mapIndexed { i, a -> if (i < 12) a.copy(tripTime = "2027-01-01T08:%02d:00".format(12 - i)) else a })   // noticed at different times
        assertEquals(listOf(12, 1, 1, 1), groups.map { it.size })
        assertEquals("TX3-INV12", groups[0].first().inverter)   // the oldest leads: the card says "since" that time
        assertEquals("TX3-INV01 – TX3-INV12", inverterRanges(groups[0].mapNotNull { it.inverter }))
        assertEquals("A1, A2, A4 – A6, B", inverterRanges(listOf("B", "A5", "A1", "A2", "A4", "A6", "A1")))
    }

    @Test fun actions_oneCardPerProblemListsEveryAlert() {
        val low = Alert(plant = "plant1", origin = "watchdog", type = "POTENZA AC CRITICA", severity = "red", cls = "now")
        val xs = listOf(low.copy(id = "b", inverter = "TX1-07", tripTime = "2026-12-31T08:20:00", message = "12 kW"),
            low.copy(id = "a", inverter = "TX1-04", tripTime = "2026-12-31T08:05:00", message = "9 kW"),
            low.copy(id = "c", inverter = "TX1-02", type = "GUASTO ISOLAMENTO", tripTime = "2026-12-31T07:00:00"))
        val groups = infoGroups(xs)
        assertEquals(listOf(2, 1), groups.map { it.size })
        val lines = alertLines(groups[0])
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("TX1-04 · ") && lines[0].endsWith("08:05 · 9 kW"))
        assertTrue(lines[1].startsWith("TX1-07 · ") && lines[1].endsWith(" · 12 kW"))
    }

    @Test fun alertClass_decidesLevelCountsAndGroups() {
        fun a(id: String, cls: String, severity: String = "red", handled: Boolean = false, trip: String = "t") = Alert(
            id = id, plant = "p", type = "PR", severity = severity, tripTime = trip, inverter = id, cls = cls,
            handled = if (handled) com.example.pvmonitor.data.Handled("done") else null,
        )
        // A red PR alert the server classes as "info" is grey; without a class the severity stands.
        assertEquals(listOf("grey", "red", "red"), listOf(a("1", "info"), a("2", "now", "grey"), a("3", "")).map { it.level })
        val active = listOf(a("1", "now"), a("2", "now", handled = true), a("3", "info"), a("4", "info", trip = "s"), a("5", "plan"))
        assertEquals(AlertCounts(1, 1, 2), openAlerts(emptyList(), active, false).counts)   // the handled one is not open
        assertEquals(listOf(listOf("4", "3")), infoGroups(active.filter { it.cls == "info" }).map { g -> g.map { it.id } })
    }

    @Test fun plannedWork_timesAndState() {
        fun t(h: Int, m: Int) = java.time.LocalTime.of(h, m)
        assertEquals(listOf(t(5, 30), t(5, 30), t(17, 0), t(17, 45), null, null, null),
            listOf("5:30", "0530", "17", "17.45", "25:00", "12pm", "").map(::parseTime))
        val today = java.time.LocalDate.of(2026, 12, 30)
        assertEquals("Tomorrow 05:30 – 12:00", plannedWhen("2026-12-31T05:30", "2026-12-31T12:00", today))
        assertEquals("Today", plannedWhen("2026-12-30T00:00", null, today))
        assertEquals("3 Jan 08:00", plannedWhen("2027-01-03T08:00", null, today))
        assertEquals("", plannedWhen(null, null, today))
        fun state(now: String) = plannedState("2026-12-31T05:30", "2026-12-31T12:00", java.time.LocalDateTime.parse(now))
        assertEquals(listOf("", "now", "late"), listOf("2026-12-31T05:00", "2026-12-31T09:00", "2026-12-31T12:01").map(::state))
        assertEquals("now", plannedState("2026-12-31T05:30", null, java.time.LocalDateTime.parse("2026-12-31T23:00")))
        val p = { id: String, start: String? -> com.example.pvmonitor.data.PlannedAction(id = id, start = start) }
        assertEquals(listOf("b", "c", "a"), sortPlanned(listOf(p("a", null), p("b", "2026-12-30T08:00"), p("c", "2026-12-31T05:30"))).map { it.id })
    }
}
