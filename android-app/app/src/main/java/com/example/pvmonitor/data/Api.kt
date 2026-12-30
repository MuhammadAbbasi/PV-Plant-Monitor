package com.example.pvmonitor.data

import com.example.pvmonitor.logic.dedupeAlerts
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink

sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>
    data object Unauthorized : ApiResult<Nothing>
    data class Locked(val message: String) : ApiResult<Nothing>
    data class Failed(val message: String) : ApiResult<Nothing>
}

internal val json = Json {
    ignoreUnknownKeys = true
    isLenient = true // a number where a String is declared decodes
    coerceInputValues = true // a null where a default exists (e.g. "power_kw": null arrays) takes the default
}

/**
 * HTTP status + body -> result. Pure, so it is unit-tested. Only a 401 of the app's own routes means wrong
 * credentials: the web dashboard's routes also answer 401 while the server has this address locked out.
 */
internal fun <T> mapResponse(
    code: Int, body: String, deserializer: DeserializationStrategy<T>, path: String = "api/mobile/",
): ApiResult<T> =
    when {
        code == 401 && path.startsWith("api/mobile/") -> ApiResult.Unauthorized
        code == 401 -> ApiResult.Failed("The server refused the request")
        code == 429 -> ApiResult.Locked(lockMessage(body))
        code == 400 || code == 403 -> ApiResult.Failed(bodyMessage(body) ?: "Server error ($code)")   // the server says why
        code !in 200..299 -> ApiResult.Failed("Server error ($code)")
        else -> try {
            ApiResult.Ok(json.decodeFromString(deserializer, body))
        } catch (e: IllegalArgumentException) { // includes SerializationException
            ApiResult.Failed("Unexpected response from server")
        }
    }

/** The lockout body is {"message": ...} from /login, or FastAPI's {"detail": ...}. */
private fun lockMessage(body: String): String = bodyMessage(body) ?: "Too many attempts. Try again in 5 minutes."

private fun bodyMessage(body: String): String? {
    val fields = try {
        json.decodeFromString(JsonObject.serializer(), body)
    } catch (e: IllegalArgumentException) {
        null
    }
    return listOf("message", "detail")
        .firstNotNullOfOrNull { key -> (fields?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content }
}

private fun <T> ApiResult<T>.discard(): ApiResult<Unit> = when (this) {
    is ApiResult.Ok -> ApiResult.Ok(Unit)
    is ApiResult.Unauthorized -> this
    is ApiResult.Locked -> this
    is ApiResult.Failed -> this
}

/** An empty body OkHttp may not send again by itself after a dropped connection: one tap, one POST. Send it with [Api.freshClient]. */
internal object OnceOnly : RequestBody() {
    override fun contentType() = null
    override fun contentLength() = 0L
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) {}
}

class Api(private val session: Session) {

    suspend fun login(user: String, pass: String): ApiResult<Unit> {
        val result = call("api/mobile/plants", PlantsResponse.serializer(), auth = basicAuth(user, pass))
        if (result is ApiResult.Ok) session.save(user, pass)
        return result.discard()
    }

    suspend fun plants(): ApiResult<PlantsResponse> =
        call("api/mobile/plants", PlantsResponse.serializer())

    suspend fun alerts(plant: String? = null): ApiResult<AlertsResponse> =
        when (val r = call("api/mobile/alerts", AlertsResponse.serializer(), "plant" to plant)) {
            is ApiResult.Ok -> ApiResult.Ok(dedupeAlerts(r.value)) // every screen and the bell see each alert once
            else -> r
        }

    suspend fun chart(plant: String, date: String): ApiResult<ChartResponse> =
        call("api/mobile/chart", ChartResponse.serializer(), "plant" to plant, "date" to date)

    suspend fun energy(plant: String, start: String, end: String): ApiResult<EnergyResponse> =
        call("api/mobile/energy", EnergyResponse.serializer(), "plant" to plant, "start" to start, "end" to end)

    suspend fun heatmap(plant: String, date: String): ApiResult<HeatmapResponse> =
        call("api/mobile/heatmap", HeatmapResponse.serializer(), "plant" to plant, "date" to date)

    suspend fun inverters(plant: String, date: String): ApiResult<InvertersResponse> =
        call("api/mobile/inverters", InvertersResponse.serializer(), "plant" to plant, "date" to date)

    suspend fun map(plant: String): ApiResult<PlantMap> = call("api/mobile/map", PlantMap.serializer(), "plant" to plant)

