package net.motus.server

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.forwardedheaders.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import net.motus.shared.*
import org.mindrot.jbcrypt.BCrypt
import org.slf4j.LoggerFactory
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

private val mlog = LoggerFactory.getLogger("motus")

data class Config(
    val port: Int = env("MOTUS_PORT")?.toIntOrNull() ?: 8080,
    val dataDir: File = File(env("MOTUS_DATA_DIR") ?: "/data"),
    val adminUser: String? = env("MOTUS_ADMIN_USER"),
    val adminPassword: String? = env("MOTUS_ADMIN_PASSWORD"),
    val rawRetentionDays: Int = env("MOTUS_RAW_RETENTION_DAYS")?.toIntOrNull() ?: 90,
    /** "us" (mi, mph, °F, mpg) or "metric": the units Claude writes summaries in. */
    val units: String = env("MOTUS_UNITS") ?: "us",
    val anthropicKey: String? = env("ANTHROPIC_API_KEY"),
    val claudeModel: String = env("MOTUS_CLAUDE_MODEL") ?: "claude-opus-5-5",
    val claudeEffort: String = env("MOTUS_CLAUDE_EFFORT") ?: "medium",
    val claudeDailyLimit: Int = env("MOTUS_CLAUDE_DAILY_LIMIT")?.toIntOrNull() ?: 20,
    val claudeWeekly: Boolean = env("MOTUS_CLAUDE_WEEKLY")?.lowercase() != "false",
    val claudeMonthly: Boolean = env("MOTUS_CLAUDE_MONTHLY")?.lowercase() != "false",
) {
    companion object { fun env(k: String): String? = System.getenv(k)?.takeIf { it.isNotBlank() } }
}

class HttpError(val status: HttpStatusCode, message: String) : Exception(message)

@Serializable data class ErrorBody(val error: String)
@Serializable data class Info(val name: String, val version: String, val rawRetentionDays: Int, val claude: Boolean = false, val claudeModel: String? = null, val claudeWeekly: Boolean = false, val claudeMonthly: Boolean = false)
@Serializable data class InsightRequest(val kind: String)
@Serializable data class PromptPreview(val prompt: String)
@Serializable data class LiveTrip(val trip: TripDto, val latest: List<Sample>, val gps: GpsPoint?)
@Serializable data class Ok(val ok: Boolean = true, val duplicate: Boolean = false)

val version: String = Config::class.java.getResource("/motus-version.txt")?.readText()?.trim() ?: "dev"

fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    .joinToString("") { "%02x".format(it) }

fun newToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }
    .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

/** Counts failed logins per client address; blocks after too many in 15 minutes. */
class LoginLimiter(private val max: Int = 10, private val windowMs: Long = 15 * 60_000) {
    private val fails = ConcurrentHashMap<String, MutableList<Long>>()
    fun blocked(ip: String): Boolean = fails[ip]?.let { l -> synchronized(l) { l.removeAll { it < System.currentTimeMillis() - windowMs }; l.size >= max } } ?: false
    fun fail(ip: String) { fails.getOrPut(ip) { mutableListOf() }.let { synchronized(it) { it += System.currentTimeMillis() } } }
    fun ok(ip: String) { fails.remove(ip) }
}

fun main() {
    val cfg = Config()
    val db = Db(cfg.dataDir)
    bootstrapAdmin(db, cfg)
    mlog.info("Mōtus server $version on :${cfg.port}, data in ${cfg.dataDir}, raw retention ${cfg.rawRetentionDays} days")
    embeddedServer(Netty, port = cfg.port, host = "0.0.0.0") { motus(db, cfg) }.start(wait = true)
}

fun bootstrapAdmin(db: Db, cfg: Config) {
    if (db.userCount() > 0) return
    val user = cfg.adminUser ?: "admin"
    val pw = cfg.adminPassword ?: newToken().take(16).also {
        mlog.warn("No MOTUS_ADMIN_PASSWORD set. Created user '$user' with password: $it  (change it after logging in)")
    }
    db.createUser(user, user, BCrypt.hashpw(pw, BCrypt.gensalt()), admin = true)
    mlog.info("Created admin user '$user'")
}

