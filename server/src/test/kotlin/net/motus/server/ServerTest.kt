package net.motus.server

import io.ktor.client.call.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.testing.*
import net.motus.shared.*
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServerTest {
    @Test fun endToEnd() = testApplication {
        val dir = Files.createTempDirectory("motus").toFile()
        val cfg = Config(dataDir = dir, adminUser = "boss", adminPassword = "correct-horse")
        val db = Db(dir).also { bootstrapAdmin(it, cfg) }
        application { motus(db, cfg) }
        val c = createClient { install(ContentNegotiation) { json(MotusJson) } }

        assertEquals(HttpStatusCode.Unauthorized, c.post("/api/auth/login") {
            contentType(ContentType.Application.Json); setBody(LoginRequest("boss", "wrong"))
        }.status)
        val login = c.post("/api/auth/login") { contentType(ContentType.Application.Json); setBody(LoginRequest("boss", "correct-horse")) }.body<LoginResponse>()
        assertTrue(login.user.isAdmin)
        fun HttpRequestBuilder.auth() { bearerAuth(login.token); contentType(ContentType.Application.Json) }

        assertEquals(HttpStatusCode.Unauthorized, c.get("/api/vehicles").status)
        val v = c.post("/api/vehicles") { auth(); setBody(VehicleDto(name = "Corolla", make = "Toyota", model = "Corolla CE", year = 2004)) }.body<VehicleDto>()
        c.post("/api/trips") { auth(); setBody(TripStart("trip-1", v.id, 1_000)) }

        val samples = (0 until 120).flatMap { i ->
            val t = 1_000L + i * 1000
            listOf(Sample(t, "rpm", if (i < 5) 0.0 else 800.0), Sample(t, "speed", if (i < 60) 0.0 else 60.0), Sample(t, "batt", if (i < 5) 12.4 else 14.2))
        }
        val r1 = c.post("/api/data") { auth(); setBody(DataBatch("trip-1", 1, samples, listOf(GpsPoint(2000, 40.0, -75.0)))) }.body<Ok>()
        val r2 = c.post("/api/data") { auth(); setBody(DataBatch("trip-1", 1, samples)) }.body<Ok>()
        assertTrue(!r1.duplicate); assertTrue(r2.duplicate)
        c.post("/api/data") { auth(); setBody(DataBatch("trip-1", 2, endedAt = 125_000)) }

        val got = c.get("/api/trips/trip-1/samples?keys=rpm") { auth() }.body<Map<String, List<List<Double>>>>()
        assertEquals(120, got["rpm"]!!.size)

        // Summary, as the background job would compute it.
        for (w in db.dirtyTrips(System.currentTimeMillis())) db.saveSummary(w.id, Metrics.summarize(db.rawSamples(w.id), db.gps(w.id), w.startedAt, w.endedAt))
        val trip = c.get("/api/trips/trip-1") { auth() }.body<TripDto>()
        assertEquals(12.4, trip.summary!!.restV)
        assertTrue(trip.summary!!.distanceKm in 0.9..1.1)

        // Retention folds samples into rollups and the series endpoint still answers.
        assertEquals(1, db.rollUp(System.currentTimeMillis()))
        val series = c.get("/api/vehicles/${v.id}/series?k=rpm&from=0&bucket=60000") { auth() }.body<List<List<Double>>>()
        assertTrue(series.isNotEmpty())
        assertTrue(c.get("/api/trips/trip-1/samples") { auth() }.body<Map<String, List<List<Double>>>>().isEmpty())

        // Scan upload: the server drops VIN replies even if an app sends one.
        c.post("/api/vehicles/${v.id}/scans") { auth(); setBody(ScanReport(v.id, 5_000, "ISO 9141-2", false, true, "t",
            listOf(ScanEntry("mode01", "010C", reply = "41 0C 0B 20"), ScanEntry("mode09", "0902", reply = "49 02 01 31 4E 58"), ScanEntry("mode06", "0601", reply = "NO DATA")))) }
        val scans = c.get("/api/vehicles/${v.id}/scans") { auth() }.body<List<ScanInfo>>()
        assertEquals(1, scans.size); assertEquals(1, scans[0].answered); assertEquals(3, scans[0].queries)
        val rep = c.get("/api/scans/${scans[0].id}") { auth() }.body<ScanReport>()
        assertEquals("(VIN withheld)", rep.entries.first { it.cmd == "0902" }.reply)

        c.post("/api/users") { auth(); setBody(NewUser("driver2", "hunter22", "Second driver")) }
        val l2 = c.post("/api/auth/login") { contentType(ContentType.Application.Json); setBody(LoginRequest("driver2", "hunter22")) }.body<LoginResponse>()
        assertEquals(HttpStatusCode.Forbidden, c.get("/api/users") { bearerAuth(l2.token) }.status)
        assertEquals(HttpStatusCode.OK, c.get("/api/vehicles") { bearerAuth(l2.token) }.status)
    }
}
