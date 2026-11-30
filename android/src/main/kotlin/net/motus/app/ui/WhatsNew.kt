package net.motus.app.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One "## vX.Y.Z" section of CHANGELOG.md. */
data class Release(val version: String, val items: List<String>)

object WhatsNew {
    fun load(ctx: Context): List<Release> = runCatching {
        ctx.assets.open("CHANGELOG.md").bufferedReader().readText()
    }.getOrDefault("").let(::parse)

    fun parse(md: String): List<Release> {
        val out = mutableListOf<Release>()
        var version: String? = null
        val items = mutableListOf<String>()
        fun flush() { version?.let { out += Release(it, items.toList()) }; items.clear() }
        for (line in md.lines()) {
            when {
                line.startsWith("## ") -> { flush(); version = line.removePrefix("## ").trim() }
                line.trimStart().startsWith("- ") -> items += line.trimStart().removePrefix("- ").trim()
                line.isNotBlank() && version != null && items.isNotEmpty() && !line.startsWith("#") -> items[items.size - 1] = items.last() + " " + line.trim()
                line.isNotBlank() && version != null && !line.startsWith("#") -> items += line.trim()
            }
        }
        flush()
        return out
    }

    /** Releases newer than the one the user last saw, by comparing "vX.Y.Z" with the installed version. */
    fun since(all: List<Release>, seenVersionName: String?): List<Release> {
        if (seenVersionName == null) return all.take(1)
        fun key(v: String) = v.removePrefix("v").split('.', '-').mapNotNull { it.toIntOrNull() }.let { p -> List(3) { p.getOrElse(it) { 0 } } }
        val seen = key(seenVersionName)
        return all.filter { r -> key(r.version).let { k -> (0..2).firstOrNull { k[it] != seen[it] }?.let { k[it] > seen[it] } ?: false } }
    }
}

/** Renders **bold** and strips `code` ticks in changelog lines. */
private fun rich(text: String) = buildAnnotatedString {
    val parts = text.replace("`", "").split("**")
    parts.forEachIndexed { i, p -> if (i % 2 == 1) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(p) } else append(p) }
}

@Composable
fun ReleaseNotes(releases: List<Release>, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        releases.forEach { r ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(r.version, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                r.items.forEach { Row { Text("•  ", color = Muted); Text(rich(it), fontSize = 14.sp) } }
            }
        }
    }
}

@Composable
fun WhatsNewDialog(releases: List<Release>, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("What's new in Mōtus") },
        text = { ReleaseNotes(releases, Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Got it") } },
    )
}
