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

    // The permission gate (PermissionGate.kt) has already made sure of Bluetooth and location.
    val needed = buildList {
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION)
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        btGranted = granted(Manifest.permission.BLUETOOTH_CONNECT); gpsGranted = granted(Manifest.permission.ACCESS_FINE_LOCATION); refresh++
        permMsg = if (!btGranted) "Mōtus needs the Nearby devices permission to see and talk to the adapter." else null
    }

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
            if (st.watching) Section("Auto-start") {
                Text("On: Mōtus connects and records by itself when an engine starts near one of your adapters. You can also connect by hand below.", color = Good, fontSize = 13.sp)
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
private enum class ClearAsk { SELECTED, ALL }

@Composable
fun CodesScreen(app: MotusApp, modifier: Modifier) {
    val st by Drive.state.collectAsState()
    val us = app.prefs.usUnits
    var ask by remember { mutableStateOf<ClearAsk?>(null) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    val connected = st.status == Status.STANDBY || st.status == Status.DRIVING
    val c = st.codes
    val all = c?.let { (it.stored + it.pending).distinct() }.orEmpty()
    LaunchedEffect(all) { selected = selected.intersect(all.toSet()) }
    val canSelect = connected && st.busy == null && Elm.isCanProtocol(st.protocolNumber)

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).then(screenPad), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Spacer(Modifier.height(8.dp))
        Text("Codes & scan", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        if (!connected) Text("Connect on the Drive tab to read codes. The key needs to be on.", color = Muted)
        st.busy?.let { Text(it, color = Warm) }
        st.message?.takeIf { it.contains("Cleared", true) || it.contains("clear", true) }?.let { Text(it, color = Good) }
        if (c != null) {
            c.readiness?.let { r ->
                Section("Check-engine light") {
                    Text(if (r.milOn) "ON · ${r.dtcCount} code(s) reported" else "Off", color = if (r.milOn) Bad else Good, fontWeight = FontWeight.SemiBold)
                    val since = listOfNotNull(
                        c.sinceClearKm?.let { if (us) "%.0f mi".format(it * 0.621371) else "%.0f km".format(it) },
                        c.sinceClearMin?.let { if (it >= 120) "%.0f h of engine time".format(it / 60) else "%.0f min of engine time".format(it) })
                    if (since.isNotEmpty()) Text("Codes last cleared ${since.joinToString(" / ")} ago (from the car)", color = Muted, fontSize = 13.sp)
                }
            }
            CodeList("Stored", c.stored, selected.takeIf { canSelect }) { code, on -> selected = if (on) selected + code else selected - code }
            if (c.pending.isNotEmpty()) CodeList("Pending (seen once, not confirmed yet)", c.pending, selected.takeIf { canSelect }) { code, on -> selected = if (on) selected + code else selected - code }
            if (c.permanent.isNotEmpty()) CodeList("Permanent (can't be cleared; they go away after the car re-tests)", c.permanent, null) { _, _ -> }
            c.freeze?.let { f ->
                Section("Freeze frame${f.code?.let { " (when $it was set)" } ?: ""}") {
                    Text("The car's snapshot of conditions when the code set. Saved to your log before any clear.", color = Muted, fontSize = 12.sp)
                    f.values.entries.chunked(3).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { (k, v) -> Tile(k, v, us, Modifier.weight(1f)) }
                            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            c.readiness?.let { r ->
                Section("Readiness monitors") {
                    Text("Emissions inspections need these complete. Clearing codes resets them; Mōtus logs when they're all complete again.", color = Muted, fontSize = 12.sp)
                    r.monitors.filter { it.supported }.forEach { m ->
                        Row { Text(m.name, Modifier.weight(1f)); Text(if (m.complete) "Complete" else "Incomplete", color = if (m.complete) Good else Warm) }
                    }
                }
            }
            Text("Read " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(c.readAt)), color = Muted, fontSize = 12.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = connected && st.busy == null, onClick = { Drive.request(DriveRequest.ReadCodes) }) { Text("Read codes") }
            if (canSelect) OutlinedButton(enabled = selected.isNotEmpty(), onClick = { ask = ClearAsk.SELECTED }) { Text("Clear selected (${selected.size})", color = if (selected.isEmpty()) Muted else Bad) }
            OutlinedButton(enabled = connected && st.busy == null && all.isNotEmpty(), onClick = { ask = ClearAsk.ALL }) { Text("Clear all", color = Bad) }
        }
        if (connected && c != null && all.isNotEmpty() && !Elm.isCanProtocol(st.protocolNumber))
            Text("This car's diagnostics (pre-2008 style) can only clear every code at once.", color = Muted, fontSize = 12.sp)
        Section("Scan this car") {
            Text("Asks the car everything it can report (about a minute, read-only) and uploads the answers to your server, so new readings can be added for this car. Best parked with the engine idling. Live recording pauses while it runs. The VIN is left out.", color = Muted, fontSize = 13.sp)
            OutlinedButton(enabled = connected && st.busy == null, onClick = { Drive.request(DriveRequest.Scan) }) { Text("Scan this car") }
            st.scanSummary?.let { Text(it, color = Good, fontSize = 13.sp) }
        }
        Spacer(Modifier.height(12.dp))
    }

    val sel = selected.sorted()
    ask?.let { which ->
        AlertDialog(onDismissRequest = { ask = null },
            title = { Text(if (which == ClearAsk.ALL) "Clear all trouble codes?" else "Clear ${sel.joinToString(", ")}?") },
            text = { Text((if (which == ClearAsk.ALL) "This turns off the check-engine light and resets the readiness monitors, so the car will fail an emissions inspection until it has been driven enough to re-test (often a few days). "
                else "Mōtus asks the car to clear just these codes and then checks what actually went. Some cars only allow clearing everything; you'll be asked if that happens. ") +
                "Before clearing, the current codes, the freeze frame and the monitor status are saved to your log. If a code comes back, that's logged too.") },
            confirmButton = { TextButton(onClick = {
                ask = null
                Drive.request(if (which == ClearAsk.ALL) DriveRequest.ClearCodes(all, all = true) else DriveRequest.ClearCodes(sel, all = false))
                selected = emptySet()
            }) { Text("Clear", color = Bad) } },
            dismissButton = { TextButton(onClick = { ask = null }) { Text("Cancel") } })
    }
    st.clearOffer?.let { offer ->
        AlertDialog(onDismissRequest = { Drive.dismissClearOffer() },
            title = { Text("The car won't clear single codes") },
            text = { Text("It refused to clear ${offer.codes.joinToString(", ")} on its own (${offer.reason}). You can clear every code instead; the snapshot is still saved to your log first.") },
            confirmButton = { TextButton(onClick = { Drive.dismissClearOffer(); Drive.request(DriveRequest.ClearCodes(all, all = true)) }) { Text("Clear all codes", color = Bad) } },
            dismissButton = { TextButton(onClick = { Drive.dismissClearOffer() }) { Text("Keep them") } })
    }
}

@Composable
private fun CodeList(title: String, codes: List<String>, selected: Set<String>?, onToggle: (String, Boolean) -> Unit) = Section(title) {
    if (codes.isEmpty()) Text("None", color = Good)
    codes.forEach { code ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (selected != null) Checkbox(code in selected, { onToggle(code, it) })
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
                Picker(listOf("Oil change", "Tire pressure check", "Tire rotation", "Air filter", "Cabin air filter", "Brakes", "Battery", "Wiper blades", "Coolant", "Transmission fluid", "Spark plugs", "Other").map { it to it }, kind) { kind = it }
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
        EventTypes.DTC_CLEARED -> listOfNotNull(
            list("cleared").takeIf { it.isNotEmpty() }?.let { "Cleared ${it.joinToString(", ")}" } ?: "Clear attempted, nothing went",
            s("method")?.let { "($it)" },
            list("remaining").takeIf { it.isNotEmpty() }?.let { "· still present: ${it.joinToString(", ")}" },
            (d["freezeFrame"] as? JsonObject)?.let { "· freeze frame saved" }).joinToString(" ")
        EventTypes.DTC_RETURNED -> "${s("code")} came back %.0f day(s) after clearing".format(num("days") ?: 0.0)
        EventTypes.READY -> "All readiness monitors complete again, %.0f day(s) after clearing: ready for inspection".format(num("days") ?: 0.0)
        EventTypes.CODES_GONE -> "${list("codes").joinToString(", ")} no longer present (${s("likely") ?: "cleared elsewhere"})"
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
        Section("Auto-start") {
            var auto by remember { mutableStateOf(app.prefs.autoStart) }
            var tick by remember { mutableIntStateOf(0) }
            LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
            val unrestricted = remember(tick) { net.motus.app.Permissions.batteryUnrestricted(ctx) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Start recording by itself")
                    Text("Watches in the background and connects when the engine starts. It checks each paired adapter about once a minute by reading the battery voltage (above 13.2 V means the alternator is charging).", color = Muted, fontSize = 12.sp)
                }
                Switch(auto, { auto = it; app.prefs.autoStart = it; if (it) Drive.watch(ctx) else Drive.unwatch(ctx) })
            }
            if (auto && !unrestricted) {
                Text("Battery: Android may pause Mōtus in the background and miss drives. Allow it to run unrestricted.", color = Warm, fontSize = 13.sp)
                OutlinedButton(onClick = {
                    @SuppressLint("BatteryLife")
                    val i = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
                    runCatching { ctx.startActivity(i) }
                }) { Text("Allow background use") }
            } else if (auto) Text("Background use allowed.", color = Good, fontSize = 12.sp)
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
