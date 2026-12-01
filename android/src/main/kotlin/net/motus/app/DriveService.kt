package net.motus.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.motus.app.data.Prefs
import net.motus.app.obd.*
import net.motus.shared.*
import java.util.UUID

enum class Status { IDLE, CONNECTING, STANDBY, DRIVING }

data class DriveState(
    val status: Status = Status.IDLE,
    val message: String? = null,
    val error: String? = null,
    val vehicleId: Long = -1,
    val vehicleName: String = "",
    val protocol: String = "",
    /** "6"/"A6" etc. from ATDPN; CAN cars can try clearing single codes. */
    val protocolNumber: String = "",
    val vin: String? = null,
    val tripId: String? = null,
    val tripStartedAt: Long? = null,
    val latest: Map<String, Double> = emptyMap(),
    /** Recent values for live charts: key -> (time, value), last few minutes. */
    val history: Map<String, List<Pair<Long, Double>>> = emptyMap(),
    val codes: Codes? = null,
    val busy: String? = null,
    val pollHz: Double = 0.0,
    val scanSummary: String? = null,
    /** Set when the car refused to clear single codes, so the UI can offer clearing everything. */
    val clearOffer: ClearOffer? = null,
    /** Auto-start is on: the service is watching for the engine to start. */
    val watching: Boolean = false,
)

data class ClearOffer(val codes: List<String>, val reason: String)

/** Requests from the UI that need the adapter, run between polling cycles. */
sealed interface DriveRequest {
    data object ReadCodes : DriveRequest
    /** Clear [codes] one by one where the car allows it, or everything when [all]. */
    data class ClearCodes(val codes: List<String>, val all: Boolean) : DriveRequest
    data object Scan : DriveRequest
}

object Drive {
    internal val _state = MutableStateFlow(DriveState())
    val state: StateFlow<DriveState> = _state
    internal val requests = Channel<DriveRequest>(Channel.UNLIMITED)

    fun start(ctx: Context, adapter: String, vehicleId: Long) {
        val i = Intent(ctx, DriveService::class.java).setAction(DriveService.START)
            .putExtra("adapter", adapter).putExtra("vehicle", vehicleId)
        ContextCompat.startForegroundService(ctx, i)
    }

    fun stop(ctx: Context) {
        ctx.startService(Intent(ctx, DriveService::class.java).setAction(DriveService.STOP))
    }

    /** Starts (or pokes) the background watch that connects by itself when the engine starts. */
    fun watch(ctx: Context) {
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, DriveService::class.java).setAction(DriveService.WATCH)) }
            .onFailure { android.util.Log.w("motus", "couldn't start the watch: $it") }
    }

    fun unwatch(ctx: Context) {
        if (_state.value.watching || _state.value.status != Status.IDLE)
            ctx.startService(Intent(ctx, DriveService::class.java).setAction(DriveService.UNWATCH))
    }

    /** Something happened that makes the car likely nearby (charger, car stereo, screen on): probe now. */
    internal val nudges = Channel<Unit>(Channel.CONFLATED)
    fun nudge() { nudges.trySend(Unit) }

    fun request(r: DriveRequest) { requests.trySend(r) }

    fun dismissClearOffer() { _state.update { it.copy(clearOffer = null) } }
}

