package com.example.pvmonitor.logic

import com.example.pvmonitor.data.AppInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateTest {
    @Test
    fun onlyANewerCompleteReleaseIsOffered() {
        assertTrue(updateAvailable(2, AppInfo(3, "1.2.0", 100)))
        assertTrue(updateAvailable(2, AppInfo(3, null, 100)))
        assertFalse(updateAvailable(3, AppInfo(3, "1.2.0", 100)))
        assertFalse(updateAvailable(4, AppInfo(3, "1.2.0", 100)))
        assertFalse(updateAvailable(2, AppInfo()))
        assertFalse(updateAvailable(2, AppInfo(3, "1.2.0", null)))
        assertFalse(updateAvailable(2, AppInfo(3, "1.2.0", 0)))
    }

    @Test
    fun checkAgainAfterSixHours() {
        val hour = 60 * 60 * 1000L
        assertTrue(checkDue(null, 0))
        assertFalse(checkDue(hour, 6 * hour))
        assertTrue(checkDue(hour, 7 * hour))
    }
}
