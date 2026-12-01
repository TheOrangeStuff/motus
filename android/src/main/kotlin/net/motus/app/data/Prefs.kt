package net.motus.app.data

import android.content.Context
import kotlinx.serialization.builtins.ListSerializer
import net.motus.shared.MotusJson
import net.motus.shared.UserDto
import net.motus.shared.VehicleDto

class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("motus", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = p.getString("server", DEFAULT_SERVER)!!
        set(v) = p.edit().putString("server", v.trim().trimEnd('/')).apply()

    var token: String?
        get() = p.getString("token", null)
        set(v) = p.edit().putString("token", v).apply()

    var user: UserDto?
        get() = p.getString("user", null)?.let { runCatching { MotusJson.decodeFromString(UserDto.serializer(), it) }.getOrNull() }
        set(v) = p.edit().putString("user", v?.let { MotusJson.encodeToString(UserDto.serializer(), it) }).apply()

    var vehicles: List<VehicleDto>
        get() = p.getString("vehicles", null)?.let {
            runCatching { MotusJson.decodeFromString(ListSerializer(VehicleDto.serializer()), it) }.getOrNull()
        } ?: emptyList()
        set(v) = p.edit().putString("vehicles", MotusJson.encodeToString(ListSerializer(VehicleDto.serializer()), v)).apply()

    var vehicleId: Long
        get() = p.getLong("vehicle", -1)
        set(v) = p.edit().putLong("vehicle", v).apply()

    /** Bluetooth MAC of the chosen adapter, or [DEMO_ADAPTER]. */
    var adapter: String?
        get() = p.getString("adapter", null)
        set(v) = p.edit().putString("adapter", v).apply()

    /** Whether the location prompt has been shown before (after two refusals Android stops showing it). */
    var askedGps: Boolean
        get() = p.getBoolean("askedGps", false)
        set(v) = p.edit().putBoolean("askedGps", v).apply()

    var dynamicColor: Boolean
        get() = p.getBoolean("dynamicColor", false)
        set(v) = p.edit().putBoolean("dynamicColor", v).apply()

    var pureBlack: Boolean
        get() = p.getBoolean("pureBlack", false)
        set(v) = p.edit().putBoolean("pureBlack", v).apply()

    /** versionCode whose "What's new" the user has seen; 0 on a fresh install. */
    var seenVersionCode: Int
        get() = p.getInt("seenVersionCode", 0)
        set(v) = p.edit().putInt("seenVersionCode", v).apply()

    var usUnits: Boolean
        get() = p.getBoolean("us", true)
        set(v) = p.edit().putBoolean("us", v).apply()

    /** Last trouble codes seen per vehicle, so a "dtc" log entry is only made when they change. */
    fun lastDtcs(vehicleId: Long): String? = p.getString("dtc_$vehicleId", null)
    fun setLastDtcs(vehicleId: Long, v: String) = p.edit().putString("dtc_$vehicleId", v).apply()

    fun getString(k: String): String? = p.getString(k, null)
    fun putString(k: String, v: String) = p.edit().putString(k, v).apply()

    /** Codes cleared with Mōtus that are being watched for a comeback: code -> cleared time. */
    fun clearedCodes(vehicleId: Long): Map<String, Long> = p.getString("cleared_$vehicleId", "")!!
        .split(",").mapNotNull { e -> e.split("@").takeIf { it.size == 2 }?.let { it[0] to (it[1].toLongOrNull() ?: 0L) } }.toMap()
    fun setClearedCodes(vehicleId: Long, m: Map<String, Long>) =
        p.edit().putString("cleared_$vehicleId", m.entries.joinToString(",") { "${it.key}@${it.value}" }).apply()

    /** When codes were last cleared, while waiting for all readiness monitors to complete again (0 = not waiting). */
    fun awaitingReadySince(vehicleId: Long): Long = p.getLong("ready_$vehicleId", 0)
    fun setAwaitingReadySince(vehicleId: Long, t: Long) = p.edit().putLong("ready_$vehicleId", t).apply()

    /** Watch in the background and start recording by itself when the engine starts. */
    var autoStart: Boolean
        get() = p.getBoolean("autoStart", true)
        set(v) = p.edit().putBoolean("autoStart", v).apply()

    /** When a maintenance reminder was last shown for an item ("<id>:<status>" -> time). */
    fun maintenanceNotifiedAt(key: String): Long = p.getLong("mnt_$key", 0)
    fun setMaintenanceNotifiedAt(key: String, t: Long) = p.edit().putLong("mnt_$key", t).apply()
    var maintenanceCheckedAt: Long
        get() = p.getLong("mntChecked", 0)
        set(v) = p.edit().putLong("mntChecked", v).apply()

    fun signOut() = p.edit().remove("token").remove("user").apply()

    companion object {
        const val DEFAULT_SERVER = "https://"
        const val DEMO_ADAPTER = "DEMO"
    }
}
