package net.motus.server

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.motus.shared.*
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InsightsTest {
    @Test fun promptHasNoPrivateData() {
        val dir = Files.createTempDirectory("motus-ins").toFile()
        val db = Db(dir)
        val uid = db.createUser("alex", "Alex Privatename", "x", admin = true)
        val v = db.saveVehicle(VehicleDto(name = "Mom's Secret Car", make = "Toyota", model = "Corolla CE", year = 2004,
            vin = "1NXBR32E54Z123456", adapterMac = "66:1E:87:C6:A5:BE", notes = "garage code 4411"))
        val start = System.currentTimeMillis() - 3_600_000
        db.startTrip(TripStart("t1", v.id, start, "ISO 9141-2"), uid)
        val samples = (0 until 200).flatMap { i -> listOf(Sample(start + i * 1000L, "rpm", 800.0 + i), Sample(start + i * 1000L, "speed", 40.0), Sample(start + i * 1000L, "batt", 12.5)) }
        db.ingest(DataBatch("t1", 1, samples, listOf(GpsPoint(start, 39.98765, -105.12345), GpsPoint(start + 1000, 39.98777, -105.12399)), endedAt = start + 200_000))
        for (w in db.dirtyTrips(System.currentTimeMillis())) db.saveSummary(w.id, Metrics.summarize(db.rawSamples(w.id), db.gps(w.id), w.startedAt, w.endedAt))
        db.saveEvent(EventDto("e1", v.id, t = start, type = EventTypes.FILLUP, data = buildJsonObject { put("liters", 30.0); put("station", "Shell on Elm Street"); put("notes", "with Jamie") }), uid)
        db.saveEvent(EventDto("e2", v.id, t = start, type = EventTypes.NOTE, data = buildJsonObject { put("text", "drove to Dr. Smith's office") }), uid)

        val ins = Insights(db, Config(dataDir = dir))
        val p = ins.prompt(v, "week", start - 86_400_000, System.currentTimeMillis())
        val trip = ins.prompt(v, "drive", start, start + 200_001, "t1")
        for (text in listOf(p, trip)) {
            for (secret in listOf("1NXBR32E54Z123456", "66:1E:87", "Mom's", "Secret", "Privatename", "Alex", "alex", "39.98", "105.12", "Shell", "Elm", "Jamie", "Smith", "4411")) {
                assertFalse(text.contains(secret), "prompt leaked '$secret':\n$text")
            }
            assertTrue(text.contains("2004 Toyota Corolla CE") && text.contains("Driver 1"))
        }
        assertTrue(p.contains("fill-up") && p.contains("note (text withheld)"))
        assertFalse(ins.enabled)
    }
}
