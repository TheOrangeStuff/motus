package net.motus.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import net.motus.app.ui.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as MotusApp
        setContent {
            MotusTheme {
                var signedIn by remember { mutableStateOf(app.prefs.token != null) }
                PermissionGate(app) {
                    if (!signedIn) LoginScreen(app) { signedIn = true }
                    else {
                        LaunchedEffect(Unit) {
                            if (app.prefs.autoStart) Drive.watch(this@MainActivity)
                            MaintenanceReminders.check(app)
                        }
                        Main(app) { signedIn = false }
                    }
                }
                // Once per update: show the changelog entries added since the version last seen.
                var notes by remember {
                    val seen = app.prefs.seenVersionCode
                    // Installs from before "What's new" existed (v0.1.x) have no record but are signed in.
                    val upgraded = seen in 1 until BuildConfig.VERSION_CODE || (seen == 0 && app.prefs.token != null)
                    mutableStateOf(if (upgraded)
                        WhatsNew.since(WhatsNew.load(this), app.prefs.getString("seenVersionName") ?: "0.1.2") else emptyList())
                }
                LaunchedEffect(Unit) {
                    if (notes.isEmpty()) markSeen(app)
                }
                if (notes.isNotEmpty()) WhatsNewDialog(notes) { notes = emptyList(); markSeen(app) }
            }
        }
    }
}

private fun markSeen(app: MotusApp) {
    app.prefs.seenVersionCode = BuildConfig.VERSION_CODE
    app.prefs.putString("seenVersionName", BuildConfig.VERSION_NAME.removeSuffix("-debug"))
}

private enum class Tab(val title: String) { DRIVE("Drive"), CODES("Codes"), LOG("Log"), SETTINGS("Settings") }

@Composable
private fun Main(app: MotusApp, onSignOut: () -> Unit) {
    var tab by rememberSaveable { mutableStateOf(Tab.DRIVE) }
    Scaffold(
        containerColor = Bg,
        bottomBar = {
            NavigationBar(containerColor = Panel) {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = tab == t, onClick = { tab = t }, label = { Text(t.title) },
                        icon = {
                            Icon(when (t) {
                                Tab.DRIVE -> Icons.Filled.PlayArrow; Tab.CODES -> Icons.Filled.Build
                                Tab.LOG -> Icons.Filled.Edit; Tab.SETTINGS -> Icons.Filled.Settings
                            }, null)
                        })
                }
            }
        },
    ) { pad ->
        val m = Modifier.padding(pad)
        when (tab) {
            Tab.DRIVE -> DriveScreen(app, m)
            Tab.CODES -> CodesScreen(app, m)
            Tab.LOG -> LogScreen(app, m)
            Tab.SETTINGS -> SettingsScreen(app, m, onSignOut)
        }
    }
}
