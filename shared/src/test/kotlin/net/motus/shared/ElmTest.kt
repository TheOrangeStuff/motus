package net.motus.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Uses real replies captured from the 2004 Corolla (ISO 9141-2) via the Veepeak. */
class ElmTest {
    @Test fun supportedPids() {
        val bits = Elm.supportedBits("SEARCHING...\r41 00 BE 1F B8 10 \r\r>", 0x00)
        assertEquals(setOf(0x01, 0x03, 0x04, 0x05, 0x06, 0x07, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x13, 0x14, 0x15, 0x1C), bits)
    }

    @Test fun busInitNoise() {
        assertEquals(setOf(0x01, 0x03), Elm.supportedBits("BUS INIT: ...OK\r41 00 A0 00 00 00\r>", 0))
        assertNotNull(Elm.mode01("BUS INIT: ...OK\r41 05 36\r>", 0x05))
    }

    @Test fun decodes() {
        assertEquals(14.0, Elm.decodePid("41 05 36\r>", Pids.byPid[0x05]!!))
        assertEquals(0.0, Elm.decodePid("41 0C 00 00\r>", Pids.byPid[0x0C]!!))
        assertEquals(1726.0, Elm.decodePid("41 0C 1A F8\r>", Pids.byPid[0x0C]!!))
        assertEquals(-3.125, Elm.decodePid("41 07 7C\r>", Pids.byPid[0x07]!!))
        assertNull(Elm.decodePid("NO DATA\r>", Pids.byPid[0x0C]!!))
        assertEquals("NO DATA", Elm.errorOf("NO DATA\r\r>"))
    }

    @Test fun isoDtcs() {
        val raw = "43 01 71 04 20 04 41 \r43 04 42 04 46 00 00 \r\r>"
        assertEquals(listOf("P0171", "P0420", "P0441", "P0442", "P0446"), Elm.dtcs(raw, 0x03, isCan = false))
    }

    @Test fun canDtcsMultiFrame() {
        val raw = "00A\r0: 43 04 01 71 04 20\r1: 04 41 04 42 00 00 00\r\r>"
        assertEquals(listOf("P0171", "P0420", "P0441", "P0442"), Elm.dtcs(raw, 0x03, isCan = true))
        assertEquals(listOf("P0301"), Elm.dtcs("43 01 03 01\r>", 0x03, isCan = true))
        assertTrue(Elm.dtcs("43 00\r>", 0x03, isCan = true).isEmpty())
    }

    @Test fun canVin() {
        val raw = "014\r0: 49 02 01 4A 4D 33\r1: 4B 46 42 43 4D 31 52\r2: 30 31 32 33 34 35 36\r\r>"
        assertEquals("JM3KFBCM1R0123456", Elm.vin(raw))
    }

    @Test fun readiness() {
        val r = ReadinessParser.parse(intArrayOf(0x85, 0x07, 0x65, 0x00))!!
        assertTrue(r.milOn); assertEquals(5, r.dtcCount)
        val sup = r.monitors.filter { it.supported }.map { it.name }
        assertEquals(listOf("Misfire", "Fuel system", "Components", "Catalyst", "EVAP system", "O2 sensor", "O2 sensor heater"), sup)
        assertTrue(r.monitors.filter { it.supported }.all { it.complete })
    }

    @Test fun volts() {
        assertEquals(11.5, Elm.volts("11.5V\r>"))
        assertTrue(Elm.isCanProtocol("A6\r>")); assertTrue(!Elm.isCanProtocol("3\r>"))
    }

    @Test fun summaryBattery() {
        val s = mutableListOf<Sample>()
        for (i in 0 until 10) { s += Sample(i * 500L, "batt", 12.5); s += Sample(i * 500L, "rpm", 0.0) }
        s += Sample(5200, "batt", 10.1); s += Sample(5600, "rpm", 900.0)
        for (i in 0 until 200) { s += Sample(6000 + i * 500L, "rpm", 800.0); s += Sample(6000 + i * 500L, "batt", 14.1) }
        val sum = Metrics.summarize(s, emptyList(), 0, null)
        assertEquals(12.5, sum.restV); assertEquals(10.1, sum.crankMinV); assertEquals(14.1, sum.runV)
    }

    @Test fun dtcBytesAndFreezeFrame() {
        assertEquals(0x01 to 0x71, Elm.dtcBytes("P0171"))
        assertEquals(0x44 to 0x20, Elm.dtcBytes("C0420"))
        assertEquals("P0442", Elm.dtcBytes("P0442")!!.let { Elm.dtcName(it.first, it.second) })
        assertEquals("U0100", Elm.dtcBytes("U0100")!!.let { Elm.dtcName(it.first, it.second) })
        assertNull(Elm.dtcBytes("X123"))
        assertEquals(listOf(0x0B, 0xB8), Elm.mode02("42 0C 00 0B B8\r>", 0x0C)!!.toList())
        assertNull(Elm.mode02("NO DATA\r>", 0x0C))
    }
}