    suspend fun sensors(plant: String, date: String): ApiResult<SensorsResponse> =
        call("api/mobile/sensors", SensorsResponse.serializer(), "plant" to plant, "date" to date)

    suspend fun registerDevice(token: String): ApiResult<Unit> =
        call("api/mobile/devices", JsonObject.serializer(), method = "POST", body = tokenBody(token)).discard()

    /** [auth] is passed in because log out forgets the credentials before this runs. */
    suspend fun unregisterDevice(token: String, auth: String? = session.basicHeader()): ApiResult<Unit> =
        call("api/mobile/devices", JsonObject.serializer(), method = "DELETE", body = tokenBody(token),
            auth = auth, http = quickClient).discard()

    /** [action]: done, read, later (with [hours]) or reopen; the mark is shared by every phone. */
    suspend fun markAlerts(plant: String, ids: List<String>, action: String, hours: Int? = null): ApiResult<MarkResult> =
        call("api/mobile/alerts/mark", MarkResult.serializer(), "plant" to plant, "ids" to ids.joinToString(","),
            "do" to action, "hours" to hours?.toString(), method = "POST", body = OnceOnly, http = freshClient)

    suspend fun actions(): ApiResult<PlannedActions> = call("api/mobile/actions", PlannedActions.serializer())

    /** [start] and [end] are plant time, 'YYYY-MM-DDTHH:MM'; [alertId] keeps that alert's words with the entry. */
    suspend fun addAction(
        title: String, detail: String, plant: String, start: String?, end: String?, alertId: String?, trackers: IntRange? = null,
        kinds: List<String> = emptyList(), on: Map<String, String> = emptyMap(), assignee: String? = null,
        tasks: List<String> = emptyList(), priority: String? = null, tools: List<String> = emptyList(),
    ): ApiResult<PlannedActions> =
        call("api/mobile/actions", PlannedActions.serializer(), "assignee" to assignee, "title" to title, "detail" to detail, "plant" to plant,
            "start" to start, "end" to end, "alert" to alertId,
            "tfrom" to trackers?.first?.toString(), "tto" to trackers?.last?.toString(),
            "kinds" to kinds.joinToString(",").ifEmpty { null },
            "parts" to on.takeIf { it.isNotEmpty() }?.let { JsonObject(it.mapValues { (_, v) -> kotlinx.serialization.json.JsonPrimitive(v) }).toString() },
            "tools" to tools.takeIf { it.isNotEmpty() }?.let { list -> kotlinx.serialization.json.JsonArray(list.map { kotlinx.serialization.json.JsonPrimitive(it) }).toString() },
            "tasks" to tasks.joinToString(",").ifEmpty { null }, "priority" to priority,
            method = "POST", body = OnceOnly, http = freshClient)

    /** The contract's tasks of that plant with when each is due; no tasks for a plant without a contract. */
    suspend fun contract(plant: String): ApiResult<Contract> = call("api/mobile/contract", Contract.serializer(), "plant" to plant)

    /** Finishes the work with its closing report (found, type, origin, down_from, down_to, cost, tasks, ...). */
    suspend fun closeAction(id: String, report: JsonObject): ApiResult<PlannedActions> =
        call("api/mobile/actions/close", PlannedActions.serializer(), "id" to id, method = "POST", body = jsonBody(report), http = freshClient)

    /** The Word report of finished work, or null when it cannot be had now. */
    suspend fun report(id: String): ByteArray? = bytes("actions/report", "id" to id)

    /** The safety sheet of planned work as a Word file: rules, protective equipment, tools and the checklist of its tasks. */
    suspend fun safety(id: String): ByteArray? = bytes("actions/safety", "id" to id)

    suspend fun setup(): ApiResult<WorkSetup> = call("api/mobile/setup", WorkSetup.serializer())

    /** Admins: replaces the whole setup. */
    suspend fun saveSetup(setup: WorkSetup): ApiResult<WorkSetup> =
        call("api/mobile/setup", WorkSetup.serializer(), method = "POST", http = freshClient,
            body = json.encodeToString(WorkSetup.serializer(), setup).toRequestBody("application/json".toMediaType()))

    /** [action]: done, reopen or delete. */
    suspend fun markAction(id: String, action: String): ApiResult<PlannedActions> =
        call("api/mobile/actions/mark", PlannedActions.serializer(), "id" to id, "do" to action,
            method = "POST", body = OnceOnly, http = freshClient)