fun Application.motus(db: Db, cfg: Config) {
    val live = MutableSharedFlow<LiveMessage>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val limiter = LoginLimiter()
    val insights = Insights(db, cfg)
    if (insights.enabled) mlog.info("Claude summaries on: ${cfg.claudeModel}, effort ${cfg.claudeEffort}, max ${cfg.claudeDailyLimit}/day")

    install(XForwardedHeaders) // behind Nginx Proxy Manager
    install(Compression) { gzip { minimumSize(1024) } }
    install(ContentNegotiation) { json(MotusJson) }
    install(WebSockets) { pingPeriod = 20.seconds; timeout = 30.seconds }
    install(StatusPages) {
        exception<HttpError> { call, e -> call.respond(e.status, ErrorBody(e.message ?: "")) }
        exception<BadRequestException> { call, e -> call.respond(HttpStatusCode.BadRequest, ErrorBody(e.message ?: "bad request")) }
        exception<Throwable> { call, e ->
            mlog.error("Unhandled error on ${call.request.uri}", e)
            call.respond(HttpStatusCode.InternalServerError, ErrorBody("internal error"))
        }
    }
    install(Authentication) {
        bearer("token") {
            authenticate { cred -> db.userForToken(sha256(cred.token))?.let { UserPrincipal(it, sha256(cred.token)) } }
        }
    }

    // Background jobs: close abandoned trips, compute summaries, apply retention.
    launch(Dispatchers.IO) {
        var lastRollup = 0L
        while (isActive) {
            runCatching {
                val now = System.currentTimeMillis()
                db.closeStale(now - 15 * 60_000)
                for (w in db.dirtyTrips(now - 60_000)) {
                    if (w.rolled) continue
                    db.saveSummary(w.id, Metrics.summarize(db.rawSamples(w.id), db.gps(w.id), w.startedAt, w.endedAt))
                }
                if (now - lastRollup > 3_600_000) {
                    val n = db.rollUp(now - cfg.rawRetentionDays * 86_400_000L)
                    if (n > 0) mlog.info("Rolled up $n trips older than ${cfg.rawRetentionDays} days")
                    insights.scheduled()
                    lastRollup = now
                }
            }.onFailure { mlog.error("Background job failed", it) }
            delay(30_000)
        }
    }

    routing {
        get("/api/info") { call.respond(Info("Mōtus", version, cfg.rawRetentionDays, insights.enabled, if (insights.enabled) cfg.claudeModel else null, cfg.claudeWeekly, cfg.claudeMonthly)) }

        post("/api/auth/login") {
            val ip = call.request.origin.remoteAddress
            if (limiter.blocked(ip)) throw HttpError(HttpStatusCode.TooManyRequests, "too many failed logins, try again later")
            val req = call.receive<LoginRequest>()
            val u = db.userByName(req.username.trim())
            if (u == null || !BCrypt.checkpw(req.password, u.pwHash)) {
                limiter.fail(ip)
                throw HttpError(HttpStatusCode.Unauthorized, "wrong username or password")
            }
            limiter.ok(ip)
            val token = newToken()
            db.addToken(sha256(token), u.dto.id, req.deviceName.take(100))
            call.respond(LoginResponse(token, u.dto))
        }

        // Dashboard live feed. Browsers can't set headers on WebSockets, so the token rides in the query.
        webSocket("/api/live/ws") {
            val token = call.request.queryParameters["token"] ?: return@webSocket close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "no token"))
            db.userForToken(sha256(token)) ?: return@webSocket close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "bad token"))
            val vehicle = call.request.queryParameters["vehicle"]?.toLongOrNull()
            live.filter { vehicle == null || it.vehicleId == vehicle }.collect { send(Frame.Text(MotusJson.encodeToString(it))) }
        }

        authenticate("token") {
            route("/api") {
                get("/me") { call.respond(call.user().dto) }
                post("/auth/logout") { db.deleteToken(call.user().tokenHash); call.respond(Ok()) }
                post("/me/password") {
                    val req = call.receive<PasswordChange>()
                    val u = db.userById(call.user().dto.id)!!
                    if (!BCrypt.checkpw(req.current, u.pwHash)) throw HttpError(HttpStatusCode.Forbidden, "current password is wrong")
                    checkPassword(req.new)
                    db.setPassword(u.dto.id, BCrypt.hashpw(req.new, BCrypt.gensalt()))
                    call.respond(Ok())
                }

                // ----- users (admin) -----
                // Everyone in the household can see who's who (for choosing a trip's driver); only admins change anything.
                get("/users") { call.respond(db.users()) }
                put("/users/{id}") {
                    call.requireAdmin()
                    val id = call.parameters["id"]!!.toLong()
                    val e = call.receive<UserEdit>()
                    if (!e.username.matches(Regex("[A-Za-z0-9._-]{2,32}"))) throw HttpError(HttpStatusCode.BadRequest, "username: 2–32 letters, digits, . _ -")
                    if (id == call.user().dto.id && !e.isAdmin) throw HttpError(HttpStatusCode.BadRequest, "you can't remove your own admin rights")
                    val hash = e.password?.takeIf { it.isNotEmpty() }?.let { checkPassword(it); BCrypt.hashpw(it, BCrypt.gensalt()) }
                    db.updateUser(id, e.copy(username = e.username.trim(), displayName = e.displayName.trim()), hash)?.let { throw HttpError(HttpStatusCode.BadRequest, it) }
                    call.respond(db.userById(id)!!.dto)
                }
                post("/users") {
                    call.requireAdmin()
                    val n = call.receive<NewUser>()
                    if (!n.username.matches(Regex("[A-Za-z0-9._-]{2,32}"))) throw HttpError(HttpStatusCode.BadRequest, "username: 2–32 letters, digits, . _ -")
                    checkPassword(n.password)
                    if (db.userByName(n.username) != null) throw HttpError(HttpStatusCode.Conflict, "username taken")
                    val id = db.createUser(n.username, n.displayName, BCrypt.hashpw(n.password, BCrypt.gensalt()), n.isAdmin)
                    call.respond(db.userById(id)!!.dto)
                }
                post("/users/{id}/password") {
                    call.requireAdmin()
                    val id = call.parameters["id"]!!.toLong()
                    val pw = call.receive<NewUser>().password
                    checkPassword(pw)
                    db.setPassword(id, BCrypt.hashpw(pw, BCrypt.gensalt()))
                    call.respond(Ok())
                }
                delete("/users/{id}") {
                    call.requireAdmin()
                    val id = call.parameters["id"]!!.toLong()
                    if (id == call.user().dto.id) throw HttpError(HttpStatusCode.BadRequest, "you can't delete yourself")
                    db.deleteUser(id); call.respond(Ok())
                }

                // ----- vehicles (shared by everyone in the household) -----
                get("/vehicles") { call.respond(db.vehicles()) }
                post("/vehicles") {
                    val v = call.receive<VehicleDto>()
                    if (v.name.isBlank()) throw HttpError(HttpStatusCode.BadRequest, "name required")
                    call.respond(db.saveVehicle(v.copy(id = 0)))
                }
                put("/vehicles/{id}") {
                    val id = call.parameters["id"]!!.toLong()
                    db.vehicle(id) ?: throw HttpError(HttpStatusCode.NotFound, "no such vehicle")
                    call.respond(db.saveVehicle(call.receive<VehicleDto>().copy(id = id)))
                }
                delete("/vehicles/{id}") { db.archiveVehicle(call.parameters["id"]!!.toLong()); call.respond(Ok()) }

                // ----- ingest from the app -----
                post("/trips") {
                    val s = call.receive<TripStart>()
                    db.vehicle(s.vehicleId) ?: throw HttpError(HttpStatusCode.NotFound, "no such vehicle")
                    if (!db.startTrip(s, call.user().dto.id)) throw HttpError(HttpStatusCode.Conflict, "trip id belongs to another vehicle")
                    live.tryEmit(LiveMessage("trip_start", s.vehicleId, s.id, call.user().dto.displayName))
                    call.respond(db.trip(s.id)!!)
                }
                post("/data") {
                    val b = call.receive<DataBatch>()
                    val trip = db.trip(b.tripId) ?: throw HttpError(HttpStatusCode.NotFound, "unknown trip")
                    if (b.samples.size > 20_000 || b.gps.size > 5_000) throw HttpError(HttpStatusCode.PayloadTooLarge, "batch too large")
                    val fresh = db.ingest(b)
                    if (fresh.isNotEmpty() || b.gps.isNotEmpty())
                        live.tryEmit(LiveMessage("data", trip.vehicleId, trip.id, trip.driver, fresh, b.gps))
                    if (b.endedAt != null && trip.endedAt == null) live.tryEmit(LiveMessage("trip_end", trip.vehicleId, trip.id, trip.driver))
                    call.respond(Ok(duplicate = fresh.isEmpty() && b.samples.isNotEmpty()))
                }

                // ----- reading -----
                get("/live") {
                    val trips = db.liveTrips(System.currentTimeMillis() - 2 * 60_000)
                    call.respond(trips.map { LiveTrip(it, db.latest(it.id), db.gps(it.id).lastOrNull()) })
                }
                get("/vehicles/{id}/trips") {
                    val id = call.parameters["id"]!!.toLong()
                    val p = call.request.queryParameters
                    call.respond(db.trips(id, p["from"]?.toLongOrNull() ?: 0, p["to"]?.toLongOrNull() ?: Long.MAX_VALUE,
                        p["limit"]?.toIntOrNull()?.coerceIn(1, 5000) ?: 200))
                }
                get("/trips/{id}") { call.respond(db.trip(call.parameters["id"]!!) ?: throw HttpError(HttpStatusCode.NotFound, "no such trip")) }
                delete("/trips/{id}") {
                    val t = db.trip(call.parameters["id"]!!) ?: throw HttpError(HttpStatusCode.NotFound, "no such trip")
                    if (t.userId != call.user().dto.id && !call.user().dto.isAdmin) throw HttpError(HttpStatusCode.Forbidden, "only the driver or an admin can delete a trip")
                    db.deleteTrip(t.id); call.respond(Ok())
                }
                put("/trips/{id}") {
                    val t = db.trip(call.parameters["id"]!!) ?: throw HttpError(HttpStatusCode.NotFound, "no such trip")
                    if (t.userId != call.user().dto.id && !call.user().dto.isAdmin) throw HttpError(HttpStatusCode.Forbidden, "only the driver or an admin can change a trip")
                    val e = call.receive<TripEdit>()
                    e.userId?.let { db.userById(it) ?: throw HttpError(HttpStatusCode.BadRequest, "no such driver") }
                    e.vehicleId?.let { db.vehicle(it) ?: throw HttpError(HttpStatusCode.BadRequest, "no such vehicle") }
                    db.editTrip(t.id, e)
                    call.respond(db.trip(t.id)!!)
                }
                get("/trips/{id}/samples") {
                    val keys = call.request.queryParameters["keys"]?.split(',')?.filter { it.isNotBlank() }
                    call.respond(db.samples(call.parameters["id"]!!, keys).mapValues { (_, v) -> v.map { listOf(it[0], it[1]) } })
                }
                get("/trips/{id}/gps") { call.respond(db.gps(call.parameters["id"]!!)) }
                get("/vehicles/{id}/series") {
                    val p = call.request.queryParameters
                    val k = p["k"] ?: throw HttpError(HttpStatusCode.BadRequest, "k required")
                    val rows = db.series(call.parameters["id"]!!.toLong(), k, p["from"]?.toLongOrNull() ?: 0,
                        p["to"]?.toLongOrNull() ?: System.currentTimeMillis(), p["bucket"]?.toLongOrNull() ?: 3_600_000)
                    call.respond(rows.map { it.toList() })
                }

                // ----- "Scan this car" reports -----
                post("/vehicles/{id}/scans") {
                    val r = call.receive<ScanReport>()
                    val vid = call.parameters["id"]!!.toLong()
                    if (r.vehicleId != vid) throw HttpError(HttpStatusCode.BadRequest, "vehicle mismatch")
                    db.vehicle(vid) ?: throw HttpError(HttpStatusCode.NotFound, "no such vehicle")
                    // Belt and braces: never keep a VIN reply even if an old app sent one.
                    val clean = r.copy(entries = r.entries.map { e -> if (e.cmd.uppercase().let { it == "0902" || it == "22F190" }) e.copy(reply = "(VIN withheld)") else e })
                    val asked = clean.entries.filter { !it.cmd.startsWith("AT") }
                    val answered = asked.count { e -> !e.reply.startsWith("(") && Elm.errorOf(e.reply.replace(" | ", "\r")) == null }
                    db.saveScan(clean, call.user().dto.id, asked.size, answered)
                    call.respond(Ok())
                }
                get("/vehicles/{id}/scans") { call.respond(db.scans(call.parameters["id"]!!.toLong())) }
                get("/scans/{id}") {
                    val json = db.scanReport(call.parameters["id"]!!.toLong()) ?: throw HttpError(HttpStatusCode.NotFound, "no such scan")
                    call.respondText(json, ContentType.Application.Json)
                }

                // ----- Claude summaries -----
                get("/vehicles/{id}/insights") {
                    call.respond(db.insights(call.parameters["id"]!!.toLong(), call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50))
                }
                fun period(kind: String): Pair<Long, Long> = when (kind) {
                    "week" -> insights.lastCompletedWeek()
                    "month" -> insights.lastCompletedMonth()
                    "week_so_far" -> insights.currentWeekSoFar()
                    else -> throw HttpError(HttpStatusCode.BadRequest, "kind must be week, month or week_so_far")
                }
                // Exactly what would be sent to Claude, so it can be checked for anything private.
                get("/vehicles/{id}/insights/preview") {
                    val v = db.vehicle(call.parameters["id"]!!.toLong()) ?: throw HttpError(HttpStatusCode.NotFound, "no such vehicle")
                    val trip = call.request.queryParameters["trip"]
                    val kind = call.request.queryParameters["kind"] ?: "week"
                    val p = if (trip != null) {
                        val t = db.trip(trip) ?: throw HttpError(HttpStatusCode.NotFound, "no such trip")
                        insights.prompt(v, "drive", t.startedAt, (t.endedAt ?: t.startedAt) + 1, trip)
                    } else period(kind).let { (f, t) -> insights.prompt(v, kind, f, t) }
                    call.respond(PromptPreview(p))
                }
                post("/vehicles/{id}/insights") {
                    if (!insights.enabled) throw HttpError(HttpStatusCode.ServiceUnavailable, "Claude summaries are off: set ANTHROPIC_API_KEY on the server")
                    val v = db.vehicle(call.parameters["id"]!!.toLong()) ?: throw HttpError(HttpStatusCode.NotFound, "no such vehicle")
                    val kind = call.receive<InsightRequest>().kind
                    val (from, to) = period(kind)
                    val result = withContext(Dispatchers.IO) {
                        try { insights.generate(v, if (kind == "week_so_far") "week" else kind, from, to) }
                        catch (e: Insights.LimitReached) { throw HttpError(HttpStatusCode.TooManyRequests, e.message!!) }
                    }
                    call.respond(result)
                }
                post("/trips/{id}/insight") {
                    if (!insights.enabled) throw HttpError(HttpStatusCode.ServiceUnavailable, "Claude summaries are off: set ANTHROPIC_API_KEY on the server")
                    val t = db.trip(call.parameters["id"]!!) ?: throw HttpError(HttpStatusCode.NotFound, "no such trip")
                    if (t.summary == null) throw HttpError(HttpStatusCode.Conflict, "this trip is still being processed")
                    db.insightForTrip(t.id)?.let { return@post call.respond(it) }
                    val v = db.vehicle(t.vehicleId) ?: throw HttpError(HttpStatusCode.NotFound, "no such vehicle")
                    val result = withContext(Dispatchers.IO) {
                        try { insights.generate(v, "drive", t.startedAt, (t.endedAt ?: t.startedAt) + 1, t.id) }
                        catch (e: Insights.LimitReached) { throw HttpError(HttpStatusCode.TooManyRequests, e.message!!) }
                    }
                    call.respond(result)
                }
                get("/trips/{id}/insight") {
                    call.respond(listOfNotNull(db.insightForTrip(call.parameters["id"]!!)))
                }
                delete("/insights/{id}") { db.deleteInsight(call.parameters["id"]!!.toLong()); call.respond(Ok()) }

                // ----- maintenance schedule -----
                get("/vehicles/{id}/maintenance") { call.respond(db.maintenance(call.parameters["id"]!!.toLong())) }
                get("/maintenance/suggested") { call.respond(Maintenance.suggested) }
                post("/vehicles/{id}/maintenance") {
                    val vid = call.parameters["id"]!!.toLong()
                    db.vehicle(vid) ?: throw HttpError(HttpStatusCode.NotFound, "no such vehicle")
                    val m = call.receive<MaintenanceItem>()
                    if (m.name.isBlank()) throw HttpError(HttpStatusCode.BadRequest, "name required")
                    if (m.intervalKm == null && m.intervalDays == null) throw HttpError(HttpStatusCode.BadRequest, "give a distance or time interval")
                    if (m.id != 0L && db.maintenanceItem(m.id)?.vehicleId != vid) throw HttpError(HttpStatusCode.NotFound, "no such item")
                    call.respond(db.maintenanceItem(db.saveMaintenance(m.copy(vehicleId = vid, name = m.name.trim())))!!)
                }
                // Adds the suggested items this vehicle doesn't have yet.
                post("/vehicles/{id}/maintenance/suggested") {
                    val vid = call.parameters["id"]!!.toLong()
                    db.vehicle(vid) ?: throw HttpError(HttpStatusCode.NotFound, "no such vehicle")
                    val have = db.maintenance(vid).map { it.name.lowercase() }.toSet()
                    Maintenance.suggested.filter { it.name.lowercase() !in have }.forEach { db.saveMaintenance(it.copy(vehicleId = vid)) }
                    call.respond(db.maintenance(vid))
                }
                post("/maintenance/{id}/done") {
                    val m = db.maintenanceItem(call.parameters["id"]!!.toLong()) ?: throw HttpError(HttpStatusCode.NotFound, "no such item")
                    val d = call.receive<MaintenanceDone>()
                    val data = kotlinx.serialization.json.buildJsonObject {
                        put("kind", kotlinx.serialization.json.JsonPrimitive(m.name))
                        d.cost?.let { put("cost", kotlinx.serialization.json.JsonPrimitive(it)) }
                        if (d.notes.isNotBlank()) put("notes", kotlinx.serialization.json.JsonPrimitive(d.notes))
                    }
                    // Logging it restarts the interval (see Db.saveEvent).
                    db.saveEvent(EventDto(java.util.UUID.randomUUID().toString(), m.vehicleId, t = d.t, type = EventTypes.MAINTENANCE, odometerKm = d.odometerKm, data = data), call.user().dto.id)
                    call.respond(db.maintenanceItem(m.id)!!)
                }
                delete("/maintenance/{id}") { db.deleteMaintenance(call.parameters["id"]!!.toLong()); call.respond(Ok()) }

                // ----- events: fill-ups, repairs, maintenance, notes, codes -----
                get("/vehicles/{id}/events") {
                    val p = call.request.queryParameters
                    call.respond(db.events(call.parameters["id"]!!.toLong(), p["from"]?.toLongOrNull() ?: 0, p["to"]?.toLongOrNull() ?: Long.MAX_VALUE))
                }
                post("/events") {
                    val e = call.receive<EventDto>()
                    db.vehicle(e.vehicleId) ?: throw HttpError(HttpStatusCode.NotFound, "no such vehicle")
                    val existing = db.event(e.id)
                    if (existing != null && existing.userId != call.user().dto.id && !call.user().dto.isAdmin)
                        throw HttpError(HttpStatusCode.Forbidden, "only the author or an admin can edit this entry")
                    db.saveEvent(e, existing?.userId ?: call.user().dto.id)
                    call.respond(db.event(e.id)!!)
                }
                delete("/events/{id}") {
                    val e = db.event(call.parameters["id"]!!) ?: throw HttpError(HttpStatusCode.NotFound, "no such entry")
                    if (e.userId != call.user().dto.id && !call.user().dto.isAdmin) throw HttpError(HttpStatusCode.Forbidden, "only the author or an admin can delete this entry")
                    db.deleteEvent(e.id); call.respond(Ok())
                }
            }
        }

        staticResources("/", "web") { default("index.html") }
    }
}

data class UserPrincipal(val dto: UserDto, val tokenHash: String)

fun ApplicationCall.user(): UserPrincipal = principal<UserPrincipal>()!!
fun ApplicationCall.requireAdmin() { if (!user().dto.isAdmin) throw HttpError(HttpStatusCode.Forbidden, "admin only") }
fun checkPassword(pw: String) { if (pw.length < 8) throw HttpError(HttpStatusCode.BadRequest, "password must be at least 8 characters") }
