package com.example.pvmonitor.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import okhttp3.Request

class ApiTest {
    private fun plants(code: Int, body: String) = mapResponse(code, body, PlantsResponse.serializer())

    @Test
    fun statusMapping() {
        assertEquals(ApiResult.Unauthorized, plants(401, ""))
        assertEquals(ApiResult.Locked("Wait"), plants(429, """{"status":"error","message":"Wait"}"""))
        assertEquals(ApiResult.Locked("Slow"), plants(429, """{"detail":"Slow"}"""))
        val fallback = ApiResult.Locked("Too many attempts. Try again in 5 minutes.")
        assertEquals(fallback, plants(429, "<html>"))
        assertEquals(fallback, plants(429, """{"message":null}"""))
        assertTrue(plants(404, """{"detail":"Not Found"}""") is ApiResult.Failed)
        assertTrue(plants(200, "<html>portal</html>") is ApiResult.Failed)
        assertTrue(plants(200, "{}") is ApiResult.Failed)
    }

    /** The web dashboard's routes answer 401 during a lockout too: that must not sign the phone out. */
    @Test
    fun only401OfAMobileRouteIsUnauthorized() {
        fun at(path: String) = mapResponse(401, "", PlantsResponse.serializer(), path)
        assertEquals(ApiResult.Unauthorized, at("api/mobile/plants"))
        for (path in listOf("api/power_limit", "api/plant/surveyed/inverter", "api/trackers/history", "api/trackers")) {
            assertEquals(ApiResult.Failed("The server refused the request"), at(path))
        }
    }

    @Test
    fun numbersWhereTextIsDeclared() {
        val body = """{"active":[{"id":7,"plant":"plant1","inverter":3,"type":5,"severity":"red","message":1.5}],"history":[]}"""
        val alert = (mapResponse(200, body, AlertsResponse.serializer()) as ApiResult.Ok).value.active.single()
        assertEquals(listOf("7", "3", "5", "1.5"), listOf(alert.id, alert.inverter, alert.type, alert.message))
        assertNull(alert.tripTime)
    }

    @Test
    fun missingNullAndUnknownFields() {
        val ok = plants(200, """{"plants":[{"id":"plant1","power_kw":null,"extra":1}]}""") as ApiResult.Ok
        val plant = ok.value.plants.single()
        assertNull(plant.powerKw)
        assertEquals("nodata", plant.state)
        val chart = mapResponse(200, """{"power_kw":null,"state":"nodata"}""", ChartResponse.serializer())
        assertTrue((chart as ApiResult.Ok).value.powerKw.isEmpty())
    }

    /** The server drops each connection after its answer without saying so. The POST must arrive, and only once. */
    @Test
    fun refetchPostArrivesOnce() {
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
            thread(isDaemon = true) {
                try {
                    while (true) server.accept().use { socket ->
                        val lines = socket.getInputStream().bufferedReader()
                        val head = generateSequence { lines.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        if (head.isNotEmpty()) seen += head.first().substringBefore(' ')
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".toByteArray())
                    }
                } catch (_: java.io.IOException) { // the test closed the server
                }
            }
            val url = Request.Builder().url("http://127.0.0.1:${server.localPort}/")
            val post = url.build().newBuilder().post(OnceOnly).build()
            Api.freshClient.newCall(url.build()).execute().use { it.body.string() }
            repeat(2) { Api.freshClient.newCall(post).execute().use { assertEquals(200, it.code) } }
            assertEquals(listOf("GET", "POST", "POST"), seen.toList())
        }
    }

    @Test
    fun serverAddress() {
        assertEquals("https://example.com", normalizeBaseUrl("  "))
        assertEquals("https://example.org", normalizeBaseUrl(" example.org/ "))
        assertEquals("https://example.org", normalizeBaseUrl("https://example.org"))
    }
}
