package net.motus.app

import kotlinx.coroutines.runBlocking
import net.motus.app.obd.DemoLink
import net.motus.app.obd.ObdSession
import net.motus.shared.Pids
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTest {
    @Test fun demoCorolla() = runBlocking {
        val s = ObdSession(DemoLink())
        s.init()
        assertEquals("ISO 9141-2", s.protocol)
        assertTrue(!s.isCan)
        assertTrue(0x0C in s.supported && 0x14 in s.supported)
        val plan = Pids.plan(s.supported).map { it.key }
        assertTrue("rpm" in plan && "ltft1" in plan && "o2s2" in plan)
        val c = s.codes()
        assertEquals(listOf("P0171", "P0420", "P0441", "P0442", "P0446"), c.stored)
        assertTrue(c.readiness!!.milOn)
        s.clearCodes()
        assertTrue(s.codes().stored.isEmpty())
        assertEquals(12.4, s.battery()!!, 0.01)
    }

    @Test fun scanIsReadOnlyAndFindsPids() = runBlocking {
        val s = ObdSession(DemoLink()); s.init()
        val entries = net.motus.app.obd.Scanner(s).run { }
        val cmds = entries.map { it.cmd }
        assertTrue("010C" in cmds && "0114" in cmds && "0600" in cmds && "0900" in cmds && "2100" in cmds)
        // Only reading services: 01 05 06 09 21 22 (and AT adapter commands).
        assertTrue(cmds.all { it.startsWith("AT") || it.take(2) in setOf("01", "05", "06", "09", "21", "22") })
        assertTrue(cmds.none { it == "0902" && entries.first { e -> e.cmd == it }.reply != "(VIN withheld)" })
    }

    @Test fun freezeFrameAndSelectiveClearOnOldCar() = runBlocking {
        val s = ObdSession(DemoLink()); s.init()
        val c = s.codes()
        assertEquals("P0171", c.freeze!!.code)
        assertEquals(750.0, c.freeze!!.values["rpm"]!!, 0.1)
        assertEquals(83.0, c.freeze!!.values["coolant"]!!, 0.1)
        // ISO 9141 cars can't clear single codes: nothing is sent, every code is reported refused.
        val r = s.clearSelected(listOf("P0171"))
        assertTrue(r.accepted.isEmpty() && r.refused.keys == setOf("P0171"))
    }
}
