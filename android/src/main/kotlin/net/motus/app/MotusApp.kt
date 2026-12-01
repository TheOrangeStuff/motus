package net.motus.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import net.motus.app.data.Api
import net.motus.app.data.Prefs
import net.motus.app.data.Queue
import net.motus.app.data.Uploader

class MotusApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var prefs: Prefs; private set
    lateinit var api: Api; private set
    lateinit var uploader: Uploader; private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        net.motus.app.ui.ThemeState.dynamic = prefs.dynamicColor
        net.motus.app.ui.ThemeState.pureBlack = prefs.pureBlack
        api = Api(prefs)
        uploader = Uploader(Queue(this), api, prefs, scope)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Drive recording", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Mōtus is connected to your car"
            })
        nm.createNotificationChannel(
            NotificationChannel(WATCH_CHANNEL, "Watching for your car", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Quiet notice while Mōtus waits to start recording by itself"
            })
        nm.createNotificationChannel(
            NotificationChannel(MaintenanceReminders.CHANNEL, "Maintenance reminders", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Oil changes, tire pressure and other service coming due"
            })
    }

    companion object {
        const val CHANNEL = "drive"
        const val WATCH_CHANNEL = "watch"
        lateinit var instance: MotusApp; private set
    }
}
