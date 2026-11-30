package net.motus.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import net.motus.app.*
import net.motus.app.data.ApiException
import net.motus.app.data.Prefs
import net.motus.shared.*
import java.text.DateFormat
import java.util.Date
import java.util.UUID

private val screenPad = Modifier.padding(horizontal = 16.dp)

@Composable
private fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(12.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) Text(title, color = Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        content()
    }
}

private fun errText(e: Throwable) = when (e) {
    is ApiException -> e.message ?: "Server error"
    is java.net.UnknownHostException -> "Can't reach the server (no connection?)"
    else -> e.message ?: e.toString()
}

// ---------------- Login ----------------
@Composable
fun LoginScreen(app: MotusApp, onDone: () -> Unit) {
    var server by remember { mutableStateOf(app.prefs.serverUrl) }
    var user by remember { mutableStateOf("") }
    var pw by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize().background(Bg).systemBarsPadding().imePadding().padding(24.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Spacer(Modifier.height(40.dp))
        Text("Mōtus", fontSize = 34.sp, fontWeight = FontWeight.Bold)
        Text("Sign in to your Mōtus server to save drives.", color = Muted)
        OutlinedTextField(server, { server = it }, label = { Text("Server address") }, placeholder = { Text("https://motus.example.com") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        OutlinedTextField(user, { user = it }, label = { Text("Username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(pw, { pw = it }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        error?.let { Text(it, color = Bad) }
        Button(enabled = !busy && user.isNotBlank() && pw.isNotEmpty(), modifier = Modifier.fillMaxWidth(), onClick = {
            busy = true; error = null
            scope.launch {
                try {
                    val r = app.api.login(server.trim().trimEnd('/'), user.trim(), pw, "${Build.MANUFACTURER} ${Build.MODEL}")
                    app.prefs.token = r.token; app.prefs.user = r.user
                    runCatching { app.prefs.vehicles = app.api.vehicles() }
                    app.uploader.kick(); onDone()
                } catch (e: Exception) { error = errText(e) } finally { busy = false }
            }
        }) { Text(if (busy) "Signing in…" else "Sign in") }
    }
}

// ---------------- Drive ----------------
private val driveTiles = listOf("speed", "rpm", "coolant", "batt", "load", "throttle", "stft1", "ltft1", "maf", "timing", "iat", "o2s1", "o2s2", "lambda1", "fuel", "ambient", "oilTemp", "ecuV")

@SuppressLint("MissingPermission")
@Composable
fun DriveScreen(app: MotusApp, modifier: Modifier) {
    val ctx = LocalContext.current
    val st by Drive.state.collectAsState()
    val pending by app.uploader.pending.collectAsState()
    val upErr by app.uploader.lastError.collectAsState()
    var vehicles by remember { mutableStateOf(app.prefs.vehicles) }
    var vehicleId by remember { mutableLongStateOf(app.prefs.vehicleId.takeIf { id -> vehicles.any { it.id == id } } ?: vehicles.firstOrNull()?.id ?: -1) }
    var adapter by remember { mutableStateOf(app.prefs.adapter?.takeIf { it != Prefs.DEMO_ADAPTER }) }
    var showAdd by remember { mutableStateOf(false) }
    var permMsg by remember { mutableStateOf<String?>(null) }
    val us = app.prefs.usUnits
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        runCatching { app.api.vehicles() }.onSuccess { vehicles = it; app.prefs.vehicles = it
            if (it.none { v -> v.id == vehicleId }) vehicleId = it.firstOrNull()?.id ?: -1 }
    }

    fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    var btGranted by remember { mutableStateOf(granted(Manifest.permission.BLUETOOTH_CONNECT)) }
    var gpsGranted by remember { mutableStateOf(granted(Manifest.permission.ACCESS_FINE_LOCATION)) }
    var refresh by remember { mutableIntStateOf(0) }
    // Re-check permission and the paired list whenever the app comes back (e.g. after pairing in Settings).
    LifecycleResumeEffect(Unit) {
        btGranted = granted(Manifest.permission.BLUETOOTH_CONNECT); gpsGranted = granted(Manifest.permission.ACCESS_FINE_LOCATION); refresh++
        onPauseOrDispose { }
    }

    // Ask for Bluetooth (+ location for the map, notifications for the drive notice) up front,
    // because the paired-device list can't be read without it.
    val needed = buildList {
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        btGranted = granted(Manifest.permission.BLUETOOTH_CONNECT); gpsGranted = granted(Manifest.permission.ACCESS_FINE_LOCATION); refresh++
        permMsg = if (!btGranted) "Mōtus needs the Nearby devices permission to see and talk to the adapter." else null
    }
    LaunchedEffect(Unit) { val missing = needed.filterNot(::granted); if (missing.isNotEmpty()) { if (Manifest.permission.ACCESS_FINE_LOCATION in missing) app.prefs.askedGps = true; permLauncher.launch(missing.toTypedArray()) } }

    val bonded = remember(btGranted, refresh, st.status) {
        if (!btGranted) emptyList()
        else runCatching { ctx.getSystemService(BluetoothManager::class.java).adapter.bondedDevices.map { (it.name ?: it.address) to it.address } }
            .getOrDefault(emptyList()).sortedByDescending { (n, _) -> n.contains("OBD", true) || n.contains("VEEPEAK", true) || n.contains("ELM", true) }
    }
    // Pre-select the adapter: the one used last if still paired, else anything that looks like an OBD adapter.
    LaunchedEffect(bonded) {
        if (bonded.none { it.second == adapter }) adapter = bonded.firstOrNull { (n, _) ->
            n.contains("OBD", true) || n.contains("VEEPEAK", true) || n.contains("ELM", true) || n.contains("VLINK", true)
        }?.second
    }

    fun startDrive() {
        val a = adapter ?: return
        app.prefs.adapter = a; app.prefs.vehicleId = vehicleId
        Drive.start(ctx, a, vehicleId)
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).then(screenPad), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Spacer(Modifier.height(8.dp))
        val active = st.status != Status.IDLE
        if (!active) {
            Section("Vehicle") {
                if (vehicles.isEmpty()) Text("No vehicles yet. Add the car you're in.", color = Warm)
                else Picker(vehicles.map { it.name to it.id }, vehicleId) { vehicleId = it }
                TextButton(onClick = { showAdd = true }) { Text("+ Add a vehicle") }
            }
            Section("Adapter") {
                if (!btGranted) {
                    Text("Mōtus needs the Nearby devices permission to see your paired adapter.", color = Warm, fontSize = 13.sp)
                    OutlinedButton(onClick = {
                        val missing = needed.filterNot(::granted)
                        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
                        // Android stops showing the prompt after two refusals; send them to the app's settings instead.
                        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) ctx.startActivity(
                            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                    }) { Text("Allow Bluetooth access") }
                } else if (bonded.isEmpty()) {
                    Text("No paired Bluetooth devices. Pair the adapter in Android Settings → Connected devices → Pair new device (PIN is usually 1234), then come back.", color = Warm, fontSize = 13.sp)
                } else {
                    Picker(bonded, adapter) { adapter = it }
                    Text("This lists devices paired with the phone. Pick your OBD adapter.", color = Muted, fontSize = 12.sp)
                }
            }
            if (!gpsGranted) Section("Location") {
                Text("Allow precise location so drives are recorded with a GPS track for the map. Drives still record without it.", color = Warm, fontSize = 13.sp)
                OutlinedButton(onClick = {
                    if (ActivityCompat.shouldShowRequestPermissionRationale(ctx as android.app.Activity, Manifest.permission.ACCESS_FINE_LOCATION) || !app.prefs.askedGps) {
                        app.prefs.askedGps = true
                        permLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    } else ctx.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
                }) { Text("Allow location") }
            }
            st.error?.let { Text(it, color = Bad) }
            st.message?.let { Text(it, color = Muted) }
            permMsg?.let { Text(it, color = Warm, fontSize = 13.sp) }
            val blocker = when {
                vehicles.isEmpty() || vehicleId <= 0 -> "Add or pick a vehicle to connect."
                !btGranted -> "Allow Bluetooth access to connect."
                adapter == null -> "Pick your adapter to connect."
                else -> null
            }
            Button(modifier = Modifier.fillMaxWidth().height(52.dp), enabled = blocker == null, onClick = {
                permMsg = null
                val missing = needed.filterNot(::granted)
                if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
                startDrive()
            }) { Text("Connect", fontSize = 17.sp) }
            blocker?.let { Text(it, color = Muted, fontSize = 13.sp) }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(st.vehicleName.ifBlank { "Connecting" }, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(when (st.status) {
                        Status.CONNECTING -> st.message ?: "Connecting…"
                        Status.STANDBY -> st.message ?: "Connected · start the engine to record a drive"
                        Status.DRIVING -> "Recording since " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(st.tripStartedAt ?: 0))
                        else -> ""
                    }, color = if (st.status == Status.DRIVING) Good else Muted, fontSize = 14.sp)
                }
                OutlinedButton(onClick = { Drive.stop(ctx) }) { Text("Disconnect") }
            }
            st.busy?.let { Text(it, color = Warm) }
            st.error?.let { Text(it, color = Bad, fontSize = 13.sp) }
            if (st.status != Status.CONNECTING) {
                val keys = driveTiles.filter { st.latest.containsKey(it) }
                keys.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { k -> Tile(k, st.latest[k], us, Modifier.weight(1f)) }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
                LiveChart("Speed & RPM", listOf("speed" to (st.history["speed"] ?: emptyList()), "rpm" to (st.history["rpm"] ?: emptyList())), us)
                LiveChart("Fuel trims", listOf("stft1" to (st.history["stft1"] ?: emptyList()), "ltft1" to (st.history["ltft1"] ?: emptyList())), us)
                LiveChart("Oxygen sensors", listOf("o2s1" to (st.history["o2s1"] ?: emptyList()), "o2s2" to (st.history["o2s2"] ?: emptyList()), "lambda1" to (st.history["lambda1"] ?: emptyList())), us)
                LiveChart("Battery", listOf("batt" to (st.history["batt"] ?: emptyList())), us)
                Text(listOfNotNull(st.protocol.ifBlank { null }, st.vin?.let { "VIN $it" }, if (st.pollHz > 0) "%.1f readings/s".format(st.pollHz) else null).joinToString(" · "),
                    color = Muted, fontSize = 12.sp)
            }
        }
        Text(when {
            upErr != null -> upErr!!
            pending > 0 -> "Uploading… $pending waiting"
            else -> "All data uploaded"
        }, color = if (upErr != null) Warm else Muted, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
    }

    if (showAdd) AddVehicleDialog(onDismiss = { showAdd = false }) { v ->
        scope.launch {
            try {
                val created = app.api.createVehicle(v)
                vehicles = vehicles + created; app.prefs.vehicles = vehicles; vehicleId = created.id; showAdd = false
            } catch (e: Exception) { permMsg = "Couldn't add the vehicle: ${errText(e)}" }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> Picker(options: List<Pair<String, T>>, selected: T?, onSelect: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = open, onExpandedChange = { open = it }) {
        OutlinedTextField(
            value = options.firstOrNull { it.second == selected }?.first ?: "Choose…", onValueChange = {}, readOnly = true,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) },
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (name, v) -> DropdownMenuItem(text = { Text(name) }, onClick = { onSelect(v); open = false }) }
        }
    }
}

@Composable
private fun AddVehicleDialog(onDismiss: () -> Unit, onSave: (VehicleDto) -> Unit) {
    var name by remember { mutableStateOf("") }
    var make by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var year by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Add a vehicle") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name (e.g. Corolla)") }, singleLine = true)
                OutlinedTextField(year, { year = it.filter(Char::isDigit).take(4) }, label = { Text("Year") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(make, { make = it }, label = { Text("Make") }, singleLine = true)
                OutlinedTextField(model, { model = it }, label = { Text("Model") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { onSave(VehicleDto(name = name.trim(), make = make.trim(), model = model.trim(), year = year.toIntOrNull())) }) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

// ---------------- Codes ----------------
@Composable
fun CodesScreen(app: MotusApp, modifier: Modifier) {
    val st by Drive.state.collectAsState()
    var confirmClear by remember { mutableStateOf(false) }
    val connected = st.status == Status.STANDBY || st.status == Status.DRIVING
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).then(screenPad), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Spacer(Modifier.height(8.dp))
        Text("Codes & scan", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        if (!connected) Text("Connect on the Drive tab to read codes. The key needs to be on.", color = Muted)
        st.busy?.let { Text(it, color = Warm) }
        st.message?.takeIf { it.contains("Codes", true) }?.let { Text(it, color = Good) }
        val c = st.codes
        if (c != null) {
            c.readiness?.let { r ->
                Section("Check-engine light") {
                    Text(if (r.milOn) "ON · ${r.dtcCount} code(s) reported" else "Off", color = if (r.milOn) Bad else Good, fontWeight = FontWeight.SemiBold)
                }
            }
            CodeList("Stored", c.stored)
            if (c.pending.isNotEmpty()) CodeList("Pending (seen once, not confirmed yet)", c.pending)
            if (c.permanent.isNotEmpty()) CodeList("Permanent (clear only after the car re-tests)", c.permanent)
            c.readiness?.let { r ->
                Section("Readiness monitors") {
                    Text("Emissions inspections need these complete. Clearing codes resets them.", color = Muted, fontSize = 12.sp)
                    r.monitors.filter { it.supported }.forEach { m ->
                        Row { Text(m.name, Modifier.weight(1f)); Text(if (m.complete) "Complete" else "Incomplete", color = if (m.complete) Good else Warm) }
                    }
                }
            }
            Text("Read " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(c.readAt)), color = Muted, fontSize = 12.sp)
        }
        Section("Scan this car") {
            Text("Asks the car everything it can report (about a minute, read-only) and uploads the answers to your server, so new readings can be added for this car. Best parked with the engine idling. Live recording pauses while it runs. The VIN is left out.", color = Muted, fontSize = 13.sp)
            OutlinedButton(enabled = connected && st.busy == null, onClick = { Drive.request(DriveRequest.Scan) }) { Text("Scan this car") }
            st.scanSummary?.let { Text(it, color = Good, fontSize = 13.sp) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = connected && st.busy == null, onClick = { Drive.request(DriveRequest.ReadCodes) }) { Text("Read codes") }
            OutlinedButton(enabled = connected && st.busy == null && c != null && (c.stored.isNotEmpty() || c.pending.isNotEmpty()),
                onClick = { confirmClear = true }) { Text("Clear codes", color = Bad) }
        }
    }
    if (confirmClear) AlertDialog(onDismissRequest = { confirmClear = false },
        title = { Text("Clear trouble codes?") },
        text = { Text("This turns off the check-engine light and resets all readiness monitors, so the car will fail an emissions inspection until it has been driven enough to re-test (often a few days). If the problem is still there, the codes come back. The current codes are saved in your log first.") },
        confirmButton = { TextButton(onClick = { confirmClear = false; Drive.request(DriveRequest.ClearCodes) }) { Text("Clear", color = Bad) } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } })
}

