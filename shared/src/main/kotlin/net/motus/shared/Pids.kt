package net.motus.shared

/** How often a PID is polled relative to the fast loop. */
enum class Rate(val every: Int) { FAST(1), MEDIUM(4), SLOW(15) }

/**
 * A standard SAE J1979 mode-01 PID.
 * [key] is the short, stable name used everywhere (local DB, API, server, charts).
 */
class PidDef(
    val pid: Int,
    val key: String,
    val label: String,
    val unit: String,
    val minBytes: Int,
    val rate: Rate,
    val decode: (IntArray) -> Double,
)

object Pids {
    private fun a(b: IntArray) = b[0].toDouble()
    private fun ab(b: IntArray) = (b[0] * 256 + b[1]).toDouble()
    private fun pct(b: IntArray) = b[0] * 100.0 / 255.0
    private fun trim(b: IntArray) = (b[0] - 128) * 100.0 / 128.0
    private fun temp(b: IntArray) = b[0] - 40.0
    private fun lambda(b: IntArray) = ab(b) * 2.0 / 65536.0

    val all: List<PidDef> = listOf(
        PidDef(0x04, "load", "Engine load", "%", 1, Rate.FAST, ::pct),
        PidDef(0x05, "coolant", "Coolant temp", "°C", 1, Rate.SLOW, ::temp),
        PidDef(0x06, "stft1", "Short fuel trim B1", "%", 1, Rate.FAST, ::trim),
        PidDef(0x07, "ltft1", "Long fuel trim B1", "%", 1, Rate.MEDIUM, ::trim),
        PidDef(0x08, "stft2", "Short fuel trim B2", "%", 1, Rate.FAST, ::trim),
        PidDef(0x09, "ltft2", "Long fuel trim B2", "%", 1, Rate.MEDIUM, ::trim),
        PidDef(0x0B, "map", "Intake pressure", "kPa", 1, Rate.FAST, ::a),
        PidDef(0x0C, "rpm", "Engine RPM", "rpm", 2, Rate.FAST) { ab(it) / 4.0 },
        PidDef(0x0D, "speed", "Speed", "km/h", 1, Rate.FAST, ::a),
        PidDef(0x0E, "timing", "Timing advance", "°", 1, Rate.MEDIUM) { it[0] / 2.0 - 64.0 },
        PidDef(0x0F, "iat", "Intake air temp", "°C", 1, Rate.SLOW, ::temp),
        PidDef(0x10, "maf", "Mass airflow", "g/s", 2, Rate.FAST) { ab(it) / 100.0 },
        PidDef(0x11, "throttle", "Throttle", "%", 1, Rate.FAST, ::pct),
        PidDef(0x14, "o2s1", "O2 B1S1 (front)", "V", 1, Rate.FAST) { it[0] / 200.0 },
        PidDef(0x15, "o2s2", "O2 B1S2 (rear)", "V", 1, Rate.FAST) { it[0] / 200.0 },
        PidDef(0x1F, "runtime", "Run time", "s", 2, Rate.SLOW, ::ab),
        PidDef(0x21, "distMil", "Distance with MIL on", "km", 2, Rate.SLOW, ::ab),
        PidDef(0x24, "lambda1", "Wideband O2 B1S1 λ", "λ", 4, Rate.FAST, ::lambda),
        PidDef(0x2F, "fuel", "Fuel level", "%", 1, Rate.SLOW, ::pct),
        PidDef(0x31, "distClr", "Distance since codes cleared", "km", 2, Rate.SLOW, ::ab),
        PidDef(0x33, "baro", "Barometric pressure", "kPa", 1, Rate.SLOW, ::a),
        PidDef(0x34, "lambda1", "Wideband O2 B1S1 λ", "λ", 4, Rate.FAST, ::lambda),
        PidDef(0x3C, "catTemp", "Catalyst temp B1S1", "°C", 2, Rate.SLOW) { ab(it) / 10.0 - 40.0 },
        PidDef(0x42, "ecuV", "Control module voltage", "V", 2, Rate.SLOW) { ab(it) / 1000.0 },
        PidDef(0x43, "absLoad", "Absolute load", "%", 2, Rate.MEDIUM) { ab(it) * 100.0 / 255.0 },
        PidDef(0x44, "cmdLambda", "Commanded λ", "λ", 2, Rate.MEDIUM, ::lambda),
        PidDef(0x46, "ambient", "Ambient temp", "°C", 1, Rate.SLOW, ::temp),
        PidDef(0x49, "pedal", "Accelerator pedal", "%", 1, Rate.MEDIUM, ::pct),
        PidDef(0x4E, "timeClr", "Engine time since codes cleared", "min", 2, Rate.SLOW, ::ab),
        PidDef(0x5C, "oilTemp", "Oil temp", "°C", 1, Rate.SLOW, ::temp),
        PidDef(0x5E, "fuelRate", "Fuel rate", "L/h", 2, Rate.MEDIUM) { ab(it) / 20.0 },
        PidDef(0xA6, "odometer", "Odometer", "km", 4, Rate.SLOW) {
            ((it[0].toLong() shl 24) or (it[1].toLong() shl 16) or (it[2].toLong() shl 8) or it[3].toLong()) / 10.0
        },
    )

    val byPid: Map<Int, PidDef> = all.associateBy { it.pid }

    /** Values that don't come from mode 01 PIDs. */
    val extraKeys = mapOf(
        "batt" to ("Battery (adapter)" to "V"),
    )

    /** key -> (label, unit), for the UI and the web dashboard. */
    val meta: Map<String, Pair<String, String>> =
        all.associate { it.key to (it.label to it.unit) } + extraKeys

    /**
     * Pick which PIDs to poll. When a car supports both wideband PIDs (0x24 and 0x34),
     * only one is kept so the key "lambda1" isn't polled twice.
     */
    fun plan(supported: Set<Int>): List<PidDef> {
        val chosen = all.filter { it.pid in supported }.toMutableList()
        if (0x24 in supported && 0x34 in supported) chosen.removeAll { it.pid == 0x34 }
        return chosen
    }
}
