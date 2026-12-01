package net.motus.app

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import net.motus.shared.MaintenanceItem

/**
 * Maintenance reminders: asks the server which items are due or nearly due for each car and
 * posts a notification. Due items repeat every 3 days until done; "soon" is shown once.
 */
object MaintenanceReminders {
    const val CHANNEL = "maintenance"
    private const val DAY = 86_400_000L

    suspend fun check(app: MotusApp, force: Boolean = false) {
        val prefs = app.prefs
        val now = System.currentTimeMillis()
        if (prefs.token == null || (!force && now - prefs.maintenanceCheckedAt < 6 * 3_600_000L)) return
        val vehicles = runCatching { app.api.vehicles().also { prefs.vehicles = it } }.getOrElse { prefs.vehicles }
        var ok = false
        for (v in vehicles) {
            val items = runCatching { app.api.maintenance(v.id) }.getOrNull() ?: continue
            ok = true
            for (m in items.filter { it.status == "due" || it.status == "soon" }) {
                val key = "${m.id}:${m.status}"
                val last = prefs.maintenanceNotifiedAt(key)
                if (m.status == "soon" && last > 0) continue
                if (m.status == "due" && now - last < 3 * DAY) continue
                notify(app, v.name, m, prefs.usUnits)
                prefs.setMaintenanceNotifiedAt(key, now)
            }
        }
        if (ok) prefs.maintenanceCheckedAt = now
    }

    private fun notify(app: MotusApp, car: String, m: MaintenanceItem, us: Boolean) {
        val dist = { km: Double -> if (us) "%,.0f mi".format(km * 0.621371) else "%,.0f km".format(km) }
        val detail = buildList {
            m.remainingKm?.let { add(if (it <= 0) "${dist(-it)} overdue" else "in ${dist(it)}") }
            m.remainingDays?.let { add(if (it <= 0) "%.0f days overdue".format(-it) else "in %.0f days".format(it)) }
        }.joinToString(" · ")
        val title = if (m.status == "due") "$car: ${m.name} is due" else "$car: ${m.name} coming up"
        val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title).setContentText(detail.ifBlank { "Mark it done in the dashboard's Maintenance page or log it in the app." })
            .setStyle(Notification.BigTextStyle().bigText((if (detail.isNotBlank()) "$detail. " else "") +
                "Log it as a Service entry (kind \"${m.name}\") or tap Done on the dashboard's Maintenance page."))
            .setContentIntent(open).setAutoCancel(true).build()
        app.getSystemService(NotificationManager::class.java).notify(1000 + m.id.toInt(), n)
    }
}
