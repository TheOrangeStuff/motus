package net.motus.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.motus.shared.Pids
import kotlin.math.abs

// Status colours stay fixed in every theme so warnings read the same.
val Warm = Color(0xFFFFB347)
val Good = Color(0xFF3FB950)
val Bad = Color(0xFFF85149)

// Surface colours come from the active theme (default, wallpaper colours, and/or pure black).
val Bg: Color @Composable get() = MaterialTheme.colorScheme.background
val Panel: Color @Composable get() = MaterialTheme.colorScheme.surfaceContainer
val Panel2: Color @Composable get() = MaterialTheme.colorScheme.surfaceContainerHighest
val Muted: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
val Accent: Color @Composable get() = MaterialTheme.colorScheme.primary
val SeriesColors: List<Color> @Composable get() = listOf(MaterialTheme.colorScheme.primary, Warm, Good, MaterialTheme.colorScheme.tertiary)

private val MotusColors = darkColorScheme(
    primary = Color(0xFF3BA7FF), onPrimary = Color(0xFF06121F), secondary = Warm, tertiary = Color(0xFFD2A8FF),
    background = Color(0xFF0D1117), surface = Color(0xFF151B23), surfaceVariant = Color(0xFF1B2330),
    onSurface = Color(0xFFE6EDF3), onSurfaceVariant = Color(0xFF8B98A8), error = Bad, outlineVariant = Color(0xFF283241),
    surfaceContainerLowest = Color(0xFF0D1117), surfaceContainerLow = Color(0xFF11161D),
    surfaceContainer = Color(0xFF151B23), surfaceContainerHigh = Color(0xFF1B2330), surfaceContainerHighest = Color(0xFF1B2330),
)

/** Theme switches, read by [MotusTheme]; changing them recolours the app immediately. */
object ThemeState {
    var dynamic by mutableStateOf(false)
    var pureBlack by mutableStateOf(false)
}

@Composable
fun MotusTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    var scheme = if (ThemeState.dynamic && Build.VERSION.SDK_INT >= 31) dynamicDarkColorScheme(ctx) else MotusColors
    if (ThemeState.pureBlack) scheme = scheme.copy(
        background = Color.Black, surface = Color.Black, surfaceContainerLowest = Color.Black,
        surfaceContainerLow = Color(0xFF060606), surfaceContainer = Color(0xFF0C0C0C),
        surfaceContainerHigh = Color(0xFF141414), surfaceContainerHighest = Color(0xFF181818),
        surfaceVariant = Color(0xFF181818), outlineVariant = Color(0xFF262626),
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

/** Converts a stored (metric) value for display. Returns value and unit label. */
fun display(key: String, v: Double, us: Boolean): Pair<Double, String> {
    val unit = Pids.meta[key]?.second ?: ""
    if (!us) return v to unit
    return when (unit) {
        "km/h" -> v * 0.621371 to "mph"
        "°C" -> v * 9 / 5 + 32 to "°F"
        "km" -> v * 0.621371 to "mi"
        "L/h" -> v * 0.264172 to "gal/h"
        else -> v to unit
    }
}

fun decimals(key: String) = when (key) {
    "rpm", "speed", "coolant", "iat", "ambient", "oilTemp", "load", "throttle", "fuel", "pedal" -> 0
    "o2s1", "o2s2", "lambda1", "cmdLambda", "batt", "ecuV" -> 2
    else -> 1
}

fun label(key: String) = when (key) {
    "batt" -> "Battery"; "stft1" -> "Short trim"; "ltft1" -> "Long trim"; "o2s1" -> "O2 front"; "o2s2" -> "O2 rear"
    else -> Pids.meta[key]?.first ?: key
}

fun tileColor(key: String, v: Double): Color = when (key) {
    "batt" -> if (v < 11.8) Bad else if (v < 12.3) Warm else if (v > 13.2) Good else Color.Unspecified
    "coolant" -> if (v > 108) Bad else if (v > 102) Warm else Color.Unspecified
    "stft1", "ltft1" -> if (abs(v) > 15) Bad else if (abs(v) > 8) Warm else Color.Unspecified
    else -> Color.Unspecified
}

@Composable
fun Tile(key: String, value: Double?, us: Boolean, modifier: Modifier = Modifier) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    Column(modifier.background(Panel2, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 9.dp)) {
        Text(label(key), color = Muted, fontSize = 12.sp, maxLines = 1)
        if (value == null) Text("–", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        else {
            val (v, u) = display(key, value, us)
            Row(verticalAlignment = androidx.compose.ui.Alignment.Bottom) {
                Text("%.${decimals(key)}f".format(v), fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = tileColor(key, value).takeOrElse { onSurface })
                Text(" $u", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(bottom = 3.dp))
            }
        }
    }
}

private fun Color.takeOrElse(f: () -> Color) = if (this == Color.Unspecified) f() else this

/**
 * Rolling line chart. Each series gets its own vertical scale (so RPM and speed share one chart);
 * the legend shows the latest value of each.
 */
@Composable
fun LiveChart(title: String, series: List<Pair<String, List<Pair<Long, Double>>>>, us: Boolean, windowMs: Long = 120_000) {
    val shown = series.filter { it.second.size > 1 }
    if (shown.isEmpty()) return
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(12.dp)).padding(12.dp)) {
        Text(title, color = Muted, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            shown.forEachIndexed { i, (k, pts) ->
                val (v, u) = display(k, pts.last().second, us)
                Text("● ${label(k)} %.${decimals(k)}f $u".format(v), color = SeriesColors[i % SeriesColors.size], fontSize = 12.sp)
            }
        }
        val colors = SeriesColors
        val grid = MaterialTheme.colorScheme.outlineVariant
        Canvas(Modifier.fillMaxWidth().height(130.dp)) {
            val end = shown.maxOf { it.second.last().first }
            val start = end - windowMs
            for (g in 1..3) drawLine(grid, Offset(0f, size.height * g / 4), Offset(size.width, size.height * g / 4))
            shown.forEachIndexed { i, (_, pts) ->
                val vis = pts.filter { it.first >= start }
                if (vis.size < 2) return@forEachIndexed
                var lo = vis.minOf { it.second }; var hi = vis.maxOf { it.second }
                if (hi - lo < 1e-6) { lo -= 1; hi += 1 }
                val pad = (hi - lo) * 0.1; lo -= pad; hi += pad
                val path = Path()
                vis.forEachIndexed { j, (t, v) ->
                    val x = ((t - start).toFloat() / windowMs) * size.width
                    val y = size.height - ((v - lo) / (hi - lo)).toFloat() * size.height
                    if (j == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, colors[i % colors.size], style = Stroke(width = 2.dp.toPx()))
            }
        }
    }
}
