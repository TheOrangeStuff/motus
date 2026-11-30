package net.motus.shared

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Per-trip summary metrics, computed from raw samples. The server runs this when a
 * trip ends (and again if late data arrives); the app can run it for a local preview.
 */
object Metrics {
    private const val MAX_GAP_MS = 5_000L
    private const val GASOLINE_G_PER_L = 745.0
    private const val STOICH_AFR = 14.7

    private class Series(val t: LongArray, val v: DoubleArray) {
        val size get() = t.size
        /** Last value at or before time [at], or null. */
        fun at(at: Long): Double? {
            var lo = 0; var hi = t.size - 1; var ans = -1
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                if (t[mid] <= at) { ans = mid; lo = mid + 1 } else hi = mid - 1
            }
            return if (ans >= 0 && at - t[ans] <= MAX_GAP_MS) v[ans] else null
        }
    }

    private fun group(samples: List<Sample>): Map<String, Series> =
        samples.groupBy { it.k }.mapValues { (_, l) ->
            val s = l.sortedBy { it.t }
            Series(LongArray(s.size) { s[it].t }, DoubleArray(s.size) { s[it].v })
        }

    private fun List<Double>.median(): Double? =
        if (isEmpty()) null else sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }

    private fun List<Double>.avgOrNull(min: Int = 3): Double? = if (size < min) null else average()

    /** Integrates rate-per-hour values (km/h, L/h) or per-second values over time. */
    private fun integrate(s: Series, perSecond: Boolean): Double {
        var total = 0.0
        for (i in 1 until s.size) {
            val dt = s.t[i] - s.t[i - 1]
            if (dt <= 0 || dt > MAX_GAP_MS) continue
            val v = (s.v[i] + s.v[i - 1]) / 2
            total += if (perSecond) v * dt / 1000.0 else v * dt / 3_600_000.0
        }
        return total
    }

    private fun haversineKm(a: GpsPoint, b: GpsPoint): Double {
        val r = 6371.0
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val h = sin(dLat / 2).pow(2) + cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2).pow(2)
        return 2 * r * asin(sqrt(h))
    }

    /** Count crossings of [threshold] volts, with a small hysteresis band against noise. */
    private fun crossings(s: Series, windows: List<LongRange>, threshold: Double = 0.45, band: Double = 0.05): Int {
        var n = 0
        for (w in windows) {
            var state = 0
            for (i in 0 until s.size) {
                if (s.t[i] !in w) continue
                val v = s.v[i]
                val now = when { v > threshold + band -> 1; v < threshold - band -> -1; else -> state }
                if (state != 0 && now != state) n++
                state = now
            }
        }
        return n
    }

    fun summarize(samples: List<Sample>, gps: List<GpsPoint>, startedAt: Long, endedAt: Long?): TripSummary {
        if (samples.isEmpty() && gps.isEmpty()) return TripSummary()
        val s = group(samples)
        val rpm = s["rpm"]; val speed = s["speed"]; val load = s["load"]
        val coolant = s["coolant"]; val batt = s["batt"]

        val first = minOf(samples.minOfOrNull { it.t } ?: Long.MAX_VALUE, gps.minOfOrNull { it.t } ?: Long.MAX_VALUE)
        val last = maxOf(samples.maxOfOrNull { it.t } ?: 0L, gps.maxOfOrNull { it.t } ?: 0L)
        val durationS = ((endedAt ?: last) - minOf(startedAt, first)).coerceAtLeast(0) / 1000.0

        // Engine on/idle time from RPM samples.
        var engineOnMs = 0L; var idleMs = 0L; var movingMs = 0L
        if (rpm != null) for (i in 1 until rpm.size) {
            val dt = rpm.t[i] - rpm.t[i - 1]
            if (dt <= 0 || dt > MAX_GAP_MS || rpm.v[i] < 300) continue
            engineOnMs += dt
            val sp = speed?.at(rpm.t[i]) ?: continue
            if (sp < 2) idleMs += dt else movingMs += dt
        }

        val distanceKm = when {
            speed != null && speed.size > 1 -> integrate(speed, perSecond = false)
            gps.size > 1 -> gps.sortedBy { it.t }.zipWithNext().filter { (a, b) ->
                b.t - a.t in 1..MAX_GAP_MS * 2 && (a.acc ?: 0f) < 50 && (b.acc ?: 0f) < 50
            }.sumOf { (a, b) -> haversineKm(a, b) }
            else -> 0.0
        }

        val fuelL = when {
            s["fuelRate"]?.let { it.size > 1 } == true -> integrate(s["fuelRate"]!!, perSecond = false)
            s["maf"]?.let { it.size > 1 } == true -> integrate(s["maf"]!!, perSecond = true) / STOICH_AFR / GASOLINE_G_PER_L
            else -> null
        }

        // Battery: resting before the engine starts, minimum during cranking, charging while running.
        val engineStart = rpm?.let { r -> (0 until r.size).firstOrNull { r.v[it] >= 400 }?.let { r.t[it] } }
        var restV: Double? = null; var crankMinV: Double? = null; var runV: Double? = null
        if (batt != null) {
            val before = (0 until batt.size).filter { engineStart == null || batt.t[it] < engineStart - 1500 }
            restV = before.map { batt.v[it] }.median()
            if (engineStart != null) {
                crankMinV = (0 until batt.size).filter { batt.t[it] in (engineStart - 4000)..(engineStart + 1500) }
                    .minOfOrNull { batt.v[it] }
                runV = (0 until batt.size).filter { batt.t[it] > engineStart + 60_000 && (rpm.at(batt.t[it]) ?: 0.0) > 500 }
                    .map { batt.v[it] }.median()
            }
        }

        // Warm-up: from a cold start (<50 °C) to 80 °C.
        var warmupS: Double? = null
        val startCoolant = coolant?.takeIf { it.size > 0 }?.v?.get(0)
        if (coolant != null && startCoolant != null && startCoolant < 50) {
            val i = (0 until coolant.size).firstOrNull { coolant.v[it] >= 80 }
            if (i != null) warmupS = (coolant.t[i] - coolant.t[0]) / 1000.0
        }

        // Fuel trims and timing by operating state, warm engine only (closed loop).
        val buckets = mapOf("idle" to Pair(mutableListOf<Double>(), mutableListOf<Double>()),
            "cruise" to Pair(mutableListOf(), mutableListOf()), "load" to Pair(mutableListOf(), mutableListOf()))
        val timingIdle = mutableListOf<Double>()
        fun stateAt(t: Long): String? {
            val c = coolant?.at(t) ?: coolant?.let { if (it.size > 0 && t >= it.t[it.size - 1]) it.v[it.size - 1] else null }
            if (c == null || c < 70) return null
            val r = rpm?.at(t) ?: return null
            val sp = speed?.at(t) ?: return null
            val l = load?.at(t)
            return when {
                r in 400.0..1100.0 && sp < 2 -> "idle"
                l != null && l >= 60 -> "load"
                sp > 50 && (l == null || l < 60) -> "cruise"
                else -> null
            }
        }
        s["stft1"]?.let { st -> for (i in 0 until st.size) stateAt(st.t[i])?.let { buckets[it]!!.first += st.v[i] } }
        s["ltft1"]?.let { lt -> for (i in 0 until lt.size) stateAt(lt.t[i])?.let { buckets[it]!!.second += lt.v[i] } }
        s["timing"]?.let { tm -> for (i in 0 until tm.size) if (stateAt(tm.t[i]) == "idle") timingIdle += tm.v[i] }

        // Catalyst: rear vs front O2 switching during warm cruise. Low ratio = healthy cat.
        var catRatio: Double? = null; var frontPerMin: Double? = null
        val o2f = s["o2s1"]; val o2r = s["o2s2"]
        if (o2f != null && o2r != null && speed != null) {
            val windows = mutableListOf<LongRange>()
            var winStart: Long? = null
            for (i in 0 until speed.size) {
                val cruising = stateAt(speed.t[i]) == "cruise"
                if (cruising && winStart == null) winStart = speed.t[i]
                if (!cruising && winStart != null) { windows += winStart..speed.t[i]; winStart = null }
            }
            winStart?.let { windows += it..speed.t[speed.size - 1] }
            val f = crossings(o2f, windows)
            val r = crossings(o2r, windows)
            val minutes = windows.sumOf { it.last - it.first } / 60_000.0
            if (f >= 10) catRatio = r.toDouble() / f
            if (minutes > 0.5) frontPerMin = f / minutes
        }

        val moving = speed?.let { sp -> (0 until sp.size).map { sp.v[it] }.filter { it > 2 } }.orEmpty()
        return TripSummary(
            durationS = durationS,
            engineOnS = engineOnMs / 1000.0,
            distanceKm = distanceKm,
            idleFrac = if (engineOnMs > 30_000) idleMs.toDouble() / engineOnMs else null,
            avgMovingKmh = moving.avgOrNull(),
            maxKmh = speed?.v?.maxOrNull(),
            maxRpm = rpm?.v?.maxOrNull(),
            fuelL = fuelL,
            lPer100km = if (fuelL != null && distanceKm > 1.0) fuelL * 100 / distanceKm else null,
            restV = restV, crankMinV = crankMinV, runV = runV,
            startCoolantC = startCoolant,
            maxCoolantC = coolant?.v?.maxOrNull(),
            warmupS = warmupS,
            ambientC = (s["ambient"] ?: s["iat"])?.takeIf { it.size > 0 }?.v?.get(0),
            stftIdle = buckets["idle"]!!.first.avgOrNull(),
            ltftIdle = buckets["idle"]!!.second.avgOrNull(),
            stftCruise = buckets["cruise"]!!.first.avgOrNull(),
            ltftCruise = buckets["cruise"]!!.second.avgOrNull(),
            stftLoad = buckets["load"]!!.first.avgOrNull(),
            ltftLoad = buckets["load"]!!.second.avgOrNull(),
            timingIdle = timingIdle.avgOrNull(),
            catRatio = catRatio,
            o2FrontSwitchesPerMin = frontPerMin,
            sampleCount = samples.size,
        )
    }

    /** km/h → mph and L/100 km → US mpg, for display. */
    fun mph(kmh: Double) = kmh * 0.621371
    fun mpg(lPer100: Double) = if (abs(lPer100) < 1e-6) 0.0 else 235.215 / lPer100
}