    /** Who is signed in and what they may do. */
    suspend fun me(): ApiResult<Me> = call("api/mobile/me", Me.serializer())

    /** Admins: every account. With "plan": the names work can be assigned to. */
    suspend fun people(): ApiResult<People> = call("api/mobile/users", People.serializer())

    /** Admins: creates the account, or changes the fields given (username, name, password, role, perms, disabled). */
    suspend fun savePerson(fields: JsonObject): ApiResult<People> =
        call("api/mobile/users", People.serializer(), method = "POST", body = jsonBody(fields), http = freshClient)

    /** [user] null takes the work back from whoever had it. */
    suspend fun assignAction(id: String, user: String?): ApiResult<PlannedActions> =
        call("api/mobile/actions/assign", PlannedActions.serializer(), "id" to id, "user" to user.orEmpty(),
            method = "POST", body = OnceOnly, http = freshClient)

    suspend fun commentAction(id: String, text: String): ApiResult<PlannedActions> =
        call("api/mobile/actions/comment", PlannedActions.serializer(), "id" to id,
            method = "POST", body = jsonBody(buildJsonObject { put("text", text) }), http = freshClient)

    /** [jpeg] becomes a comment with a photo; [text] is its caption. */
    suspend fun addPhoto(id: String, jpeg: ByteArray, text: String): ApiResult<PlannedActions> =
        call("api/mobile/actions/photo", PlannedActions.serializer(), "id" to id, "text" to text.ifBlank { null },
            method = "POST", body = jpeg.toRequestBody("image/jpeg".toMediaType()), http = freshClient)

    /** The JPEG bytes, or null when it cannot be had now. */
    suspend fun photo(id: String, name: String): ByteArray? = bytes("actions/photo", "id" to id, "name" to name)

