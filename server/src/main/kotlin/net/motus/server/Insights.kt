package net.motus.server

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.MessageCreateParams
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import net.motus.shared.*
import org.slf4j.LoggerFactory
import java.time.*
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * Plain-English summaries of a drive, a week or a month, written by Claude from
 * per-trip summary numbers only. What leaves the server is built in [prompt] and can be
 * inspected with the preview endpoint. Never included: GPS, VIN, adapter MAC, vehicle
 * nickname, driver names (drivers become "Driver 1", "Driver 2"), free-text notes,
 * fuel station names, exact times (only the hour of day).
 */
class Insights(private val db: Db, private val cfg: Config) {
    private val log = LoggerFactory.getLogger("insights")
    private val client: AnthropicClient? = cfg.anthropicKey?.let { AnthropicOkHttpClient.builder().apiKey(it).build() }
    val enabled get() = client != null
    private val zone: ZoneId = ZoneId.systemDefault()
    private val us = cfg.units != "metric"

    class LimitReached : Exception("Daily Claude summary limit reached (MOTUS_CLAUDE_DAILY_LIMIT)")

    // ---------- periods ----------
    fun lastCompletedWeek(now: ZonedDateTime = ZonedDateTime.now(zone)): Pair<Long, Long> {
        val thisMonday = now.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(zone)
        return thisMonday.minusWeeks(1).toInstant().toEpochMilli() to thisMonday.toInstant().toEpochMilli()
    }

    fun lastCompletedMonth(now: ZonedDateTime = ZonedDateTime.now(zone)): Pair<Long, Long> {
        val first = now.toLocalDate().withDayOfMonth(1).atStartOfDay(zone)
        return first.minusMonths(1).toInstant().toEpochMilli() to first.toInstant().toEpochMilli()
    }

    fun currentWeekSoFar(now: ZonedDateTime = ZonedDateTime.now(zone)): Pair<Long, Long> =
        now.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(zone).toInstant().toEpochMilli() to now.toInstant().toEpochMilli()

    // ---------- the data sent to Claude ----------
    private fun f(v: Double?, d: Int = 1) = if (v == null || v.isNaN()) "-" else "%.${d}f".format(v)
    private fun dist(km: Double?) = if (km == null) null else if (us) km * 0.621371 else km
    private fun speed(kmh: Double?) = dist(kmh)
    private fun temp(c: Double?) = if (c == null) null else if (us) c * 9 / 5 + 32 else c
    private fun econ(lPer100: Double?) = if (lPer100 == null || lPer100 <= 0) null else if (us) 235.215 / lPer100 else lPer100
    private val dU get() = if (us) "mi" else "km"
    private val sU get() = if (us) "mph" else "km/h"
    private val tU get() = if (us) "°F" else "°C"
    private val eU get() = if (us) "mpg" else "L/100km"

    private fun day(t: Long): String {
        val z = Instant.ofEpochMilli(t).atZone(zone)
        return "${z.toLocalDate()} ${z.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.US)} ${"%02d".format(z.hour)}h"
    }

    private fun tripRows(trips: List<TripDto>, driverLabel: (Long) -> String): String {
        val header = "date | driver | min | $dU | avg $sU | max $sU | idle% | est $eU | rest V | crank V | charge V | start $tU | warmup min | max $tU | LTFT idle | LTFT cruise | STFT idle | STFT cruise | LTFT load | timing idle | cat ratio"
        val rows = trips.map { t ->
            val s = t.summary ?: TripSummary()
            listOf(day(t.startedAt), driverLabel(t.userId), f(s.durationS / 60, 0), f(dist(s.distanceKm)), f(speed(s.avgMovingKmh), 0),
                f(speed(s.maxKmh), 0), f(s.idleFrac?.times(100), 0), f(econ(s.lPer100km)), f(s.restV, 2), f(s.crankMinV, 2), f(s.runV, 2),
                f(temp(s.startCoolantC), 0), f(s.warmupS?.div(60)), f(temp(s.maxCoolantC), 0), f(s.ltftIdle), f(s.ltftCruise),
                f(s.stftIdle), f(s.stftCruise), f(s.ltftLoad), f(s.timingIdle), f(s.catRatio, 2)).joinToString(" | ")
        }
        return (listOf(header) + rows).joinToString("\n")
    }

