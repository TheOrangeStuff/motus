package net.motus.app.obd

import net.motus.shared.Elm
import net.motus.shared.ScanEntry

/**
 * "Scan this car": asks the car everything it will say, read-only, so useful extra
 * readings can be found and added. Only reading services are used:
 * 01 (current data), 05 (O2 sensor tests, old cars), 06 (self-test results),
 * 09 (vehicle info), 21 (Toyota extended data), 22 (read data by identifier).
 * Nothing that writes, clears, resets or changes a diagnostic session is ever sent.
 */
class Scanner(private val session: ObdSession) {
    private val out = mutableListOf<ScanEntry>()

    private suspend fun q(section: String, cmd: String, header: String? = null, timeoutMs: Long = 1_500): String {
        val t0 = System.currentTimeMillis()
        val r = runCatching { session.send(cmd, timeoutMs) }.getOrElse { "(no reply: ${it.message})" }
        out += ScanEntry(section, cmd, header, Elm.lines(r).joinToString(" | "), System.currentTimeMillis() - t0)
        return r
    }

    /** Walks the 00/20/40... "supported" bitmaps of a service; returns the supported numbers (bitmap PIDs excluded). */
    private suspend fun discover(section: String, service: Int): Set<Int> {
        val found = mutableSetOf<Int>()
        var base = 0x00
        while (base <= 0xE0) {
            val r = q(section, "%02X%02X".format(service, base), timeoutMs = 3_000)
            val bits = Elm.supportedBitsFor(r, service, base, session.isCan)
            found += bits
            if ((base + 0x20) !in bits) break
            base += 0x20
        }
        return found.filter { it % 0x20 != 0 }.toSet()
    }

    suspend fun run(progress: (String) -> Unit): List<ScanEntry> {
        progress("adapter")
        for (c in listOf("ATI", "AT@1", "ATRV", "ATDP", "ATDPN")) q("adapter", c)

        progress("standard readings")
        for (pid in discover("mode01", 0x01).sorted()) q("mode01", "01%02X".format(pid))

        progress("self-test results")
        for (id in discover("mode06", 0x06).sorted()) q("mode06", "06%02X".format(id), timeoutMs = 3_000)

        if (!session.isCan) {
            progress("O2 sensor tests")
            val r = q("mode05", "0500", timeoutMs = 3_000)
            if (Elm.errorOf(r) == null) for (tid in 1..0x0A) q("mode05", "05%02X01".format(tid))
        }

        progress("vehicle info")
        for (id in discover("mode09", 0x09).sorted()) {
            if (id == 0x02) { out += ScanEntry("mode09", "0902", reply = "(VIN withheld)"); continue }
            q("mode09", "09%02X".format(id), timeoutMs = 4_000)
        }

        progress("Toyota extended data")
        val m21 = discover("mode21", 0x21)
        if (m21.isEmpty()) { q("mode21", "2101", timeoutMs = 3_000); q("mode21", "21D9", timeoutMs = 3_000) }
        else for (pid in m21.sorted()) q("mode21", "21%02X".format(pid), timeoutMs = 3_000)

        if (session.isCan) {
            progress("Mazda/manufacturer data")
            // Engine (7E0) and transmission (7E1) modules. F190 (VIN) and F18C (serial number) are never asked.
            val dids = listOf("1E1C", "1E12", "1E1F", "1E23", "1310", "0304", "034A", "0461", "DD01", "DD02", "DD04", "DD05", "DD06", "F187", "F188", "F18A", "F191", "F195")
            for (h in listOf("7E0", "7E1")) {
                runCatching { session.send("ATSH$h") }
                for (d in dids) q("mode22", "22$d", header = h, timeoutMs = 1_000)
            }
            runCatching { session.send("ATSH7DF") } // back to the normal broadcast header
        }
        return out
    }
}