class DriveService : LifecycleService() {
    private val app get() = application as MotusApp
    private var job: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private var location: LocationManager? = null
    private val gpsBuffer = mutableListOf<GpsPoint>()
    private val locListener = LocationListener { l: Location ->
        synchronized(gpsBuffer) {
            gpsBuffer += GpsPoint(l.time, l.latitude, l.longitude,
                if (l.hasAltitude()) l.altitude else null, if (l.hasSpeed()) l.speed else null, if (l.hasAccuracy()) l.accuracy else null)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            START -> {
                if (job?.isActive == true) return START_NOT_STICKY
                goForeground("Connecting to the adapter…")
                val adapter = intent.getStringExtra("adapter") ?: return START_NOT_STICKY.also { if (!watching) stopSelf() }
                val vehicleId = intent.getLongExtra("vehicle", -1)
                job = lifecycleScope.launch { run(adapter, vehicleId) }
            }
            STOP -> {
                // Disconnecting by hand while the engine runs shouldn't be undone by the watch a minute later.
                if (job?.isActive == true) holdUntilEngineOff()
                job?.cancel(); if (job == null && !watching) stopSelf()
            }
            WATCH -> {
                if (!watching) startWatch() else Drive.nudge()
                return START_STICKY
            }
            UNWATCH -> stopWatch()
            else -> if (intent == null && app.prefs.autoStart) { startWatch(); return START_STICKY } // restarted by the system
        }
        return if (watching) START_STICKY else START_NOT_STICKY
    }

    private fun hasPerm(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun goForeground(text: String) {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        startForeground(NOTIFY_ID, notification(text), type)
    }

    // ---------- watch: connect by itself when the engine starts ----------
    private var watching = false
    private var watchJob: Job? = null
    /** Set after a session ends (or a manual disconnect) until the adapter shows the engine has stopped. */
    private var holdSince = 0L

    private fun holdUntilEngineOff() { holdSince = System.currentTimeMillis() }

    private val triggers = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { Drive.nudge() }
    }

