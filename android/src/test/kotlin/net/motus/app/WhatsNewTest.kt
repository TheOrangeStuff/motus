package net.motus.app

import net.motus.app.ui.WhatsNew
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class WhatsNewTest {
    @Test fun parsesRepoChangelog() {
        val all = WhatsNew.parse(File("../CHANGELOG.md").readText())
        assertEquals("v0.1.0", all.last().version)
        assertEquals(true, all.all { it.items.isNotEmpty() })
        assertEquals(listOf("v0.1.2", "v0.1.1"), WhatsNew.since(all, "0.1.0").map { it.version }.filter { it in setOf("v0.1.2", "v0.1.1") })
        assertEquals(emptyList<String>(), WhatsNew.since(all, all.first().version.removePrefix("v")).map { it.version })
    }
}
