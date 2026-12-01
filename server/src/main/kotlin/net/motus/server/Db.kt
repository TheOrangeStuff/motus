package net.motus.server

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import net.motus.shared.*
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/**
 * SQLite storage. One connection, serialized with a lock: a household's worth of
 * cars uploading once a second is far below what SQLite handles on one connection.
 */
class Db(dataDir: File) {
    private val conn: Connection
    private val lock = Any()

    init {
        dataDir.mkdirs()
        conn = DriverManager.getConnection("jdbc:sqlite:${File(dataDir, "motus.db").absolutePath}")
        conn.createStatement().use {
            it.execute("PRAGMA journal_mode=WAL")
            it.execute("PRAGMA synchronous=NORMAL")
            it.execute("PRAGMA foreign_keys=ON")
            it.execute("PRAGMA busy_timeout=5000")
        }
        migrate()
    }

    fun <T> tx(block: Connection.() -> T): T = synchronized(lock) {
        conn.autoCommit = false
        try { conn.block().also { conn.commit() } }
        catch (e: Throwable) { conn.rollback(); throw e }
        finally { conn.autoCommit = true }
    }

    fun <T> q(block: Connection.() -> T): T = synchronized(lock) { conn.block() }

    private fun migrate() = tx {
        val version = createStatement().use { s -> s.executeQuery("PRAGMA user_version").use { it.next(); it.getInt(1) } }
        if (version < 1) createStatement().use { s ->
            s.executeUpdate("""CREATE TABLE users(
                id INTEGER PRIMARY KEY, username TEXT NOT NULL UNIQUE COLLATE NOCASE, display_name TEXT NOT NULL,
                pw_hash TEXT NOT NULL, is_admin INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)""")
            s.executeUpdate("""CREATE TABLE tokens(
                hash TEXT PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                device TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, last_used_at INTEGER NOT NULL)""")
            s.executeUpdate("""CREATE TABLE vehicles(
                id INTEGER PRIMARY KEY, name TEXT NOT NULL, make TEXT NOT NULL DEFAULT '', model TEXT NOT NULL DEFAULT '',
                year INTEGER, vin TEXT, adapter_mac TEXT, displacement_l REAL, tank_l REAL, odometer_km REAL,
                notes TEXT NOT NULL DEFAULT '', archived INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)""")
            s.executeUpdate("""CREATE TABLE trips(
                id TEXT PRIMARY KEY, vehicle_id INTEGER NOT NULL REFERENCES vehicles(id) ON DELETE CASCADE,
                user_id INTEGER NOT NULL REFERENCES users(id), started_at INTEGER NOT NULL, ended_at INTEGER,
                last_data_at INTEGER, protocol TEXT, supported TEXT, summary TEXT,
                dirty INTEGER NOT NULL DEFAULT 0, rolled INTEGER NOT NULL DEFAULT 0)""")
            s.executeUpdate("CREATE INDEX trips_vehicle ON trips(vehicle_id, started_at)")
            s.executeUpdate("CREATE TABLE batches(trip_id TEXT NOT NULL REFERENCES trips(id) ON DELETE CASCADE, seq INTEGER NOT NULL, PRIMARY KEY(trip_id, seq)) WITHOUT ROWID")
            s.executeUpdate("CREATE TABLE samples(trip_id TEXT NOT NULL REFERENCES trips(id) ON DELETE CASCADE, t INTEGER NOT NULL, k TEXT NOT NULL, v REAL NOT NULL)")
            s.executeUpdate("CREATE UNIQUE INDEX samples_trip ON samples(trip_id, k, t)")
            s.executeUpdate("""CREATE TABLE gps(trip_id TEXT NOT NULL REFERENCES trips(id) ON DELETE CASCADE, t INTEGER NOT NULL,
                lat REAL NOT NULL, lon REAL NOT NULL, alt REAL, speed REAL, acc REAL)""")
            s.executeUpdate("CREATE UNIQUE INDEX gps_trip ON gps(trip_id, t)")
            s.executeUpdate("""CREATE TABLE rollups(vehicle_id INTEGER NOT NULL, k TEXT NOT NULL, minute INTEGER NOT NULL,
                n INTEGER NOT NULL, mn REAL NOT NULL, mx REAL NOT NULL, avg REAL NOT NULL, PRIMARY KEY(vehicle_id, k, minute)) WITHOUT ROWID""")
            s.executeUpdate("""CREATE TABLE events(id TEXT PRIMARY KEY, vehicle_id INTEGER NOT NULL REFERENCES vehicles(id) ON DELETE CASCADE,
                user_id INTEGER REFERENCES users(id) ON DELETE SET NULL, t INTEGER NOT NULL, type TEXT NOT NULL,
                odometer_km REAL, data TEXT NOT NULL DEFAULT '{}', created_at INTEGER NOT NULL)""")
            s.executeUpdate("CREATE INDEX events_vehicle ON events(vehicle_id, t)")
            s.executeUpdate("PRAGMA user_version=1")
        }
        if (version < 2) createStatement().use { s ->
            s.executeUpdate("""CREATE TABLE insights(
                id INTEGER PRIMARY KEY, vehicle_id INTEGER NOT NULL REFERENCES vehicles(id) ON DELETE CASCADE,
                kind TEXT NOT NULL, period_start INTEGER NOT NULL, period_end INTEGER NOT NULL, trip_id TEXT,
                model TEXT NOT NULL, input_tokens INTEGER NOT NULL, output_tokens INTEGER NOT NULL,
                text TEXT NOT NULL, created_at INTEGER NOT NULL)""")
            s.executeUpdate("CREATE UNIQUE INDEX insights_period ON insights(vehicle_id, kind, period_start)")
            s.executeUpdate("PRAGMA user_version=2")
        }
        if (version < 3) createStatement().use { s ->
            s.executeUpdate("""CREATE TABLE scans(id INTEGER PRIMARY KEY, vehicle_id INTEGER NOT NULL REFERENCES vehicles(id) ON DELETE CASCADE,
                user_id INTEGER REFERENCES users(id) ON DELETE SET NULL, taken_at INTEGER NOT NULL, protocol TEXT NOT NULL,
                queries INTEGER NOT NULL, answered INTEGER NOT NULL, report TEXT NOT NULL)""")
            s.executeUpdate("CREATE UNIQUE INDEX scans_vehicle ON scans(vehicle_id, taken_at)")
            s.executeUpdate("PRAGMA user_version=3")
        }
        if (version < 4) createStatement().use { s ->
            s.executeUpdate("ALTER TABLE vehicles ADD COLUMN odo_confirmed_at INTEGER")
            // Readings saved before this version came from the garage form or a log entry; date them conservatively.
            s.executeUpdate("UPDATE vehicles SET odo_confirmed_at=created_at WHERE odometer_km IS NOT NULL")
            s.executeUpdate("""CREATE TABLE maintenance(id INTEGER PRIMARY KEY, vehicle_id INTEGER NOT NULL REFERENCES vehicles(id) ON DELETE CASCADE,
                name TEXT NOT NULL, interval_km REAL, interval_days INTEGER, last_km REAL, last_at INTEGER,
                notes TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL)""")
            s.executeUpdate("CREATE INDEX maintenance_vehicle ON maintenance(vehicle_id)")
            s.executeUpdate("PRAGMA user_version=4")
        }
    }