    private fun eventRows(events: List<EventDto>): String = events.sortedBy { it.t }.joinToString("\n") { e ->
        val d = e.data
        fun s(k: String) = d[k]?.jsonPrimitive?.contentOrNull
        fun n(k: String) = d[k]?.jsonPrimitive?.doubleOrNull
        fun l(k: String) = (d[k] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
        val odo = e.odometerKm?.let { " odometer ${f(dist(it), 0)} $dU" } ?: ""
        val what = when (e.type) {
            EventTypes.FILLUP -> "fill-up ${n("liters")?.let { if (us) "${f(it * 0.264172, 2)} gal" else "${f(it, 2)} L" } ?: ""}${n("price")?.let { " \$${f(it, 2)}" } ?: ""}${if (d["full"]?.jsonPrimitive?.contentOrNull == "true") " (full)" else ""}"
            EventTypes.REPAIR -> "repair: ${s("title") ?: ""}${n("cost")?.let { " \$${f(it, 2)}" } ?: ""}"
            EventTypes.MAINTENANCE -> "maintenance: ${s("kind") ?: ""}${n("cost")?.let { " \$${f(it, 2)}" } ?: ""}"
            EventTypes.DTC -> "trouble codes read: stored ${l("stored").joinToString(",").ifBlank { "none" }}; pending ${l("pending").joinToString(",").ifBlank { "none" }}" +
                (l("stored") + l("pending")).distinct().joinToString("") { "\n    $it = ${DtcInfo.describe(it)}" }
            EventTypes.DTC_CLEARED -> "trouble codes cleared (${s("method") ?: "all"}): cleared ${l("cleared").joinToString(",").ifBlank { "none" }}; still present ${l("remaining").joinToString(",").ifBlank { "none" }}"
            EventTypes.DTC_RETURNED -> "code ${s("code")} came back ${f(n("days"), 0)} days after being cleared"
            EventTypes.READY -> "all readiness monitors complete again ${f(n("days"), 0)} days after clearing"
            EventTypes.CODES_GONE -> "codes ${l("codes").joinToString(",")} no longer present (${s("likely") ?: "unknown"})"
            EventTypes.NOTE -> "note (text withheld)"
            else -> e.type
        }
        "${Instant.ofEpochMilli(e.t).atZone(zone).toLocalDate()} $what$odo"
    }

    private fun aggregate(trips: List<TripDto>): String {
        val ss = trips.mapNotNull { it.summary }
        if (ss.isEmpty()) return "no trips"
        fun avg(sel: (TripSummary) -> Double?) = ss.mapNotNull(sel).takeIf { it.isNotEmpty() }?.average()
        val km = ss.sumOf { it.distanceKm }
        val fuel = ss.mapNotNull { it.fuelL }.sum()
        return "trips ${ss.size}, distance ${f(dist(km), 0)} $dU, driving time ${f(ss.sumOf { it.durationS } / 3600)} h, " +
            "est economy ${f(econ(if (km > 1 && fuel > 0) fuel * 100 / km else null))} $eU, avg resting ${f(avg { it.restV }, 2)} V, " +
            "avg cranking min ${f(avg { it.crankMinV }, 2)} V, avg LTFT idle ${f(avg { it.ltftIdle })}%, avg LTFT cruise ${f(avg { it.ltftCruise })}%, " +
            "avg cat ratio ${f(avg { it.catRatio }, 2)}, avg idle ${f(avg { it.idleFrac }?.times(100), 0)}%"
    }

    /** The exact text sent to Claude. */
    fun prompt(vehicle: VehicleDto, kind: String, from: Long, to: Long, tripId: String? = null): String {
        val trips = if (tripId != null) listOfNotNull(db.trip(tripId)) else
            db.trips(vehicle.id, from, to - 1, 5000).filter { it.summary != null }.sortedBy { it.startedAt }
        val drivers = trips.map { it.userId }.distinct().sorted().withIndex().associate { (i, id) -> id to "Driver ${i + 1}" }
        val label = { id: Long -> drivers[id] ?: "Driver ?" }
        val events = db.events(vehicle.id, from, to)
        // Previous period of the same length, as totals only, so changes can be spotted cheaply.
        val prevTrips = if (tripId != null) db.trips(vehicle.id, from - 30L * 86_400_000, from - 1, 200).filter { it.summary != null }
            else db.trips(vehicle.id, from - (to - from), from - 1, 5000).filter { it.summary != null }
        val vehicleLine = listOfNotNull(vehicle.year?.toString(), vehicle.make.ifBlank { null }, vehicle.model.ifBlank { null },
            vehicle.displacementL?.let { "${it} L" }).joinToString(" ").ifBlank { "car" }
        val protocol = trips.firstOrNull()?.protocol?.let { " (OBD protocol $it)" } ?: ""
        val periodName = when (kind) { "drive" -> "single drive"; "week" -> "week"; "month" -> "month"; else -> "period" }
        return buildString {
            appendLine("Vehicle: $vehicleLine$protocol")
            appendLine("Summary requested: $periodName, ${Instant.ofEpochMilli(from).atZone(zone).toLocalDate()} to ${Instant.ofEpochMilli(to - 1).atZone(zone).toLocalDate()}")
            appendLine("Units: ${if (us) "US (mi, mph, °F, mpg)" else "metric"}. Fuel trims in %, voltages in V. \"-\" means not measured.")
            appendLine()
            appendLine("Trips:")
            appendLine(if (trips.isEmpty()) "(none)" else tripRows(trips, label))
            appendLine()
            appendLine("Log entries in this period:")
            appendLine(eventRows(events).ifBlank { "(none)" })
            appendLine()
            appendLine(if (tripId != null) "Totals for the 30 days before this drive (for comparison): ${aggregate(prevTrips)}"
                else "Totals for the previous $periodName (for comparison): ${aggregate(prevTrips)}")
        }
    }

    private val system = """
You write short car-health and driving summaries for the owner of a car, from OBD2 data their phone logged.
Each trip row is a per-trip summary computed by the logging app:
- rest V is battery voltage with the engine off before starting; crank V is the lowest voltage while cranking (below about 9.6 V suggests a weak battery); charge V is voltage while running (about 13.5-14.7 V is normal).
- LTFT/STFT are long/short-term fuel trims for bank 1 with a warm engine, split into idle, cruise and high load. Positive means the computer is adding fuel (running lean). Lean at idle but near normal at cruise usually points to a vacuum leak; lean everywhere points to fuel delivery or the MAF sensor. Beyond about +/-10% is worth attention.
- cat ratio is rear/front O2 sensor switching during warm cruise: near 0 is a healthy catalytic converter, toward 1 is worse. It is approximate, especially on slow K-line cars, so trust trends more than single values.
- est mpg comes from airflow and speed, not from the fuel gauge; fill-ups in the log are the real measure.
- warmup is minutes from a cold start to 80 °C (176 °F); unusually long warm-ups can mean a thermostat stuck open, especially in cold weather.

Write for a non-mechanic. Be concrete and calm: mention what changed, what looks fine, and what is worth checking, citing the numbers that support each point. Do not invent data that isn't there, and say when something can't be judged from the data. Do not give exact repair instructions beyond a sensible next step. Never guess at personal details such as where the car went or who drives it.

Format in Markdown: one-line headline, then short sections "Health", "Driving" and, only if useful, "Worth checking". Keep a single-drive summary under 150 words and a week or month under 300 words.
""".trimIndent()

    private val fallbackModels = setOf("claude-opus-5-5", "claude-opus-5", "claude-fable-5-1", "claude-fable-5-2", "claude-sonnet-5-5")

    /** Calls Claude and stores the result. Throws [LimitReached] when the daily cap is used up. */
    fun generate(vehicle: VehicleDto, kind: String, from: Long, to: Long, tripId: String? = null): InsightDto {
        val c = client ?: throw IllegalStateException("Claude summaries are off (no ANTHROPIC_API_KEY set)")
        if (db.insightsSince(System.currentTimeMillis() - 86_400_000) >= cfg.claudeDailyLimit) throw LimitReached()
        val text = prompt(vehicle, kind, from, to, tripId)
        val builder = MessageCreateParams.builder()
            .model(cfg.claudeModel)
            .maxTokens(16000L)
            .system(system)
            .addUserMessage(text)
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.of(cfg.claudeEffort)).build())
        if (cfg.claudeModel in fallbackModels) {
            // If a safety classifier declines the request, let the API retry on a suitable model.
            builder.addBeta("server-side-fallback-2026-07-01")
            builder.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
        }
        val msg = c.beta().messages().create(builder.build())
        val stop = msg.stopReason().map { it.toString() }.orElse("")
        val out = msg.content().mapNotNull { b -> b.text().map { it.text() }.orElse(null) }.joinToString("\n").trim()
        if (stop == "refusal" || out.isBlank()) throw IllegalStateException("Claude didn't return a summary (stop reason: $stop)")
        val usage = msg.usage()
        log.info("Claude $kind summary for vehicle ${vehicle.id}: ${usage.inputTokens()} in / ${usage.outputTokens()} out tokens")
        return db.saveInsight(InsightDto(vehicleId = vehicle.id, kind = kind, periodStart = if (tripId != null) (db.trip(tripId)?.startedAt ?: from) else from,
            periodEnd = to, tripId = tripId, model = msg.model().toString(), inputTokens = usage.inputTokens(),
            outputTokens = usage.outputTokens(), text = out))
    }

    /** Hourly: write last week's and last month's summary for each vehicle that was driven, once. */
    fun scheduled() {
        if (!enabled) return
        for (v in db.vehicles()) {
            for ((kind, period) in listOf("week" to lastCompletedWeek(), "month" to lastCompletedMonth())) {
                if (kind == "week" && !cfg.claudeWeekly || kind == "month" && !cfg.claudeMonthly) continue
                val (from, to) = period
                if (db.insightFor(v.id, kind, from) != null) continue
                val trips = db.trips(v.id, from, to - 1, 5000)
                if (trips.none { it.summary != null } || trips.any { it.endedAt == null || it.summary == null }) continue
                try { generate(v, kind, from, to) }
                catch (e: LimitReached) { log.warn(e.message); return }
                catch (e: Exception) { log.error("Claude $kind summary for vehicle ${v.id} failed: ${e.message}") }
            }
        }
    }
}
