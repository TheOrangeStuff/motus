package net.motus.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.motus.shared.*
import java.io.IOException

/**
 * Everything bound for the server goes through this on-disk queue first, so nothing is
 * lost when the phone has no signal. Items are sent strictly in order (a trip is created
 * before its data). Consecutive data items for the same trip are merged into one request;
 * the server ignores samples it already has, so a resend after a failure is harmless.
 */
class Queue(ctx: Context) : SQLiteOpenHelper(ctx, "motus-queue.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE q(id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, path TEXT NOT NULL, trip TEXT, body TEXT NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}

    data class Item(val id: Long, val kind: String, val path: String, val trip: String?, val body: String)

    @Synchronized fun add(kind: String, path: String, body: String, trip: String? = null) {
        writableDatabase.insert("q", null, ContentValues().apply {
            put("kind", kind); put("path", path); put("trip", trip); put("body", body)
        })
    }

    @Synchronized fun head(limit: Int): List<Item> = readableDatabase.rawQuery(
        "SELECT id, kind, path, trip, body FROM q ORDER BY id LIMIT ?", arrayOf(limit.toString())
    ).use { c -> buildList { while (c.moveToNext()) add(Item(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4))) } }

    @Synchronized fun remove(ids: List<Long>) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("DELETE FROM q WHERE id IN (${ids.joinToString(",")})")
    }

    @Synchronized fun count(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM q", null).use { it.moveToFirst(); it.getInt(0) }
}

class Uploader(private val queue: Queue, private val api: Api, private val prefs: Prefs, scope: CoroutineScope) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val _pending = MutableStateFlow(queue.count())
    val pending: StateFlow<Int> = _pending
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    init { scope.launch { loop() } }

    fun kick() { wake.trySend(Unit) }

    fun startTrip(s: TripStart) = enqueue("trip", "/api/trips", MotusJson.encodeToString(TripStart.serializer(), s), s.id)
    fun data(b: DataBatch) = enqueue("data", "/api/data", MotusJson.encodeToString(DataBatch.serializer(), b), b.tripId)
    fun event(e: EventDto) = enqueue("event", "/api/events", MotusJson.encodeToString(EventDto.serializer(), e))
    fun scan(r: ScanReport) = enqueue("scan", "/api/vehicles/${r.vehicleId}/scans", MotusJson.encodeToString(ScanReport.serializer(), r))
    fun vehicleUpdate(v: VehicleDto) = enqueue("vehicle", "/api/vehicles/${v.id}", MotusJson.encodeToString(VehicleDto.serializer(), v))

    private fun enqueue(kind: String, path: String, body: String, trip: String? = null) {
        queue.add(kind, path, body, trip); _pending.value = queue.count(); kick()
    }

    private suspend fun loop() {
        var backoff = 2_000L
        while (true) {
            withTimeoutOrNull(30_000) { wake.receive() }
            if (prefs.token == null) continue
            while (true) {
                val items = queue.head(240)
                if (items.isEmpty()) break
                val first = items.first()
                // Merge a run of data items for the same trip into a single request.
                val run = if (first.kind == "data") items.takeWhile { it.kind == "data" && it.trip == first.trip }.take(120) else listOf(first)
                try {
                    send(run)
                    queue.remove(run.map { it.id })
                    _pending.value = queue.count(); _lastError.value = null; backoff = 2_000L
                } catch (e: ApiException) {
                    if (e.code == 401) { _lastError.value = "Signed out — log in again to upload"; break }
                    if (e.code in 400..499 && e.code != 408 && e.code != 429) {
                        // The server rejected it for good (e.g. vehicle deleted); don't block the queue forever.
                        Log.w("Motus", "Dropping ${run.size} ${first.kind} item(s): ${e.message}")
                        queue.remove(run.map { it.id }); _pending.value = queue.count(); continue
                    }
                    _lastError.value = e.message; delay(backoff); backoff = (backoff * 2).coerceAtMost(60_000)
                } catch (e: IOException) {
                    _lastError.value = "Offline — ${_pending.value} waiting"; delay(backoff); backoff = (backoff * 2).coerceAtMost(60_000)
                }
            }
        }
    }

    private suspend fun send(run: List<Queue.Item>) {
        val first = run.first()
        when {
            first.kind == "data" && run.size > 1 -> {
                val batches = run.map { MotusJson.decodeFromString(DataBatch.serializer(), it.body) }
                val merged = DataBatch(
                    tripId = first.trip!!, seq = batches.maxOf { it.seq },
                    samples = batches.flatMap { it.samples }, gps = batches.flatMap { it.gps },
                    endedAt = batches.mapNotNull { it.endedAt }.maxOrNull(),
                )
                api.postRaw(first.path, MotusJson.encodeToString(DataBatch.serializer(), merged))
            }
            first.kind == "vehicle" -> api.putRaw(first.path, first.body)
            else -> api.postRaw(first.path, first.body)
        }
    }
}