    private suspend fun bytes(path: String, vararg query: Pair<String, String>): ByteArray? = withContext(Dispatchers.IO) {
        try {
            val url = "${session.baseUrl}/api/mobile/$path".toHttpUrl().newBuilder()
                .apply { for ((k, v) in query) addQueryParameter(k, v) }.build()
            val request = Request.Builder().url(url)
            session.basicHeader()?.let { request.header("Authorization", it) }
            client.newCall(request.build()).execute().use { if (it.isSuccessful) it.body.bytes() else null }
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    suspend fun refetch(plant: String): ApiResult<RefetchStart> =
        call("api/mobile/refetch", RefetchStart.serializer(), "plant" to plant,
            method = "POST", body = OnceOnly, http = freshClient)

    suspend fun refetchStatus(plant: String): ApiResult<RefetchStatus> =
        call("api/mobile/refetch", RefetchStatus.serializer(), "plant" to plant)

    /** Asks the Plant 1 plant PC for a reading now; [source] is "tracker" or "logger". */
    suspend fun read(source: String): ApiResult<PlantReads> =
        call("api/mobile/read", PlantReads.serializer(), "source" to source,
            method = "POST", body = OnceOnly, http = freshClient)

    suspend fun reads(): ApiResult<PlantReads> = call("api/mobile/read", PlantReads.serializer())

    /** With the server's stopped verdict; a server that does not have that page yet gives the plain list. */
    suspend fun trackers(): ApiResult<List<Tracker>> =
        when (val judged = call("api/mobile/trackers", TrackerRows.serializer())) {
            is ApiResult.Ok -> ApiResult.Ok(trackersOf(judged.value.rows))
            is ApiResult.Failed -> call("api/trackers", ListSerializer(JsonElement.serializer())).map(::trackersOf)
            else -> judged.map { emptyList() }
        }

    /** Large: parsed off the main thread. */
    suspend fun trackerHistory(): ApiResult<TrackerHistory> =
        call("api/trackers/history", TrackerHistoryDto.serializer()).map(::historyOf)

    suspend fun stringHistory(plant: String, inverter: String, date: String): ApiResult<StringHistory> =
        call("api/mobile/strings/history", StringHistory.serializer(), "plant" to plant, "inverter" to inverter, "date" to date)

    suspend fun strings(plant: String, date: String): ApiResult<PlantStrings> =
        call("api/mobile/strings", PlantStringsDto.serializer(), "plant" to plant, "date" to date).map(::plantStringsOf)

    suspend fun inverterStrings(id: String, date: String): ApiResult<InverterStrings> =
        when (val r = call("api/plant/surveyed/inverter", InverterDetailDto.serializer(), "id" to id, "date" to date)) {
            is ApiResult.Ok ->
                if (r.value.error.text != null) ApiResult.Failed("No string data for this inverter")
                else ApiResult.Ok(stringsOf(r.value))
            is ApiResult.Failed -> r
            is ApiResult.Locked -> r
            ApiResult.Unauthorized -> ApiResult.Unauthorized
        }

    suspend fun appInfo(): ApiResult<AppInfo> = call("api/mobile/app", AppInfo.serializer())

    /**
     * Streams the release APK into [target]; true only when exactly [size] bytes arrived. Anything else, a
     * cancellation included, leaves no file behind.
     */
    suspend fun downloadApk(target: File, size: Long, onProgress: (done: Long) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            var complete = false
            try {
                val request = Request.Builder().url("${session.baseUrl}/api/mobile/app/apk")
                session.basicHeader()?.let { request.header("Authorization", it) }
                val call = downloadClient.newCall(request.build())
                // A blocked read does not notice a cancelled coroutine: closing the call does.
                val canceller = launch { try { awaitCancellation() } finally { call.cancel() } }
                try {
                    call.execute().use { response ->
                        val length = response.body.contentLength() // -1: not stated
                        if (response.isSuccessful && (length < 0 || length == size)) {
                            target.parentFile?.mkdirs()
                            var done = 0L
                            target.outputStream().use { out ->
                                val input = response.body.byteStream()
                                val buffer = ByteArray(64 * 1024)
                                while (done <= size) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    out.write(buffer, 0, n)
                                    done += n
                                    ensureActive()
                                    onProgress(done)
                                }
                            }
                            complete = done == size
                        }
                    }
                } finally {
                    canceller.cancel()
                }
            } catch (e: IOException) {
                ensureActive() // our own cancel closed the call: report it as a cancellation
            } catch (e: IllegalArgumentException) { // bad server address
            } finally {
                if (!complete || !isActive) target.delete()
            }
            complete
        }

    suspend fun linkStatus(): ApiResult<LinkStatus> = call("api/link_status", LinkStatus.serializer())

    suspend fun vcomStatus(): ApiResult<VcomStatus> = call("api/vcom/status", VcomStatus.serializer())

    suspend fun loggerFeed(): ApiResult<LoggerFeed> = call("api/power_limit", LoggerFeed.serializer())

    private suspend fun <T, R> ApiResult<T>.map(transform: (T) -> R): ApiResult<R> = when (this) {
        is ApiResult.Ok -> ApiResult.Ok(withContext(Dispatchers.Default) { transform(value) })
        is ApiResult.Unauthorized -> this
        is ApiResult.Locked -> this
        is ApiResult.Failed -> this
    }

    /** GET of any server route; [path] may carry its own query string. */
    suspend fun <T> getRaw(path: String, deserializer: DeserializationStrategy<T>): ApiResult<T> =
        call(path.trimStart('/'), deserializer)

    private fun tokenBody(token: String): RequestBody = jsonBody(buildJsonObject { put("token", token) })

    private fun jsonBody(fields: JsonObject): RequestBody = fields.toString().toRequestBody("application/json".toMediaType())

    private suspend fun <T> call(
        path: String,
        deserializer: DeserializationStrategy<T>,
        vararg query: Pair<String, String?>,
        method: String = "GET",
        body: RequestBody? = null,
        auth: String? = session.basicHeader(),
        http: OkHttpClient = client,
    ): ApiResult<T> = withContext(Dispatchers.IO) {
        try {
            val url = "${session.baseUrl}/$path".toHttpUrl().newBuilder()
            for ((name, value) in query) if (value != null) url.addQueryParameter(name, value)
            val request = Request.Builder().url(url.build()).method(method, body)
            if (auth != null) request.header("Authorization", auth)
            http.newCall(request.build()).execute().use { response ->
                mapResponse(response.code, response.body.string(), deserializer, path)
            }
        } catch (e: IOException) {
            ApiResult.Failed("Can't reach the server")
        } catch (e: IllegalArgumentException) {
            ApiResult.Failed("Invalid server address")
        }
    }

    internal companion object {
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
        /** The APK takes as long as it takes; a stalled connection still ends at the read timeout. */
        val downloadClient = client.newBuilder().callTimeout(0, TimeUnit.SECONDS).build()
        val quickClient = client.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()

        /** Never reuses a connection: a pooled one may already be closed by the server, and [OnceOnly] can't retry. */
        val freshClient = client.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
    }
}
