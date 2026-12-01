package net.motus.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

val MotusJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable data class LoginRequest(val username: String, val password: String, val deviceName: String = "")
@Serializable data class LoginResponse(val token: String, val user: UserDto)
@Serializable data class UserDto(val id: Long, val username: String, val displayName: String, val isAdmin: Boolean)
@Serializable data class NewUser(val username: String, val password: String, val displayName: String = "", val isAdmin: Boolean = false)
@Serializable data class PasswordChange(val current: String, val new: String)

@Serializable
data class VehicleDto(
    val id: Long = 0,
    val name: String,
    val make: String = "",
    val model: String = "",
    val year: Int? = null,
    val vin: String? = null,
    /** Bluetooth MAC of the adapter that normally lives in this car. */
    val adapterMac: String? = null,
    val displacementL: Double? = null,
    val tankL: Double? = null,
    /** Odometer reading the user last confirmed, km. */
    val odometerKm: Double? = null,
    val notes: String = "",
    /** When [odometerKm] was confirmed. A PUT changes the odometer only when this is newer than the stored one. */
    val odometerConfirmedAt: Long? = null,
    /** Server-computed: the latest reading (confirmed, logged or from the car) plus trip distance since. Read-only. */
    val odometerEstKm: Double? = null,
    /** Server-computed: when and how the reading behind [odometerEstKm] was taken ("confirmed", "log", "car"). */
    val odometerAnchorAt: Long? = null,
    val odometerAnchorSource: String? = null,
    /** Server-computed: trip distance added since that reading. */
    val kmSinceAnchor: Double? = null,
)

/** Changes to a trip's driver and/or car. */
@Serializable data class TripEdit(val userId: Long? = null, val vehicleId: Long? = null)

/** Admin edit of a user. [password] is set only when it should change. */
@Serializable data class UserEdit(val username: String, val displayName: String, val isAdmin: Boolean, val password: String? = null)

/**
 * A recurring maintenance task for one vehicle, due every [intervalKm] and/or [intervalDays].
 * Status fields are computed by the server from the last time it was done and the estimated odometer.
 */
@Serializable
data class MaintenanceItem(
    val id: Long = 0,
    val vehicleId: Long = 0,
    val name: String,
    val intervalKm: Double? = null,
    val intervalDays: Int? = null,
    val lastKm: Double? = null,
    val lastAt: Long? = null,
    val notes: String = "",
    /** "ok", "soon", "due" or "unknown" (never recorded as done). */
    val status: String = "unknown",
    val dueKm: Double? = null,
    val dueAt: Long? = null,
    val remainingKm: Double? = null,
    val remainingDays: Double? = null,
)

/** "Mark done": logs a maintenance entry and restarts the item's interval. */
@Serializable data class MaintenanceDone(val t: Long, val odometerKm: Double? = null, val cost: Double? = null, val notes: String = "")

@Serializable
data class Sample(val t: Long, val k: String, val v: Double)

@Serializable
data class GpsPoint(
    val t: Long,
    val lat: Double,
    val lon: Double,
    val alt: Double? = null,
    val speed: Float? = null,
    val acc: Float? = null,
)

/** Created by the app when a drive begins. [id] is a UUID chosen by the app. */
@Serializable
data class TripStart(
    val id: String,
    val vehicleId: Long,
    val startedAt: Long,
    val protocol: String? = null,
    val supportedPids: List<Int> = emptyList(),
)

/**
 * One upload from the phone. [seq] increases per trip; the server ignores repeats,
 * so the app can resend a batch after a network failure without duplicating data.
 */
@Serializable
data class DataBatch(
    val tripId: String,
    val seq: Long,
    val samples: List<Sample> = emptyList(),
    val gps: List<GpsPoint> = emptyList(),
    val endedAt: Long? = null,
)

