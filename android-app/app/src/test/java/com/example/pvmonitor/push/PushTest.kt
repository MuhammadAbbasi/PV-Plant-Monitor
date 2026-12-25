package com.example.pvmonitor.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PushTest {
    private fun data(kind: String, id: String, title: String = "Plant 1 · TX1-03", plant: String = "plant1") =
        mapOf("kind" to kind, "plant" to plant, "alert_id" to id, "title" to title, "body" to "x")

    @Test
    fun recoveryReplacesItsAlertSilently() {
        val alert = pushSpec(data("critical", "A"))
        val recovery = pushSpec(data("recovered", "A", title = "other"))
        assertEquals(alert.id, recovery.id)
        assertEquals("critical", alert.channel)
        assertEquals("recovered", recovery.channel)
    }

    @Test
    fun differentAlertsDiffer() {
        assertNotEquals(pushSpec(data("critical", "A")).id, pushSpec(data("critical", "B")).id)
        assertNotEquals(pushSpec(data("critical", "A")).id, pushSpec(data("critical", "A", plant = "plant2")).id)
    }

    @Test
    fun emptyAlertIdUsesTitleAndBody() {
        fun id(title: String, body: String) = pushSpec(data("critical", "", title) + ("body" to body)).id
        assertEquals("T\nb".hashCode(), id("T", "b"))
        assertEquals(id("T", "b"), id("T", "b"))
        assertNotEquals(id("T", "b"), id("T", "c")) // same title, different bodies
        assertNotEquals(id("T", "b"), id("U", "b"))
    }

    @Test
    fun missingKeysAreSafe() {
        val empty = pushSpec(emptyMap())
        assertEquals(PushSpec("critical", "Plant alert\n".hashCode(), "Plant alert", ""), empty)
        assertEquals("Alert recovered", pushSpec(mapOf("kind" to "recovered")).title)
        assertEquals("critical", pushSpec(mapOf("kind" to "something new")).channel)
    }
}
