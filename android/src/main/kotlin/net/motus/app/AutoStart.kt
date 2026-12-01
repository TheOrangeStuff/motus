package net.motus.app

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat

/** Starts the watch after a reboot or an app update, when auto-start is on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val app = c.applicationContext as MotusApp
        if (app.prefs.autoStart && app.prefs.token != null && Permissions.allGranted(c)) Drive.watch(c)
    }
}

/**
 * Wakes the phone about once a minute while watching, so probes keep happening with the
 * screen off (a plain timer pauses while the CPU sleeps). Android stretches this when the
 * phone is idle and still, which is fine: nobody is driving then.
 */
class WatchAlarm : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        (c.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motus:alarm").acquire(20_000)
        val app = c.applicationContext as MotusApp
        if (Drive.state.value.watching) Drive.nudge()
        else if (app.prefs.autoStart && app.prefs.token != null && Permissions.allGranted(c)) Drive.watch(c) // service was killed
    }

    companion object {
        private fun pi(c: Context) = PendingIntent.getBroadcast(c, 7, Intent(c, WatchAlarm::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun schedule(c: Context, inMs: Long) {
            c.getSystemService(AlarmManager::class.java)
                .setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + inMs, pi(c))
        }
        fun cancel(c: Context) = c.getSystemService(AlarmManager::class.java).cancel(pi(c))
    }
}

/** What Mōtus needs before it will run: Bluetooth to talk to the adapter, location (always) for the trip map. */
object Permissions {
    fun granted(c: Context, p: String) = ContextCompat.checkSelfPermission(c, p) == PackageManager.PERMISSION_GRANTED
    fun bluetooth(c: Context) = granted(c, Manifest.permission.BLUETOOTH_CONNECT)
    fun location(c: Context) = granted(c, Manifest.permission.ACCESS_FINE_LOCATION)
    fun backgroundLocation(c: Context) = granted(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    fun allGranted(c: Context) = bluetooth(c) && location(c) && backgroundLocation(c)
    fun bluetoothOn(c: Context) = runCatching { c.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter?.isEnabled == true }.getOrDefault(false)
    fun locationOn(c: Context) = c.getSystemService(android.location.LocationManager::class.java).isLocationEnabled
    fun batteryUnrestricted(c: Context) = c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName)
}