@Serializable
data class TripDto(
    val id: String,
    val vehicleId: Long,
    val userId: Long,
    val driver: String = "",
    val startedAt: Long,
    val endedAt: Long? = null,
    val lastDataAt: Long? = null,
    val protocol: String? = null,
    val summary: TripSummary? = null,
)

/** Things logged by hand or detected by the app (codes seen, battery checks). */
object EventTypes {
    const val FILLUP = "fillup"          // data: liters, price, full (bool), station
    const val REPAIR = "repair"          // data: title, cost, parts
    const val MAINTENANCE = "maintenance" // data: kind (oil, tires, filter, ...), cost
    const val NOTE = "note"              // data: text
    const val DTC = "dtc"                // data: stored[], pending[], mil (bool)
    const val DTC_CLEARED = "dtc_cleared"   // data: requested[], cleared[], remaining[], method, freezeFrame{}, monitorsIncomplete[]
    const val DTC_RETURNED = "dtc_returned" // data: code, clearedAt, days
    const val READY = "ready"               // data: days (since the last clear) — all readiness monitors complete again
    const val CODES_GONE = "codes_gone"     // data: codes[], likely ("cleared elsewhere" | "erased by the car")
}

@Serializable
data class EventDto(
    val id: String,
    val vehicleId: Long,
    val userId: Long? = null,
    val author: String = "",
    val t: Long,
    val type: String,
    val odometerKm: Double? = null,
    val data: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class TripSummary(
    val durationS: Double = 0.0,
    val engineOnS: Double = 0.0,
    val distanceKm: Double = 0.0,
    val idleFrac: Double? = null,
    val avgMovingKmh: Double? = null,
    val maxKmh: Double? = null,
    val maxRpm: Double? = null,
    val fuelL: Double? = null,
    val lPer100km: Double? = null,
    val restV: Double? = null,
    val crankMinV: Double? = null,
    val runV: Double? = null,
    val startCoolantC: Double? = null,
    val maxCoolantC: Double? = null,
    val warmupS: Double? = null,
    val ambientC: Double? = null,
    val stftIdle: Double? = null,
    val ltftIdle: Double? = null,
    val stftCruise: Double? = null,
    val ltftCruise: Double? = null,
    val stftLoad: Double? = null,
    val ltftLoad: Double? = null,
    val timingIdle: Double? = null,
    val catRatio: Double? = null,
    val o2FrontSwitchesPerMin: Double? = null,
    val sampleCount: Int = 0,
)

/** Messages pushed to web dashboards over the live WebSocket. */
@Serializable
data class LiveMessage(
    val type: String, // "data", "trip_start", "trip_end"
    val vehicleId: Long,
    val tripId: String,
    val driver: String = "",
    val samples: List<Sample> = emptyList(),
    val gps: List<GpsPoint> = emptyList(),
)

/** A Claude-written summary of a drive, a week or a month. */
@Serializable
data class InsightDto(
    val id: Long = 0,
    val vehicleId: Long,
    val kind: String, // "drive", "week", "month"
    val periodStart: Long,
    val periodEnd: Long,
    val tripId: String? = null,
    val model: String,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val text: String,
    val createdAt: Long = 0,
)

/** One query sent during a car scan and the adapter's raw reply. */
@Serializable
data class ScanEntry(val section: String, val cmd: String, val header: String? = null, val reply: String, val ms: Long = 0)

/**
 * Everything a car answered during "Scan this car" (read-only queries only).
 * The VIN is never included: its reply is replaced with a placeholder.
 */
@Serializable
data class ScanReport(
    val vehicleId: Long,
    val takenAt: Long,
    val protocol: String,
    val isCan: Boolean,
    val engineRunning: Boolean,
    val appVersion: String = "",
    val entries: List<ScanEntry>,
)

@Serializable
data class ScanInfo(val id: Long, val vehicleId: Long, val takenAt: Long, val protocol: String, val queries: Int, val answered: Int, val by: String = "")