@Composable
private fun CodeList(title: String, codes: List<String>) = Section(title) {
    if (codes.isEmpty()) Text("None", color = Good)
    codes.forEach { code ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(code, fontWeight = FontWeight.Bold, color = Bad, modifier = Modifier.width(70.dp))
            Text(DtcInfo.describe(code), fontSize = 14.sp)
        }
    }
}

// ---------------- Log ----------------
@Composable
fun LogScreen(app: MotusApp, modifier: Modifier) {
    val us = app.prefs.usUnits
    val vehicles = remember { app.prefs.vehicles }
    var vehicleId by remember { mutableLongStateOf(app.prefs.vehicleId.takeIf { id -> vehicles.any { it.id == id } } ?: vehicles.firstOrNull()?.id ?: -1) }
    var type by remember { mutableStateOf(EventTypes.FILLUP) }
    var amount by remember { mutableStateOf("") }
    var price by remember { mutableStateOf("") }
    var full by remember { mutableStateOf(true) }
    var title by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("Oil change") }
    var odo by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf<String?>(null) }
    var events by remember { mutableStateOf<List<EventDto>>(emptyList()) }
    LaunchedEffect(vehicleId, saved) { if (vehicleId > 0) runCatching { events = app.api.events(vehicleId) } }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).then(screenPad), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Spacer(Modifier.height(8.dp))
        Text("Log", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        if (vehicles.isEmpty()) { Text("Add a vehicle on the Drive tab first.", color = Muted); return@Column }
        Picker(vehicles.map { it.name to it.id }, vehicleId) { vehicleId = it }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(EventTypes.FILLUP to "Fill-up", EventTypes.REPAIR to "Repair", EventTypes.MAINTENANCE to "Service", EventTypes.NOTE to "Note").forEach { (t, n) ->
                FilterChip(selected = type == t, onClick = { type = t }, label = { Text(n) })
            }
        }
        val numKb = KeyboardOptions(keyboardType = KeyboardType.Decimal)
        when (type) {
            EventTypes.FILLUP -> {
                OutlinedTextField(amount, { amount = it }, label = { Text(if (us) "Gallons" else "Litres") }, singleLine = true, keyboardOptions = numKb, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(price, { price = it }, label = { Text("Total price ($)") }, singleLine = true, keyboardOptions = numKb, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(full, { full = it }); Text("Filled to full") }
            }
            EventTypes.REPAIR -> {
                OutlinedTextField(title, { title = it }, label = { Text("What was done") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(price, { price = it }, label = { Text("Cost ($)") }, singleLine = true, keyboardOptions = numKb, modifier = Modifier.fillMaxWidth())
            }
            EventTypes.MAINTENANCE -> {
                Picker(listOf("Oil change", "Tire rotation", "Air filter", "Spark plugs", "Battery", "Brakes", "Coolant", "Other").map { it to it }, kind) { kind = it }
                OutlinedTextField(price, { price = it }, label = { Text("Cost ($)") }, singleLine = true, keyboardOptions = numKb, modifier = Modifier.fillMaxWidth())
            }
        }
        OutlinedTextField(odo, { odo = it }, label = { Text("Odometer (${if (us) "mi" else "km"}, optional)") }, singleLine = true, keyboardOptions = numKb, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(notes, { notes = it }, label = { Text(if (type == EventTypes.NOTE) "Note" else "Notes (optional)") }, modifier = Modifier.fillMaxWidth(), minLines = 2)
        Button(modifier = Modifier.fillMaxWidth(), enabled = vehicleId > 0, onClick = {
            val n = { s: String -> s.replace(',', '.').toDoubleOrNull() }
            val data = buildJsonObject {
                when (type) {
                    EventTypes.FILLUP -> { n(amount)?.let { put("liters", if (us) it / 0.264172 else it) }; n(price)?.let { put("price", it) }; put("full", full) }
                    EventTypes.REPAIR -> { put("title", title); n(price)?.let { put("cost", it) } }
                    EventTypes.MAINTENANCE -> { put("kind", kind); n(price)?.let { put("cost", it) } }
                }
                if (type == EventTypes.NOTE) put("text", notes) else if (notes.isNotBlank()) put("notes", notes)
            }
            app.uploader.event(EventDto(UUID.randomUUID().toString(), vehicleId, t = System.currentTimeMillis(), type = type,
                odometerKm = n(odo)?.let { if (us) it / 0.621371 else it }, data = data))
            amount = ""; price = ""; title = ""; odo = ""; notes = ""
            saved = "Saved " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
        }) { Text("Save entry") }
        saved?.let { Text("$it — it uploads as soon as there's a connection.", color = Good, fontSize = 13.sp) }
        if (events.isNotEmpty()) Section("Recent entries") {
            events.take(15).forEach { e ->
                Column {
                    Text("${DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(e.t))} · ${e.type.replace('_', ' ')} · ${e.author}", color = Muted, fontSize = 12.sp)
                    Text(describe(e, us), fontSize = 14.sp)
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

private fun describe(e: EventDto, us: Boolean): String {
    val d = e.data
    fun s(k: String) = d[k]?.jsonPrimitive?.contentOrNull
    fun num(k: String) = d[k]?.jsonPrimitive?.doubleOrNull
    fun list(k: String) = (d[k] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
    return when (e.type) {
        EventTypes.FILLUP -> listOfNotNull(num("liters")?.let { if (us) "%.2f gal".format(it * 0.264172) else "%.2f L".format(it) }, num("price")?.let { "$%.2f".format(it) }).joinToString(" · ")
        EventTypes.REPAIR -> listOfNotNull(s("title"), num("cost")?.let { "$%.2f".format(it) }).joinToString(" · ")
        EventTypes.MAINTENANCE -> listOfNotNull(s("kind"), num("cost")?.let { "$%.2f".format(it) }).joinToString(" · ")
        EventTypes.NOTE -> s("text") ?: ""
        EventTypes.DTC -> (list("stored") + list("pending").map { "$it (pending)" }).joinToString(", ").ifBlank { "No codes" }
        EventTypes.DTC_CLEARED -> "Codes cleared"
        else -> d.toString()
    }
}

// ---------------- Settings ----------------
@Composable
fun SettingsScreen(app: MotusApp, modifier: Modifier, onSignOut: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var us by remember { mutableStateOf(app.prefs.usUnits) }
    val pending by app.uploader.pending.collectAsState()
    var confirmOut by remember { mutableStateOf(false) }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).then(screenPad), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Spacer(Modifier.height(8.dp))
        Text("Settings", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Section("Account") {
            Text("Signed in as ${app.prefs.user?.displayName ?: "?"}")
            Text(app.prefs.serverUrl, color = Muted, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(app.prefs.serverUrl))) }) { Text("Open dashboard") }
                OutlinedButton(onClick = { confirmOut = true }) { Text("Sign out") }
            }
        }
        Section("Appearance") {
            if (Build.VERSION.SDK_INT >= 31) Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Wallpaper colours")
                    Text("Material You: accents follow your wallpaper", color = Muted, fontSize = 12.sp)
                }
                Switch(ThemeState.dynamic, { ThemeState.dynamic = it; app.prefs.dynamicColor = it })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Pure black background")
                    Text("Solid black, easiest on an OLED screen at night", color = Muted, fontSize = 12.sp)
                }
                Switch(ThemeState.pureBlack, { ThemeState.pureBlack = it; app.prefs.pureBlack = it })
            }
        }
        Section("Units") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("US units (mph, °F, mpg)", Modifier.weight(1f))
                Switch(us, { us = it; app.prefs.usUnits = it })
            }
        }
        Section("Uploads") {
            Text(if (pending == 0) "Everything is uploaded." else "$pending item(s) waiting to upload.")
            OutlinedButton(onClick = { app.uploader.kick() }) { Text("Retry now") }
        }
        var showNotes by remember { mutableStateOf(false) }
        Section("About") {
            Text("Mōtus ${BuildConfig.VERSION_NAME}")
            OutlinedButton(onClick = { showNotes = !showNotes }) { Text(if (showNotes) "Hide what's new" else "What's new") }
            if (showNotes) ReleaseNotes(remember { WhatsNew.load(ctx) })
        }
        Spacer(Modifier.height(12.dp))
    }
    if (confirmOut) AlertDialog(onDismissRequest = { confirmOut = false }, title = { Text("Sign out?") },
        text = { Text(if (pending > 0) "$pending item(s) haven't uploaded yet. They'll upload after you sign back in." else "You can sign back in any time.") },
        confirmButton = { TextButton(onClick = {
            confirmOut = false; Drive.stop(ctx)
            scope.launch { app.api.logout(); app.prefs.signOut(); onSignOut() }
        }) { Text("Sign out") } },
        dismissButton = { TextButton(onClick = { confirmOut = false }) { Text("Cancel") } })
}
