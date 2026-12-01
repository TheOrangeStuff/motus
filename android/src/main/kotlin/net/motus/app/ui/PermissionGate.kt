package net.motus.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import net.motus.app.MotusApp
import net.motus.app.Permissions

/**
 * Mōtus won't run without Bluetooth (to talk to the adapter) and location "all the time"
 * (every drive gets a GPS track, including drives that start by themselves). This screen
 * stays up until both permissions are granted and both radios are on.
 */
@SuppressLint("MissingPermission")
@Composable
fun PermissionGate(app: MotusApp, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val activity = ctx as Activity
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    val bt = remember(tick) { Permissions.bluetooth(ctx) }
    val loc = remember(tick) { Permissions.location(ctx) }
    val bg = remember(tick) { Permissions.backgroundLocation(ctx) }
    val btOn = remember(tick) { Permissions.bluetoothOn(ctx) }
    val locOn = remember(tick) { Permissions.locationOn(ctx) }

    if (bt && loc && bg && btOn && locOn) { content(); return }

    fun appSettings() = ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))
    // Android stops showing a prompt after it's been refused twice; then only the app's settings page works.
    fun blocked(p: String) = app.prefs.getString("asked_$p") != null && !ActivityCompat.shouldShowRequestPermissionRationale(activity, p)
    fun asked(vararg ps: String) = ps.forEach { app.prefs.putString("asked_$it", "1") }

    val first = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick++ }
    val background = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val enable = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { tick++ }

    Column(Modifier.fillMaxSize().background(Bg).systemBarsPadding().padding(24.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Spacer(Modifier.height(24.dp))
        Text("Mōtus", fontSize = 34.sp, fontWeight = FontWeight.Bold)
        Text("Mōtus needs these to record drives. It can't continue without them.", color = Muted)

        Step("Nearby devices (Bluetooth)", "Talks to the OBD adapter plugged into your car.", bt) {
            val ps = buildList { add(Manifest.permission.BLUETOOTH_CONNECT); if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS) }
            if (blocked(Manifest.permission.BLUETOOTH_CONNECT)) appSettings() else { asked(*ps.toTypedArray()); first.launch(ps.toTypedArray()) }
        }
        Step("Precise location", "Records where each drive went, for the map and distance.", loc) {
            val ps = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            if (blocked(Manifest.permission.ACCESS_FINE_LOCATION)) appSettings() else { asked(*ps); first.launch(ps) }
        }
        Step("Location all the time", "Drives start by themselves when the engine starts, with the phone in your pocket. " +
            "On the next screen choose \"Allow all the time\".", bg, enabled = loc) {
            if (blocked(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) appSettings()
            else { asked(Manifest.permission.ACCESS_BACKGROUND_LOCATION); background.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
        }
        Step("Bluetooth on", "", btOn, enabled = bt, action = "Turn on") {
            enable.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        }
        Step("Location on", "", locOn, action = "Open settings") {
            enable.launch(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
        Text("Notifications are optional, but without them you won't see maintenance reminders or that a drive is recording.", color = Muted, fontSize = 12.sp)
    }
}

@Composable
private fun Step(title: String, detail: String, done: Boolean, enabled: Boolean = true, action: String = "Allow", onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(12.dp)).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            if (detail.isNotBlank()) Text(detail, color = Muted, fontSize = 13.sp)
        }
        Spacer(Modifier.width(10.dp))
        if (done) Text("✓ Done", color = Good, fontWeight = FontWeight.SemiBold)
        else Button(enabled = enabled, onClick = onClick) { Text(action) }
    }
}
