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
}
