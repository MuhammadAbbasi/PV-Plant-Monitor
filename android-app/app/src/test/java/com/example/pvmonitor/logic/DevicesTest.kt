package com.example.pvmonitor.logic

import com.example.pvmonitor.data.InverterDetailDto
import com.example.pvmonitor.data.json
import com.example.pvmonitor.data.stringsOf
import com.example.pvmonitor.data.trackersOf
import java.time.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DevicesTest {
    private val now = LocalDateTime.parse("2026-12-25T13:00:00")

    @Test fun trackerStates() {
        fun state(alarm: String?, mode: String?, at: String?, actual: Double? = 100.0) =
            trackerState(alarm, mode, actual, 100.0, at, now)
        val fresh = "2026-12-25T12:30:00"
        assertEquals(TrackerState.TRACKING, state("green", "AM", fresh))
        assertEquals(TrackerState.TRACKING, state("grey", "AM", fresh, 106.0)) // exactly 6 degrees
        assertEquals(TrackerState.TRACKING, state("green", "AM", "2026-12-25T12:00:00")) // exactly 60 min
        assertEquals(TrackerState.TRACKING, trackerState("green", "AM", null, null, fresh, now)) // no angles, nothing to judge
        assertEquals(TrackerState.OFFLINE, state("red", "AM", "2026-12-25T11:59:59"))
        assertEquals(TrackerState.OFFLINE, state("green", "AM", null))
        assertEquals(TrackerState.ALARM, state("red", "AM", fresh))
        // planned work explains the angle and the mode, not the tracker's own alarm or its silence
        assertEquals(TrackerState.PLANNED, trackerState("green", "MM", 90.0, 20.0, fresh, now, "confirmed", planned = true))
        assertEquals(TrackerState.ALARM, trackerState("red", "MM", 90.0, 20.0, fresh, now, "confirmed", planned = true))
        assertEquals(TrackerState.ALARM, state("yellow", "AM", fresh))
        for (healthy in listOf(null, "", " ", "none", "Normal", "OK", "white", "BLUE_OK", "grey")) {
            assertEquals(healthy, TrackerState.TRACKING, state(healthy, "AM", fresh))
        }
        assertEquals(TrackerState.MODE, state("white", "No State", fresh))
        assertEquals(TrackerState.ALARM, state("blue", "AM", fresh))
        assertEquals(TrackerState.SUSPECTED, state("green", "AM", fresh, 93.9))    // an old server: a suspicion only
        assertEquals(TrackerState.MODE, state("green", "WM", fresh))
        // The server's verdict decides, in every mode; an alarm or silence still comes first.
        fun judged(stop: String, mode: String = "AM", alarm: String = "green", at: String? = fresh) =
            trackerState(alarm, mode, 60.0, 100.0, at, now, stop)
        assertEquals(TrackerState.STOPPED, judged("confirmed"))
        assertEquals(TrackerState.STOPPED, judged("confirmed", "WM"))
        assertEquals(TrackerState.SUSPECTED, judged("suspected", "SAM"))
        assertEquals(TrackerState.TRACKING, judged("none"))                        // the server's limit, not the phone's 6°
        assertEquals(TrackerState.ALARM, judged("confirmed", alarm = "red"))
        assertEquals(TrackerState.OFFLINE, judged("confirmed", at = null))
        assertEquals("Stopped · off target by 40°", trackerText(TrackerState.STOPPED, "AM", offTarget(60.0, 100.0)))
        assertEquals("Off target · checking the next reading", trackerText(TrackerState.SUSPECTED, "AM"))
        assertEquals("Wind stow", trackerText(TrackerState.MODE, "WM"))
        assertEquals("SAM mode", trackerText(TrackerState.MODE, "SAM"))
        assertEquals("Alarm · AM", trackerText(TrackerState.ALARM, "AM"))
    }

    /** On SCADA NCU 1 TCU 74 is tracker 29: the number is the server's, never made from the TCU. */
    @Test fun trackerNumbersComeFromTheServer() {
        assertEquals(29, trackerNumber("029"))
        assertEquals(7, trackerNumber("Tracker 007"))
        assertNull(trackerNumber(null))
        assertNull(trackerNumber("0"))
        assertEquals("NCU 1 · TCU 74", trackerUnit("NCU_01", "TCU 74"))
        assertEquals("", trackerUnit(null, null))
    }

    @Test fun serverStringStatusWins() {
        assertEquals(StringClass.ZERO, stringClass("disconnected", 0.0, 9.0))
        assertEquals(StringClass.LOW, stringClass("under_observation", 6.0, 9.0))
        assertEquals(StringClass.NORMAL, stringClass("normal", 7.0, 9.0)) // under the median, fine for the server
        assertEquals(StringClass.NODATA, stringClass("offline", null, 9.0))
        assertEquals(StringClass.RESERVE, stringClass("reserve", 0.0, 9.0))
        assertEquals(StringClass.RESERVE, stringClass("normal", 0.0, 9.0, reserve = true))
        assertEquals(StringClass.NODATA, stringClass("disconnected", 0.0, 9.0, commsLost = true))
        assertEquals(StringClass.NORMAL, stringClass("normal", 0.0, 0.0)) // night
        assertEquals(StringClass.NODATA, stringClass("something_new", 2.0, 9.0)) // unknown verdict: not guessed
    }

    @Test fun stringClassesWithoutAServerStatus() {
        val mid = median(listOf(10.0, 10.0, 8.0, 0.0, 10.0))
        assertEquals(10.0, mid!!, 0.0)
        assertEquals(StringClass.NORMAL, stringClass(null, 9.0, mid)) // exactly -10 %
        assertEquals(StringClass.NORMAL, stringClass(null, 12.0, mid))
        assertEquals(StringClass.LOW, stringClass(null, 8.9, mid))
        assertEquals(StringClass.ZERO, stringClass(null, 0.0, mid))
        assertEquals(StringClass.ZERO, stringClass(null, null, mid))
        assertNull(median(emptyList()))
    }

    @Test fun latest() {
        assertEquals(1 to 0.0, latestValue(listOf(5.0, 0.0, null)))
        assertNull(latestValue(listOf(null, null)))
    }

    @Test fun refetchDone() {
        assertTrue(refetchFinished(false, "2026-12-25T13:00:01", now))
        assertFalse(refetchFinished(true, "2026-12-25T13:00:01", now))
        assertFalse(refetchFinished(false, "2026-12-25T12:59:00", now))
        assertFalse(refetchFinished(false, "2026-12-25T13:00:00", now))
        assertFalse(refetchFinished(false, null, now))
        assertFalse(refetchFinished(false, "garbage", now))
        // taken over: its start is unknown, so it is done when it stops
        assertTrue(refetchFinished(false, null, null))
        assertFalse(refetchFinished(true, "2026-12-25T13:00:01", null))
    }

    @Test fun readStatus() {
        val day = now.toLocalDate()
        assertEquals("13:00 · Done", readStatusText("done", "370 trackers read · results.csv · sent", "2026-12-25T13:00:01", day))
        assertEquals("24 Dec 09:05 · Failed", readStatusText("failed", " ", "2026-12-24T09:05:00", day))
        assertEquals("13:00 · No answer from the SCADA PC", readStatusText("expired", "Nessuna risposta", "2026-12-25T13:00:01", day))
        assertEquals("Connecting with SCADA PC", readStatusText("sent", "Inviato al PC impianto", "2026-12-25T13:00:01", day))
        assertEquals("Reading TX2", readStatusText("running", "Reading TX2", "2026-12-25T13:00:01", day))
        assertNull(readStatusText(null, null, null, day))
    }

    @Test fun oddServerFieldsBecomeMissing() {
        val rows = json.decodeFromString(
            ListSerializer(JsonElement.serializer()),
            """[{"tracker_no":"Tracker 070","actual_angle":"n/a","target_angle":null,"mode":{},"extra":1}, 5]""",
        )
        val (first, second) = trackersOf(rows)
        assertEquals(70, first.number)
        assertEquals("70", first.historyKey)
        assertNull(first.actual)
        assertNull(first.target)
        assertNull(first.mode)
        assertNull(second.number)

        val detail = json.decodeFromString(
            InverterDetailDto.serializer(),
            """{"production":{"comms_lost":true},"string_currents":[{"mppt":2,"input_letter":"A","current":null,"status":"offline"},
                {"mppt":1,"input_letter":"B","current":8.5},{"mppt":1,"is_reserve":true,"current":0},null]}""",
        )
        val strings = stringsOf(detail)
        assertTrue(strings.commsLost)
        assertEquals(listOf(1, 1, 2), strings.inputs.map { it.mppt })
        assertEquals("offline", strings.inputs.last().status)
        assertFalse(stringsOf(InverterDetailDto()).commsLost)
    }
}