    private fun watchNotification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, MotusApp.WATCH_CHANNEL)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle("Mōtus").setContentText(text)
            .setContentIntent(open).setOngoing(true).build()
    }

    private fun startWatch() {
        if (!hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) {
            // Started with startForegroundService, so it must go foreground before stopping or Android kills the app.
            if (job == null) { runCatching { startForeground(NOTIFY_ID, watchNotification("Mōtus needs Bluetooth access")) }; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            return
        }
        watching = true
        if (job?.isActive != true)
            startForeground(NOTIFY_ID, watchNotification("Watching for your car · starts recording when the engine starts"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        set { it.copy(watching = true) }
        ContextCompat.registerReceiver(this, triggers, android.content.IntentFilter().apply {
            addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED) // e.g. the car's stereo
            addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_USER_PRESENT)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        watchJob = lifecycleScope.launch { watchLoop() }
    }

    private fun stopWatch() {
        if (!watching) { if (job == null) stopSelf(); return }
        watching = false
        watchJob?.cancel(); watchJob = null
        runCatching { unregisterReceiver(triggers) }
        WatchAlarm.cancel(this)
        set { it.copy(watching = false) }
        if (job?.isActive != true) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    }

    /** Adapters worth probing: the ones that live in a car, and the one picked last. */
    private fun candidates(): List<String> = (app.prefs.vehicles.mapNotNull { it.adapterMac } + listOfNotNull(app.prefs.adapter))
        .filter { it != Prefs.DEMO_ADAPTER }.map { it.uppercase() }.distinct()

    /**
     * Every ~40 s (sooner on a nudge), briefly connects to each known adapter and reads the battery
     * voltage, which the adapter measures itself without waking the car's computers. Above 13.2 V the
     * alternator is charging, so the engine is running: keep the connection and record. Probes are cheap
     * when the adapter is out of range (one ~5 s Bluetooth page) and leave the car alone when it's parked.
     */
    private suspend fun watchLoop() {
        var lastMaint = 0L
        while (true) {
            job?.join()
            val now = System.currentTimeMillis()
            if (now - lastMaint > 6 * 3_600_000L) { lastMaint = now; app.scope.launch { MaintenanceReminders.check(app) } }
            if (holdSince > 0 && now - holdSince > 20 * 60_000) holdSince = 0
            val bt = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
            if (bt?.isEnabled == true && app.prefs.token != null) {
                val wl = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motus:probe").apply { acquire(30_000) }
                try {
                    for (mac in candidates()) {
                        val link = probe(mac) ?: continue
                        val vid = app.prefs.vehicles.firstOrNull { it.adapterMac.equals(mac, true) }?.id ?: app.prefs.vehicleId
                        goForeground("Engine running · connecting…")
                        job = lifecycleScope.launch { run(mac, vid, link, auto = true) }
                        break
                    }
                } finally { if (wl.isHeld) wl.release() }
                if (job?.isActive == true) continue
            }
            WatchAlarm.schedule(this, 60_000)
            kotlinx.coroutines.withTimeoutOrNull(40_000) { Drive.nudges.receive() }
        }
    }

    /** Returns an open link when the engine is running, else closes it and returns null. */
    private suspend fun probe(mac: String): Link? {
        val link = runCatching { BluetoothLink.connect(mac, quick = true) }.getOrNull() ?: return null
        try {
            link.send("ATZ", 3_000); link.send("ATE0")
            val v = Elm.volts(link.send("ATRV"))
            if (v != null && v < 13.0) holdSince = 0 // engine off: the hold has done its job
            if (v != null && v >= 13.2 && holdSince == 0L) return link
        } catch (_: Exception) { }
        link.close()
        return null
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, DriveService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, MotusApp.CHANNEL)
            .setSmallIcon(R.drawable.ic_notify).setContentTitle("Mōtus").setContentText(text)
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Disconnect", stop).build())
            .build()
    }

    private var lastNotify = 0L
    private fun notifyStatus(text: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotify < 5_000) return
        lastNotify = now
        getSystemService(android.app.NotificationManager::class.java).notify(NOTIFY_ID, notification(text))
    }

    private fun set(f: (DriveState) -> DriveState) = Drive._state.update(f)

    @SuppressLint("WakelockTimeout")
    private suspend fun run(adapter: String, chosenVehicle: Long, opened: Link? = null, auto: Boolean = false) {
        var session: ObdSession? = null
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motus:drive").apply { acquire() }
        set { DriveState(status = Status.CONNECTING, message = if (auto) "Engine started · connecting…" else "Connecting to the adapter…", watching = watching) }
        try {
            val link = opened ?: if (adapter == Prefs.DEMO_ADAPTER) DemoLink() else BluetoothLink.connect(adapter)
            session = ObdSession(link)
            set { it.copy(message = "Talking to the car…") }
            session.init()

            val vehicle = resolveVehicle(session, adapter, chosenVehicle)
            set { it.copy(status = Status.STANDBY, message = null, protocol = session.protocol, protocolNumber = if (session.isCan) "6" else "3", vin = session.vin,
                vehicleId = vehicle?.id ?: -1, vehicleName = vehicle?.name ?: "Unknown vehicle") }
            if (vehicle == null) throw ObdException("Pick or add a vehicle first.")
            notifyStatus("Connected to ${vehicle.name} · waiting for the engine", force = true)
            checkCodes(session, vehicle.id, logChanges = true)
            Recorder(session, vehicle.id, auto).run()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            set { it.copy(status = Status.IDLE, error = e.message ?: e.toString(), message = null) }
        } finally {
            session?.close()
            stopGps()
            wake?.let { if (it.isHeld) it.release() }
            set { it.copy(status = Status.IDLE, tripId = null, message = it.message, busy = null) }
            if (watching) {
                // Back to watching; don't reconnect until the adapter has seen the engine stop.
                holdUntilEngineOff()
                startForeground(NOTIFY_ID, watchNotification("Watching for your car · starts recording when the engine starts"), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            job = null
        }
    }

    /** VIN match first, then the adapter that lives in the car, then the user's choice. Fills in missing VIN/adapter. */
    private fun resolveVehicle(session: ObdSession, adapter: String, chosen: Long): VehicleDto? {
        val prefs = app.prefs
        val vs = prefs.vehicles
        val byVin = session.vin?.let { v -> vs.firstOrNull { it.vin.equals(v, ignoreCase = true) } }
        val byMac = if (adapter != Prefs.DEMO_ADAPTER) vs.filter { it.adapterMac.equals(adapter, ignoreCase = true) }.singleOrNull() else null
        val v = byVin ?: vs.firstOrNull { it.id == chosen } ?: byMac ?: return null
        var updated = v
        if (v.vin == null && session.vin != null) updated = updated.copy(vin = session.vin)
        if (v.adapterMac == null && adapter != Prefs.DEMO_ADAPTER) updated = updated.copy(adapterMac = adapter.uppercase())
        if (updated != v) {
            app.uploader.vehicleUpdate(updated)
            prefs.vehicles = vs.map { if (it.id == v.id) updated else it }
        }
        prefs.vehicleId = v.id
        return updated
    }

    private fun strings(l: List<String>) = JsonArray(l.map { JsonPrimitive(it) })

    private fun event(vehicleId: Long, type: String, t: Long = System.currentTimeMillis(), data: kotlinx.serialization.json.JsonObject = buildJsonObject { }) =
        app.uploader.event(EventDto(UUID.randomUUID().toString(), vehicleId, t = t, type = type, data = data))

    /**
     * Reads codes and keeps the log in step with them:
     * - a "dtc" entry whenever the set of stored/pending codes changes;
     * - "dtc_returned" when a code cleared with Mōtus comes back;
     * - "ready" when every readiness monitor is complete again after a clear;
     * - "codes_gone" when codes vanish without Mōtus clearing them.
     */
    private suspend fun checkCodes(session: ObdSession, vehicleId: Long, logChanges: Boolean): Codes? {
        set { it.copy(busy = "Reading trouble codes…") }
        try {
            val c = session.codes()
            set { it.copy(codes = c) }
            if (!logChanges) return c
            val prefs = app.prefs
            val now = c.readAt
            val present = (c.stored + c.pending).toSet()
            val prevSig = prefs.lastDtcs(vehicleId)
            val sig = (c.stored.sorted() + listOf("|") + c.pending.sorted()).joinToString(",")
            val prevCodes = prevSig?.split(",")?.filter { it.isNotBlank() && it != "|" }?.toSet().orEmpty()

            // Codes that disappeared without Mōtus clearing them.
            val vanished = prevCodes - present
            if (vanished.isNotEmpty()) {
                val incomplete = c.readiness?.monitors?.count { it.supported && !it.complete } ?: 0
                event(vehicleId, EventTypes.CODES_GONE, now, buildJsonObject {
                    put("codes", strings(vanished.sorted()))
                    put("likely", if (incomplete >= 3 || (c.sinceClearKm ?: Double.MAX_VALUE) < 5) "cleared elsewhere (scan tool or battery disconnect)" else "erased by the car after the fault stopped")
                })
            }
            if (prevSig != sig) {
                prefs.setLastDtcs(vehicleId, sig)
                event(vehicleId, EventTypes.DTC, now, buildJsonObject {
                    put("stored", strings(c.stored)); put("pending", strings(c.pending)); put("permanent", strings(c.permanent))
                    c.readiness?.let { put("mil", it.milOn) }
                    c.freeze?.let { f -> put("freezeFrame", buildJsonObject { f.code?.let { put("code", it) }; f.values.forEach { (k, v) -> put(k, v) } }) }
                })
            }
            // Comeback watch for codes cleared with Mōtus.
            val watched = prefs.clearedCodes(vehicleId)
            for ((code, clearedAt) in watched.filterKeys { it in present }) {
                event(vehicleId, EventTypes.DTC_RETURNED, now, buildJsonObject {
                    put("code", code); put("clearedAt", clearedAt); put("days", (now - clearedAt) / 86_400_000.0)
                })
            }
            if (watched.keys.any { it in present }) prefs.setClearedCodes(vehicleId, watched.filterKeys { it !in present })
            // Inspection readiness after a clear.
            val awaiting = prefs.awaitingReadySince(vehicleId)
            val r = c.readiness
            if (awaiting > 0 && r != null && r.monitors.filter { it.supported }.all { it.complete }) {
                event(vehicleId, EventTypes.READY, now, buildJsonObject { put("days", (now - awaiting) / 86_400_000.0) })
                prefs.setAwaitingReadySince(vehicleId, 0)
            }
            return c
        } catch (e: Exception) {
            set { it.copy(error = "Couldn't read codes: ${e.message}") }
            return null
        } finally { set { it.copy(busy = null) } }
    }

    /**
     * Clears [requested] codes (or everything when [all]); snapshots codes, freeze frame and
     * readiness first, re-reads afterwards to see what really went, and logs the result.
     */
    private suspend fun clearCodes(session: ObdSession, vehicleId: Long, requested: List<String>, all: Boolean) {
        set { it.copy(busy = "Saving the freeze frame and current codes…", clearOffer = null) }
        val before = try { session.codes() } catch (e: Exception) { set { it.copy(error = "Couldn't read codes first: ${e.message}", busy = null) }; return }
        val beforeCodes = (before.stored + before.pending).distinct()
        var method = if (all) "all" else "selected"
        try {
            set { it.copy(busy = "Clearing…") }
            if (all) session.clearCodes()
            else {
                val res = session.clearSelected(requested)
                if (res.accepted.isEmpty()) {
                    set { it.copy(busy = null, clearOffer = ClearOffer(requested, res.refused.values.firstOrNull() ?: "refused")) }
                    return
                }
                if (res.refused.isNotEmpty()) method = "selected (partly refused)"
            }
        } catch (e: Exception) { set { it.copy(error = "Clearing failed: ${e.message}", busy = null) }; return }
        delay(1500)
        // Re-read with logging off; the clear itself is logged below with the full picture.
        val after = checkCodes(session, vehicleId, logChanges = false)
        val afterCodes = after?.let { (it.stored + it.pending).distinct() } ?: emptyList()
        val cleared = beforeCodes.filter { it !in afterCodes }
        val now = System.currentTimeMillis()
        event(vehicleId, EventTypes.DTC_CLEARED, now, buildJsonObject {
            put("requested", strings(if (all) beforeCodes else requested))
            put("cleared", strings(cleared)); put("remaining", strings(afterCodes)); put("method", method)
            put("permanent", strings(after?.permanent.orEmpty()))
            before.freeze?.let { f -> put("freezeFrame", buildJsonObject { f.code?.let { put("code", it) }; f.values.forEach { (k, v) -> put(k, v) } }) }
            before.readiness?.let { r -> put("monitorsIncompleteBefore", strings(r.monitors.filter { it.supported && !it.complete }.map { it.name })) }
            after?.readiness?.let { r -> put("monitorsIncompleteAfter", strings(r.monitors.filter { it.supported && !it.complete }.map { it.name })) }
        })
        val prefs = app.prefs
        prefs.setClearedCodes(vehicleId, prefs.clearedCodes(vehicleId) + cleared.associateWith { now })
        if (after?.readiness?.monitors?.any { it.supported && !it.complete } == true) prefs.setAwaitingReadySince(vehicleId, now)
        prefs.setLastDtcs(vehicleId, after?.let { (it.stored.sorted() + listOf("|") + it.pending.sorted()).joinToString(",") } ?: "")
        set { it.copy(message = when {
            cleared.isEmpty() -> "The car accepted the clear, but the codes are still there. The fault may still be active."
            afterCodes.isEmpty() -> "Cleared ${cleared.joinToString(", ")}. Logged with the freeze frame."
            else -> "Cleared ${cleared.joinToString(", ")}; still present: ${afterCodes.joinToString(", ")}."
        }) }
    }

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (location != null || !hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) return
        location = getSystemService(LocationManager::class.java).also {
            runCatching { it.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locListener, Looper.getMainLooper()) }
        }
    }

    private fun stopGps() { location?.removeUpdates(locListener); location = null }

    /**
     * Standby: watch RPM and battery closely (to catch resting and cranking voltage).
     * Driving: poll every supported PID on a schedule, upload a batch every second.
     * Engine off for 2 minutes ends the trip; 10 minutes of standby disconnects.
     */
    private inner class Recorder(val session: ObdSession, val vehicleId: Long, val auto: Boolean = false) {
        val plan = Pids.plan(session.supported)
        val fast = plan.filter { it.rate == Rate.FAST }
        val medium = plan.filter { it.rate == Rate.MEDIUM }
        val slow = plan.filter { it.rate == Rate.SLOW }
        val rpmDef = Pids.byPid[0x0C]!!
        val chartKeys = setOf("speed", "rpm", "stft1", "ltft1", "o2s1", "o2s2", "lambda1", "coolant", "batt")

        val prebuffer = ArrayDeque<Sample>() // standby samples, last 30 s
        val pending = mutableListOf<Sample>()
        var tripId: String? = null
        var seq = 0L
        var lastFlush = 0L
        var engineOffSince: Long? = null
        var standbySince = System.currentTimeMillis()
        var mi = 0; var si = 0

        fun record(k: String, v: Double, t: Long = System.currentTimeMillis()) {
            val s = Sample(t, k, v)
            if (tripId == null) { prebuffer.addLast(s); while (prebuffer.isNotEmpty() && prebuffer.first().t < t - 30_000) prebuffer.removeFirst() }
            else pending += s
            set { st ->
                val hist = if (k in chartKeys) st.history + (k to ((st.history[k] ?: emptyList()).dropWhile { it.first < t - 300_000 } + (t to v))) else st.history
                st.copy(latest = st.latest + (k to v), history = hist)
            }
        }

        fun flush(endedAt: Long? = null) {
            val id = tripId ?: return
            val gps = synchronized(gpsBuffer) { gpsBuffer.toList().also { gpsBuffer.clear() } }
            if (pending.isEmpty() && gps.isEmpty() && endedAt == null) return
            app.uploader.data(DataBatch(id, ++seq, pending.toList(), gps, endedAt))
            pending.clear(); lastFlush = System.currentTimeMillis()
        }

        fun startTrip(now: Long) {
            val id = UUID.randomUUID().toString()
            tripId = id; seq = 0
            val startedAt = prebuffer.firstOrNull()?.t ?: now
            app.uploader.startTrip(TripStart(id, vehicleId, startedAt, session.protocol, session.supported.sorted()))
            pending.addAll(prebuffer); prebuffer.clear()
            synchronized(gpsBuffer) { gpsBuffer.clear() }
            startGps()
            set { it.copy(status = Status.DRIVING, tripId = id, tripStartedAt = startedAt) }
            notifyStatus("Recording a drive", force = true)
        }

        fun endTrip(at: Long) {
            flush(endedAt = at)
            tripId = null; stopGps(); standbySince = System.currentTimeMillis()
            set { it.copy(status = Status.STANDBY, tripId = null, tripStartedAt = null, message = "Drive saved") }
            notifyStatus("Drive saved · waiting for the engine", force = true)
            app.scope.launch { delay(90_000); MaintenanceReminders.check(app, force = true) } // after the trip's summary (and distance) is in
        }

        suspend fun handleRequests() {
            while (true) {
                val r = Drive.requests.tryReceive().getOrNull() ?: return
                when (r) {
                    DriveRequest.ReadCodes -> checkCodes(session, vehicleId, logChanges = true)
                    DriveRequest.Scan -> {
                        set { it.copy(busy = "Scanning…", scanSummary = null) }
                        try {
                            val running = (Drive.state.value.latest["rpm"] ?: 0.0) >= 400
                            val entries = Scanner(session).run { step -> set { it.copy(busy = "Scanning: $step…") } }
                            app.uploader.scan(ScanReport(vehicleId, System.currentTimeMillis(), session.protocol, session.isCan, running, BuildConfig.VERSION_NAME, entries))
                            val answered = entries.count { e -> !e.reply.startsWith("(") && Elm.errorOf(e.reply.replace(" | ", "\r")) == null && !e.cmd.startsWith("AT") }
                            val bySection = entries.filter { !it.cmd.startsWith("AT") }.groupBy { it.section }
                                .mapValues { (_, l) -> l.count { e -> !e.reply.startsWith("(") && Elm.errorOf(e.reply.replace(" | ", "\r")) == null } }
                            set { it.copy(scanSummary = "Done: the car answered $answered of ${entries.count { !it.cmd.startsWith("AT") }} questions " +
                                "(standard ${bySection["mode01"] ?: 0}, self-tests ${bySection["mode06"] ?: 0}, info ${bySection["mode09"] ?: 0}, " +
                                "Toyota ${bySection["mode21"] ?: 0}, Mazda/other ${bySection["mode22"] ?: 0}). The report is uploading to your server.") }
                        } catch (e: Exception) { set { it.copy(error = "Scan failed: ${e.message}") } }
                        finally { set { it.copy(busy = null) } }
                    }
                    is DriveRequest.ClearCodes -> clearCodes(session, vehicleId, r.codes, r.all)
                }
            }
        }

        suspend fun run() {
            // Whatever ends the loop (Disconnect, adapter unplugged, error), close the trip cleanly.
            try { loop() } finally { if (tripId != null) endTrip(System.currentTimeMillis()) }
        }

        private suspend fun loop() {
            var cycles = 0; var cycleStart = System.currentTimeMillis()
            while (true) {
                handleRequests()
                val now = System.currentTimeMillis()
                if (tripId == null) {
                    // Standby: fast RPM + battery to catch the start and the cranking dip.
                    val rpm = session.read(rpmDef)
                    session.battery()?.let { record("batt", it) }
                    if (rpm != null) record("rpm", rpm)
                    if (rpm != null && rpm >= 400) { startTrip(now); continue }
                    // Started by the watch: let the adapter (and the car's battery) rest sooner.
                    val limit = if (auto) 5 else 10
                    if (now - standbySince > limit * 60_000L) { set { it.copy(message = "Disconnected after $limit minutes with the engine off") }; return }
                    delay(150)
                } else {
                    for (d in fast) session.read(d)?.let { record(d.key, it) }
                    if (medium.isNotEmpty()) { val d = medium[mi++ % medium.size]; session.read(d)?.let { record(d.key, it) } }
                    // Battery takes one slot in the slow rotation.
                    val slot = si++ % (slow.size + 1)
                    if (slot == slow.size) session.battery()?.let { record("batt", it) }
                    else { val d = slow[slot]; session.read(d)?.let { record(d.key, it) } }

                    val rpm = Drive.state.value.latest["rpm"]
                    val lastRpmT = Drive.state.value.history["rpm"]?.lastOrNull()?.first ?: 0
                    val off = rpm == null || rpm < 300 || now - lastRpmT > 5_000
                    if (off) { if (engineOffSince == null) engineOffSince = now } else engineOffSince = null
                    if (engineOffSince != null && now - engineOffSince!! > 120_000) { endTrip(engineOffSince!!); continue }
                    if (now - lastFlush >= 1_000) flush()
                    if (fast.isEmpty()) delay(500)
                    val sp = Drive.state.value.latest["speed"]
                    notifyStatus(if (sp != null) "Recording · ${if (app.prefs.usUnits) "%.0f mph".format(Metrics.mph(sp)) else "%.0f km/h".format(sp)}" else "Recording a drive")
                }
                cycles++
                if (cycles % 10 == 0) {
                    val el = (System.currentTimeMillis() - cycleStart) / 1000.0
                    set { it.copy(pollHz = (cycles / el) * (if (tripId != null) fast.size + 2 else 2)) }
                    cycles = 0; cycleStart = System.currentTimeMillis()
                }
            }
        }

    }

    override fun onDestroy() {
        job?.cancel()
        if (watching) { runCatching { unregisterReceiver(triggers) }; set { it.copy(watching = false) } }
        watchJob?.cancel()
        stopGps()
        wake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        const val START = "net.motus.app.START"
        const val STOP = "net.motus.app.STOP"
        const val WATCH = "net.motus.app.WATCH"
        const val UNWATCH = "net.motus.app.UNWATCH"
        const val NOTIFY_ID = 1
    }
}