    // ---------- helpers ----------
    private fun Connection.prep(sql: String, vararg args: Any?): PreparedStatement =
        prepareStatement(sql).also { st -> args.forEachIndexed { i, a -> st.bind(i + 1, a) } }

    private fun PreparedStatement.bind(i: Int, a: Any?) = when (a) {
        null -> setNull(i, Types.NULL)
        is Int -> setInt(i, a)
        is Long -> setLong(i, a)
        is Double -> setDouble(i, a)
        is Float -> setDouble(i, a.toDouble())
        is Boolean -> setInt(i, if (a) 1 else 0)
        is String -> setString(i, a)
        else -> setString(i, a.toString())
    }

    private fun <T> Connection.list(sql: String, vararg args: Any?, map: (ResultSet) -> T): List<T> =
        prep(sql, *args).use { st -> st.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } } }

    private fun <T> Connection.one(sql: String, vararg args: Any?, map: (ResultSet) -> T): T? = list(sql, *args, map = map).firstOrNull()
    private fun Connection.exec(sql: String, vararg args: Any?): Int = prep(sql, *args).use { it.executeUpdate() }
    private fun ResultSet.dbl(c: String): Double? = getDouble(c).let { if (wasNull()) null else it }
    private fun ResultSet.lng(c: String): Long? = getLong(c).let { if (wasNull()) null else it }
    private fun ResultSet.int(c: String): Int? = getInt(c).let { if (wasNull()) null else it }
    private fun now() = System.currentTimeMillis()

    // ---------- users & tokens ----------
    data class UserRow(val dto: UserDto, val pwHash: String)

    private fun userRow(rs: ResultSet) = UserRow(
        UserDto(rs.getLong("id"), rs.getString("username"), rs.getString("display_name"), rs.getInt("is_admin") == 1),
        rs.getString("pw_hash"),
    )

    fun userCount(): Int = q { one("SELECT COUNT(*) c FROM users") { it.getInt("c") } ?: 0 }
    fun userByName(name: String): UserRow? = q { one("SELECT * FROM users WHERE username=?", name, map = ::userRow) }
    fun userById(id: Long): UserRow? = q { one("SELECT * FROM users WHERE id=?", id, map = ::userRow) }
    fun users(): List<UserDto> = q { list("SELECT * FROM users ORDER BY username") { userRow(it).dto } }

    fun createUser(username: String, displayName: String, pwHash: String, admin: Boolean): Long = q {
        exec("INSERT INTO users(username, display_name, pw_hash, is_admin, created_at) VALUES(?,?,?,?,?)",
            username, displayName.ifBlank { username }, pwHash, admin, now())
        one("SELECT last_insert_rowid() id") { it.getLong("id") }!!
    }

    fun setPassword(userId: Long, pwHash: String) = tx {
        exec("UPDATE users SET pw_hash=? WHERE id=?", pwHash, userId)
        exec("DELETE FROM tokens WHERE user_id=?", userId)
    }

    /** Returns an error message, or null when saved. */
    fun updateUser(id: Long, e: UserEdit, pwHash: String?): String? = tx {
        val cur = one("SELECT * FROM users WHERE id=?", id, map = ::userRow) ?: return@tx "no such user"
        if (cur.dto.isAdmin && !e.isAdmin && (one("SELECT COUNT(*) c FROM users WHERE is_admin=1") { it.getInt("c") } ?: 0) <= 1)
            return@tx "there must be at least one admin"
        val clash = one("SELECT id FROM users WHERE username=? AND id<>?", e.username, id) { it.getLong("id") }
        if (clash != null) return@tx "username taken"
        exec("UPDATE users SET username=?, display_name=?, is_admin=? WHERE id=?", e.username, e.displayName.ifBlank { e.username }, e.isAdmin, id)
        if (pwHash != null) {
            exec("UPDATE users SET pw_hash=? WHERE id=?", pwHash, id)
            exec("DELETE FROM tokens WHERE user_id=?", id)
        }
        null
    }

    fun deleteUser(id: Long) = tx {
        exec("UPDATE trips SET user_id=(SELECT MIN(id) FROM users WHERE is_admin=1 AND id<>?) WHERE user_id=?", id, id)
        exec("DELETE FROM users WHERE id=?", id)
    }

    fun addToken(hash: String, userId: Long, device: String) = q {
        exec("INSERT INTO tokens(hash, user_id, device, created_at, last_used_at) VALUES(?,?,?,?,?)", hash, userId, device, now(), now())
    }

    fun userForToken(hash: String): UserDto? = q {
        val u = one("SELECT u.* FROM tokens t JOIN users u ON u.id=t.user_id WHERE t.hash=?", hash) { userRow(it).dto }
        if (u != null) exec("UPDATE tokens SET last_used_at=? WHERE hash=? AND last_used_at<?", now(), hash, now() - 60_000)
        u
    }

    fun deleteToken(hash: String) = q { exec("DELETE FROM tokens WHERE hash=?", hash) }

    // ---------- vehicles ----------
    private fun vehicle(rs: ResultSet) = VehicleDto(
        id = rs.getLong("id"), name = rs.getString("name"), make = rs.getString("make"), model = rs.getString("model"),
        year = rs.int("year"), vin = rs.getString("vin"), adapterMac = rs.getString("adapter_mac"),
        displacementL = rs.dbl("displacement_l"), tankL = rs.dbl("tank_l"), odometerKm = rs.dbl("odometer_km"),
        notes = rs.getString("notes"), odometerConfirmedAt = rs.lng("odo_confirmed_at"),
    )

    private fun Connection.withOdometer(v: VehicleDto): VehicleDto {
        val o = odometerAt(v.id, now()) ?: return v
        return v.copy(odometerEstKm = o.km, odometerAnchorAt = o.anchorAt, odometerAnchorSource = o.source, kmSinceAnchor = o.added)
    }

    fun vehicles(): List<VehicleDto> = q { list("SELECT * FROM vehicles WHERE archived=0 ORDER BY name", map = ::vehicle).map { withOdometer(it) } }
    fun vehicle(id: Long): VehicleDto? = q { one("SELECT * FROM vehicles WHERE id=? AND archived=0", id, map = ::vehicle)?.let { withOdometer(it) } }

    data class Odometer(val km: Double, val anchorAt: Long, val source: String, val added: Double)

    /** Distance from finished trip summaries that started in (after, upTo]. */
    private fun Connection.tripKm(vehicleId: Long, after: Long, upTo: Long): Double =
        one("""SELECT COALESCE(SUM(json_extract(summary, '$.distanceKm')), 0) d FROM trips
            WHERE vehicle_id=? AND summary IS NOT NULL AND started_at>? AND started_at<=?""", vehicleId, after, upTo) { it.getDouble("d") } ?: 0.0

    /**
     * Estimated odometer at time [t]: the nearest reading at or before [t] (confirmed in the garage,
     * logged with an entry, or reported by the car) plus trip distance since. With no earlier reading,
     * works back from the first later one.
     */
    private fun Connection.odometerAt(vehicleId: Long, t: Long): Odometer? {
        data class A(val t: Long, val km: Double, val src: String)
        val anchors = buildList {
            one("SELECT odometer_km, odo_confirmed_at FROM vehicles WHERE id=?", vehicleId) { rs ->
                val km = rs.dbl("odometer_km"); val at = rs.lng("odo_confirmed_at")
                if (km != null && at != null) A(at, km, "confirmed") else null
            }?.let { add(it) }
            addAll(list("SELECT t, odometer_km FROM events WHERE vehicle_id=? AND odometer_km IS NOT NULL", vehicleId) { A(it.getLong("t"), it.getDouble("odometer_km"), "log") })
            one("""SELECT s.t, s.v FROM samples s JOIN trips tr ON tr.id=s.trip_id WHERE tr.vehicle_id=? AND s.k='odometer'
                ORDER BY s.t DESC LIMIT 1""", vehicleId) { A(it.getLong("t"), it.getDouble("v"), "car") }?.let { add(it) }
        }
        if (anchors.isEmpty()) return null
        val before = anchors.filter { it.t <= t }.maxByOrNull { it.t }
        if (before != null) { val add = tripKm(vehicleId, before.t, t); return Odometer(before.km + add, before.t, before.src, add) }
        val after = anchors.minBy { it.t }
        val back = tripKm(vehicleId, t, after.t)
        return Odometer(after.km - back, after.t, after.src, -back)
    }

    fun odometerAtTime(vehicleId: Long, t: Long): Double? = q { odometerAt(vehicleId, t)?.km }

    fun saveVehicle(v: VehicleDto): VehicleDto = q {
        val id = if (v.id == 0L) {
            exec("""INSERT INTO vehicles(name, make, model, year, vin, adapter_mac, displacement_l, tank_l, odometer_km, odo_confirmed_at, notes, created_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""", v.name, v.make, v.model, v.year, v.vin, v.adapterMac?.uppercase(),
                v.displacementL, v.tankL, v.odometerKm, if (v.odometerKm != null) v.odometerConfirmedAt ?: now() else null, v.notes, now())
            one("SELECT last_insert_rowid() id") { it.getLong("id") }!!
        } else {
            exec("""UPDATE vehicles SET name=?, make=?, model=?, year=?, vin=?, adapter_mac=?, displacement_l=?, tank_l=?, notes=? WHERE id=?""",
                v.name, v.make, v.model, v.year, v.vin, v.adapterMac?.uppercase(), v.displacementL, v.tankL, v.notes, v.id)
            // Only a newer confirmation changes the odometer, so a phone resending a cached vehicle can't undo one.
            if (v.odometerKm != null && v.odometerConfirmedAt != null)
                exec("UPDATE vehicles SET odometer_km=?, odo_confirmed_at=? WHERE id=? AND COALESCE(odo_confirmed_at, 0) < ?",
                    v.odometerKm, v.odometerConfirmedAt, v.id, v.odometerConfirmedAt)
            v.id
        }
        withOdometer(one("SELECT * FROM vehicles WHERE id=?", id, map = ::vehicle)!!)
    }

    fun archiveVehicle(id: Long) = q { exec("UPDATE vehicles SET archived=1 WHERE id=?", id) }

    // ---------- trips & data ----------
    private fun trip(rs: ResultSet) = TripDto(
        id = rs.getString("id"), vehicleId = rs.getLong("vehicle_id"), userId = rs.getLong("user_id"),
        driver = rs.getString("driver") ?: "", startedAt = rs.getLong("started_at"), endedAt = rs.lng("ended_at"),
        lastDataAt = rs.lng("last_data_at"), protocol = rs.getString("protocol"),
        summary = rs.getString("summary")?.let { MotusJson.decodeFromString<TripSummary>(it) },
    )

    private val tripSelect = "SELECT t.*, u.display_name driver FROM trips t LEFT JOIN users u ON u.id=t.user_id"

    fun trip(id: String): TripDto? = q { one("$tripSelect WHERE t.id=?", id, map = ::trip) }

    fun trips(vehicleId: Long, from: Long, to: Long, limit: Int): List<TripDto> = q {
        list("$tripSelect WHERE t.vehicle_id=? AND t.started_at BETWEEN ? AND ? ORDER BY t.started_at DESC LIMIT ?",
            vehicleId, from, to, limit, map = ::trip)
    }

    fun liveTrips(since: Long): List<TripDto> = q {
        list("$tripSelect WHERE t.ended_at IS NULL AND t.last_data_at > ? ORDER BY t.last_data_at DESC", since, map = ::trip)
    }

    /** Returns false if the trip already exists for a different vehicle. */
    fun startTrip(s: TripStart, userId: Long): Boolean = tx {
        val existing = one("SELECT vehicle_id FROM trips WHERE id=?", s.id) { it.getLong("vehicle_id") }
        if (existing != null) return@tx existing == s.vehicleId
        exec("INSERT INTO trips(id, vehicle_id, user_id, started_at, last_data_at, protocol, supported) VALUES(?,?,?,?,?,?,?)",
            s.id, s.vehicleId, userId, s.startedAt, s.startedAt, s.protocol, s.supportedPids.joinToString(","))
        true
    }

    /**
     * Stores a batch. Samples and GPS points already stored (same trip, key, time) are
     * skipped, so the app may resend or regroup batches freely. Returns the new samples.
     */
    fun ingest(b: DataBatch): List<Sample> = tx {
        exec("INSERT OR IGNORE INTO batches(trip_id, seq) VALUES(?,?)", b.tripId, b.seq)
        val fresh = mutableListOf<Sample>()
        if (b.samples.isNotEmpty()) prepareStatement("INSERT OR IGNORE INTO samples(trip_id, t, k, v) VALUES(?,?,?,?)").use { st ->
            for (s in b.samples) {
                if (s.v.isNaN() || s.v.isInfinite()) continue
                st.setString(1, b.tripId); st.setLong(2, s.t); st.setString(3, s.k); st.setDouble(4, s.v)
                if (st.executeUpdate() == 1) fresh += s
            }
        }
        if (b.gps.isNotEmpty()) prepareStatement("INSERT OR IGNORE INTO gps(trip_id, t, lat, lon, alt, speed, acc) VALUES(?,?,?,?,?,?,?)").use { st ->
            for (g in b.gps) {
                st.setString(1, b.tripId); st.setLong(2, g.t); st.setDouble(3, g.lat); st.setDouble(4, g.lon)
                st.bind(5, g.alt); st.bind(6, g.speed); st.bind(7, g.acc); st.addBatch()
            }
            st.executeBatch()
        }
        val lastT = (b.samples.maxOfOrNull { it.t } ?: 0L).coerceAtLeast(b.gps.maxOfOrNull { it.t } ?: 0L)
        if (lastT > 0) exec("UPDATE trips SET last_data_at=MAX(COALESCE(last_data_at,0), ?), dirty=1 WHERE id=?", lastT, b.tripId)
        if (b.endedAt != null) exec("UPDATE trips SET ended_at=?, dirty=1 WHERE id=?", b.endedAt, b.tripId)
        fresh
    }

    fun samples(tripId: String, keys: List<String>?): Map<String, List<DoubleArray>> = q {
        val rows = if (keys.isNullOrEmpty()) list("SELECT t, k, v FROM samples WHERE trip_id=? ORDER BY t", tripId) {
            Triple(it.getString("k"), it.getLong("t"), it.getDouble("v"))
        } else list("SELECT t, k, v FROM samples WHERE trip_id=? AND k IN (${keys.joinToString(",") { "?" }}) ORDER BY t",
            tripId, *keys.toTypedArray()) { Triple(it.getString("k"), it.getLong("t"), it.getDouble("v")) }
        rows.groupBy({ it.first }, { doubleArrayOf(it.second.toDouble(), it.third) })
    }

    fun rawSamples(tripId: String): List<Sample> = q {
        list("SELECT t, k, v FROM samples WHERE trip_id=?", tripId) { Sample(it.getLong("t"), it.getString("k"), it.getDouble("v")) }
    }

    fun gps(tripId: String): List<GpsPoint> = q {
        list("SELECT * FROM gps WHERE trip_id=? ORDER BY t", tripId) {
            GpsPoint(it.getLong("t"), it.getDouble("lat"), it.getDouble("lon"), it.dbl("alt"), it.dbl("speed")?.toFloat(), it.dbl("acc")?.toFloat())
        }
    }

    /** Latest value of every key in a trip, for a dashboard joining mid-drive. */
    fun latest(tripId: String): List<Sample> = q {
        list("SELECT k, MAX(t) t, v FROM samples WHERE trip_id=? GROUP BY k", tripId) {
            Sample(it.getLong("t"), it.getString("k"), it.getDouble("v"))
        }
    }

    fun deleteTrip(id: String) = q { exec("DELETE FROM trips WHERE id=?", id) }

    /** Reassigns a trip's driver and/or car. Rolled-up minutes of the trip move with it. */
    fun editTrip(id: String, e: TripEdit) = tx {
        val t = one("$tripSelect WHERE t.id=?", id, map = ::trip) ?: return@tx
        e.userId?.let { exec("UPDATE trips SET user_id=? WHERE id=?", it, id) }
        val nv = e.vehicleId
        if (nv != null && nv != t.vehicleId) {
            exec("UPDATE trips SET vehicle_id=? WHERE id=?", nv, id)
            exec("UPDATE insights SET vehicle_id=? WHERE trip_id=?", nv, id)
            val from = t.startedAt / 60000; val to = (t.endedAt ?: t.lastDataAt ?: t.startedAt) / 60000
            exec("""INSERT INTO rollups(vehicle_id, k, minute, n, mn, mx, avg)
                SELECT ?, k, minute, n, mn, mx, avg FROM rollups WHERE vehicle_id=? AND minute BETWEEN ? AND ?
                ON CONFLICT(vehicle_id, k, minute) DO UPDATE SET
                  avg=(rollups.avg*rollups.n + excluded.avg*excluded.n)/(rollups.n+excluded.n),
                  n=rollups.n+excluded.n, mn=MIN(rollups.mn, excluded.mn), mx=MAX(rollups.mx, excluded.mx)""", nv, t.vehicleId, from, to)
            exec("DELETE FROM rollups WHERE vehicle_id=? AND minute BETWEEN ? AND ?", t.vehicleId, from, to)
        }
    }

    data class TripWork(val id: String, val startedAt: Long, val endedAt: Long?, val rolled: Boolean)

    fun dirtyTrips(quietBefore: Long): List<TripWork> = q {
        list("SELECT id, started_at, ended_at, rolled FROM trips WHERE dirty=1 AND (ended_at IS NOT NULL OR last_data_at < ?)", quietBefore) {
            TripWork(it.getString("id"), it.getLong("started_at"), it.lng("ended_at"), it.getInt("rolled") == 1)
        }
    }

    fun saveSummary(id: String, s: TripSummary) = q {
        exec("UPDATE trips SET summary=?, dirty=0 WHERE id=?", MotusJson.encodeToString(s), id)
    }

    /** Close trips that stopped sending data (phone died, app killed). */
    fun closeStale(before: Long): Int = q {
        exec("UPDATE trips SET ended_at=last_data_at, dirty=1 WHERE ended_at IS NULL AND last_data_at < ?", before)
    }

    /**
     * Retention: fold raw samples of trips older than [before] into per-minute rollups,
     * delete the raw rows, and thin GPS to one point per 10 s.
     */
    fun rollUp(before: Long): Int = tx {
        val ids = list("SELECT id FROM trips WHERE rolled=0 AND started_at < ? AND ended_at IS NOT NULL AND dirty=0", before) { it.getString("id") }
        for (id in ids) {
            exec("""INSERT INTO rollups(vehicle_id, k, minute, n, mn, mx, avg)
                SELECT tr.vehicle_id, s.k, s.t/60000, COUNT(*), MIN(s.v), MAX(s.v), AVG(s.v)
                FROM samples s JOIN trips tr ON tr.id=s.trip_id WHERE s.trip_id=? GROUP BY s.k, s.t/60000
                ON CONFLICT(vehicle_id, k, minute) DO UPDATE SET
                  avg=(rollups.avg*rollups.n + excluded.avg*excluded.n)/(rollups.n+excluded.n),
                  n=rollups.n+excluded.n, mn=MIN(rollups.mn, excluded.mn), mx=MAX(rollups.mx, excluded.mx)""", id)
            exec("DELETE FROM samples WHERE trip_id=?", id)
            exec("DELETE FROM gps WHERE trip_id=? AND rowid NOT IN (SELECT MIN(rowid) FROM gps WHERE trip_id=? GROUP BY t/10000)", id, id)
            exec("DELETE FROM batches WHERE trip_id=?", id)
            exec("UPDATE trips SET rolled=1 WHERE id=?", id)
        }
        ids.size
    }

    /**
     * Time series of one key across all of a vehicle's trips, bucketed. Raw samples and
     * rollups are combined so long ranges keep working after retention kicks in.
     * Each row: [bucketStartMs, avg, min, max, n].
     */
    fun series(vehicleId: Long, k: String, from: Long, to: Long, bucketMs: Long): List<DoubleArray> = q {
        val b = bucketMs.coerceAtLeast(60_000)
        val raw = list("""SELECT (s.t/?)*? b, AVG(s.v) a, MIN(s.v) mn, MAX(s.v) mx, COUNT(*) n FROM samples s
            JOIN trips tr ON tr.id=s.trip_id WHERE tr.vehicle_id=? AND s.k=? AND s.t BETWEEN ? AND ? GROUP BY b""",
            b, b, vehicleId, k, from, to) { doubleArrayOf(it.getLong("b").toDouble(), it.getDouble("a"), it.getDouble("mn"), it.getDouble("mx"), it.getLong("n").toDouble()) }
        val rolled = list("""SELECT ((minute*60000)/?)*? b, SUM(avg*n)/SUM(n) a, MIN(mn) mn, MAX(mx) mx, SUM(n) n FROM rollups
            WHERE vehicle_id=? AND k=? AND minute BETWEEN ? AND ? GROUP BY b""",
            b, b, vehicleId, k, from / 60000, to / 60000) { doubleArrayOf(it.getLong("b").toDouble(), it.getDouble("a"), it.getDouble("mn"), it.getDouble("mx"), it.getLong("n").toDouble()) }
        (raw + rolled).groupBy { it[0] }.map { (bucket, rows) ->
            val n = rows.sumOf { it[4] }
            doubleArrayOf(bucket, rows.sumOf { it[1] * it[4] } / n, rows.minOf { it[2] }, rows.maxOf { it[3] }, n)
        }.sortedBy { it[0] }
    }

    // ---------- events ----------
    private fun event(rs: ResultSet) = EventDto(
        id = rs.getString("id"), vehicleId = rs.getLong("vehicle_id"), userId = rs.lng("user_id"),
        author = rs.getString("author") ?: "", t = rs.getLong("t"), type = rs.getString("type"),
        odometerKm = rs.dbl("odometer_km"), data = MotusJson.decodeFromString<JsonObject>(rs.getString("data")),
    )

    fun events(vehicleId: Long, from: Long, to: Long): List<EventDto> = q {
        list("""SELECT e.*, u.display_name author FROM events e LEFT JOIN users u ON u.id=e.user_id
            WHERE e.vehicle_id=? AND e.t BETWEEN ? AND ? ORDER BY e.t DESC""", vehicleId, from, to, map = ::event)
    }

    fun event(id: String): EventDto? = q {
        one("SELECT e.*, u.display_name author FROM events e LEFT JOIN users u ON u.id=e.user_id WHERE e.id=?", id, map = ::event)
    }

    fun saveEvent(e: EventDto, userId: Long) = tx {
        exec("""INSERT INTO events(id, vehicle_id, user_id, t, type, odometer_km, data, created_at) VALUES(?,?,?,?,?,?,?,?)
            ON CONFLICT(id) DO UPDATE SET t=excluded.t, type=excluded.type, odometer_km=excluded.odometer_km, data=excluded.data""",
            e.id, e.vehicleId, userId, e.t, e.type, e.odometerKm, MotusJson.encodeToString(e.data), now())
        // A logged service whose kind matches a maintenance item restarts that item's interval.
        if (e.type == EventTypes.MAINTENANCE) {
            val kind = (e.data["kind"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (kind != null) {
                val km = e.odometerKm ?: odometerAt(e.vehicleId, e.t)?.km
                exec("""UPDATE maintenance SET last_at=?, last_km=? WHERE vehicle_id=? AND name=? COLLATE NOCASE
                    AND COALESCE(last_at, 0) <= ?""", e.t, km, e.vehicleId, kind, e.t)
            }
        }
    }

    fun deleteEvent(id: String) = q { exec("DELETE FROM events WHERE id=?", id) }

    // ---------- maintenance ----------
    private fun Connection.maintenanceItem(rs: ResultSet, odoNow: Double?): MaintenanceItem {
        val it = MaintenanceItem(id = rs.getLong("id"), vehicleId = rs.getLong("vehicle_id"), name = rs.getString("name"),
            intervalKm = rs.dbl("interval_km"), intervalDays = rs.int("interval_days"), lastKm = rs.dbl("last_km"),
            lastAt = rs.lng("last_at"), notes = rs.getString("notes"))
        return Maintenance.status(it, odoNow, now())
    }

    fun maintenance(vehicleId: Long): List<MaintenanceItem> = q {
        val odo = odometerAt(vehicleId, now())?.km
        list("SELECT * FROM maintenance WHERE vehicle_id=? ORDER BY name", vehicleId) { maintenanceItem(it, odo) }
    }

    fun maintenanceItem(id: Long): MaintenanceItem? = q {
        val vid = one("SELECT vehicle_id FROM maintenance WHERE id=?", id) { it.getLong("vehicle_id") } ?: return@q null
        val odo = odometerAt(vid, now())?.km
        one("SELECT * FROM maintenance WHERE id=?", id) { maintenanceItem(it, odo) }
    }

    fun saveMaintenance(m: MaintenanceItem): Long = q {
        if (m.id == 0L) {
            exec("INSERT INTO maintenance(vehicle_id, name, interval_km, interval_days, last_km, last_at, notes, created_at) VALUES(?,?,?,?,?,?,?,?)",
                m.vehicleId, m.name, m.intervalKm, m.intervalDays, m.lastKm, m.lastAt, m.notes, now())
            one("SELECT last_insert_rowid() id") { it.getLong("id") }!!
        } else {
            exec("UPDATE maintenance SET name=?, interval_km=?, interval_days=?, last_km=?, last_at=?, notes=? WHERE id=?",
                m.name, m.intervalKm, m.intervalDays, m.lastKm, m.lastAt, m.notes, m.id)
            m.id
        }
    }

    fun deleteMaintenance(id: Long) = q { exec("DELETE FROM maintenance WHERE id=?", id) }

    // ---------- Claude insights ----------
    private fun insight(rs: ResultSet) = InsightDto(
        id = rs.getLong("id"), vehicleId = rs.getLong("vehicle_id"), kind = rs.getString("kind"),
        periodStart = rs.getLong("period_start"), periodEnd = rs.getLong("period_end"), tripId = rs.getString("trip_id"),
        model = rs.getString("model"), inputTokens = rs.getLong("input_tokens"), outputTokens = rs.getLong("output_tokens"),
        text = rs.getString("text"), createdAt = rs.getLong("created_at"),
    )

    fun insights(vehicleId: Long, limit: Int): List<InsightDto> = q {
        list("SELECT * FROM insights WHERE vehicle_id=? ORDER BY period_start DESC, created_at DESC LIMIT ?", vehicleId, limit, map = ::insight)
    }

    fun insightFor(vehicleId: Long, kind: String, periodStart: Long): InsightDto? = q {
        one("SELECT * FROM insights WHERE vehicle_id=? AND kind=? AND period_start=?", vehicleId, kind, periodStart, map = ::insight)
    }

    fun insightForTrip(tripId: String): InsightDto? = q { one("SELECT * FROM insights WHERE kind='drive' AND trip_id=?", tripId, map = ::insight) }

    fun saveInsight(i: InsightDto): InsightDto = q {
        exec("""INSERT INTO insights(vehicle_id, kind, period_start, period_end, trip_id, model, input_tokens, output_tokens, text, created_at)
            VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(vehicle_id, kind, period_start) DO UPDATE SET period_end=excluded.period_end,
            model=excluded.model, input_tokens=excluded.input_tokens, output_tokens=excluded.output_tokens, text=excluded.text,
            created_at=excluded.created_at""",
            i.vehicleId, i.kind, i.periodStart, i.periodEnd, i.tripId, i.model, i.inputTokens, i.outputTokens, i.text, now())
        one("SELECT * FROM insights WHERE vehicle_id=? AND kind=? AND period_start=?", i.vehicleId, i.kind, i.periodStart, map = ::insight)!!
    }

    fun insightsSince(t: Long): Int = q { one("SELECT COUNT(*) c FROM insights WHERE created_at > ?", t) { it.getInt("c") } ?: 0 }

    fun deleteInsight(id: Long) = q { exec("DELETE FROM insights WHERE id=?", id) }

    // ---------- car scans ----------
    fun saveScan(r: ScanReport, userId: Long, queries: Int, answered: Int) = q {
        exec("INSERT OR IGNORE INTO scans(vehicle_id, user_id, taken_at, protocol, queries, answered, report) VALUES(?,?,?,?,?,?,?)",
            r.vehicleId, userId, r.takenAt, r.protocol, queries, answered, MotusJson.encodeToString(ScanReport.serializer(), r))
    }

    fun scans(vehicleId: Long): List<ScanInfo> = q {
        list("""SELECT s.id, s.vehicle_id, s.taken_at, s.protocol, s.queries, s.answered, u.display_name by_name FROM scans s
            LEFT JOIN users u ON u.id=s.user_id WHERE s.vehicle_id=? ORDER BY s.taken_at DESC""", vehicleId) {
            ScanInfo(it.getLong("id"), it.getLong("vehicle_id"), it.getLong("taken_at"), it.getString("protocol"), it.getInt("queries"), it.getInt("answered"), it.getString("by_name") ?: "")
        }
    }

    fun scanReport(id: Long): String? = q { one("SELECT report FROM scans WHERE id=?", id) { it.getString("report") } }

    fun close() = conn.close()
}
