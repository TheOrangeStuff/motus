package net.motus.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.motus.shared.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class ApiException(val code: Int, message: String) : Exception(message)

class Api(private val prefs: Prefs) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
    private val jsonType = "application/json".toMediaType()

    private suspend fun <T> call(method: String, path: String, body: String?, out: KSerializer<T>?): T? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(prefs.serverUrl + path)
            .method(method, body?.toRequestBody(jsonType) ?: if (method == "POST" || method == "PUT") "".toRequestBody(jsonType) else null)
            .apply { prefs.token?.let { header("Authorization", "Bearer $it") } }
            .header("User-Agent", "Motus-Android")
            .build()
        http.newCall(req).execute().use { res ->
            val text = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                val msg = runCatching { MotusJson.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()
                throw ApiException(res.code, msg ?: "HTTP ${res.code}")
            }
            out?.let { MotusJson.decodeFromString(it, text) }
        }
    }

    private suspend fun <B, T> post(path: String, body: B, inSer: KSerializer<B>, out: KSerializer<T>?): T? =
        call("POST", path, MotusJson.encodeToString(inSer, body), out)

    suspend fun login(server: String, user: String, pw: String, device: String): LoginResponse {
        prefs.serverUrl = server
        prefs.token = null
        return post("/api/auth/login", LoginRequest(user, pw, device), LoginRequest.serializer(), LoginResponse.serializer())!!
    }

    suspend fun logout() { runCatching { call<Unit>("POST", "/api/auth/logout", null, null) } }

    suspend fun vehicles(): List<VehicleDto> = call("GET", "/api/vehicles", null, ListSerializer(VehicleDto.serializer()))!!

    suspend fun createVehicle(v: VehicleDto): VehicleDto = post("/api/vehicles", v, VehicleDto.serializer(), VehicleDto.serializer())!!

    suspend fun updateVehicle(v: VehicleDto): VehicleDto =
        call("PUT", "/api/vehicles/${v.id}", MotusJson.encodeToString(VehicleDto.serializer(), v), VehicleDto.serializer())!!

    suspend fun events(vehicleId: Long): List<EventDto> =
        call("GET", "/api/vehicles/$vehicleId/events", null, ListSerializer(EventDto.serializer()))!!

    suspend fun maintenance(vehicleId: Long): List<MaintenanceItem> =
        call("GET", "/api/vehicles/$vehicleId/maintenance", null, ListSerializer(MaintenanceItem.serializer()))!!

    /** Raw POST of an already-serialized body, used by the upload queue. */
    suspend fun postRaw(path: String, json: String) { call<Unit>("POST", path, json, null) }
    suspend fun putRaw(path: String, json: String) { call<Unit>("PUT", path, json, null) }
}
