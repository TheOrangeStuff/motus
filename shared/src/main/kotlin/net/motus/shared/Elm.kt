package net.motus.shared

/**
 * Parsing of ELM327 text responses. The adapter is configured with
 * ATE0 (no echo), ATL0 (no linefeeds), ATS1 (spaces), ATH0 (no headers).
 */
object Elm {
    private val errors = listOf(
        "NO DATA", "UNABLE TO CONNECT", "CAN ERROR", "BUS ERROR", "BUS BUSY",
        "ERROR", "STOPPED", "BUFFER FULL", "FB ERROR", "DATA ERROR", "?",
    )

    class ElmError(message: String) : Exception(message)

    /** Lines of a raw response with prompts, status noise and blank lines removed. */
    fun lines(raw: String): List<String> = raw
        .replace(">", "")
        .split('\r', '\n')
        .map { it.trim() }
        .map { it.replace("SEARCHING...", "").replace(Regex("BUS INIT:\\s*\\.*\\s*OK"), "").trim() }
        .filter { it.isNotEmpty() }

    fun errorOf(raw: String): String? {
        val ls = lines(raw)
        return ls.firstOrNull { l -> errors.any { l.uppercase().startsWith(it) } }
    }

    private fun hex(tokenized: String): IntArray? {
        val parts = tokenized.split(' ').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.any { it.length != 2 || it.toIntOrNull(16) == null }) return null
        return parts.map { it.toInt(16) }.toIntArray()
    }

    /**
     * Frames in a response. ISO-TP multi-frame responses ("014", "0: ..", "1: ..")
     * are joined into one frame and trimmed to the declared length.
     */
    fun frames(raw: String): List<IntArray> {
        val ls = lines(raw)
        val seg = Regex("^([0-9A-F]):\\s*(.*)$")
        if (ls.any { seg.matches(it) }) {
            val declared = ls.firstOrNull { it.matches(Regex("^[0-9A-F]{3}$")) }?.toInt(16)
            val data = ls.mapNotNull { seg.find(it) }
                .flatMap { m -> hex(m.groupValues[2])?.toList() ?: emptyList() }
            val joined = if (declared != null && declared <= data.size) data.take(declared) else data
            return listOf(joined.toIntArray())
        }
        return ls.mapNotNull { hex(it) }
    }

    /** Data bytes of a mode-01 response for [pid], from the first ECU that answered. */
    fun mode01(raw: String, pid: Int): IntArray? {
        val f = frames(raw).firstOrNull { it.size >= 2 && it[0] == 0x41 && it[1] == pid } ?: return null
        return f.copyOfRange(2, f.size)
    }

    fun decodePid(raw: String, def: PidDef): Double? {
        val b = mode01(raw, def.pid) ?: return null
        if (b.size < def.minBytes) return null
        return def.decode(b)
    }

    /** PIDs set in a "supported PIDs" bitmap reply to 01 [base] (base = 0x00, 0x20, ...). */
    fun supportedBits(raw: String, base: Int): Set<Int> {
        val b = mode01(raw, base) ?: return emptySet()
        if (b.size < 4) return emptySet()
        val out = mutableSetOf<Int>()
        for (i in 0 until 32) {
            val byte = b[i / 8]
            if (byte and (0x80 shr (i % 8)) != 0) out += base + i + 1
        }
        return out
    }

    /**
     * "Which of the next 32 are supported" bitmap for any service (01, 06, 09, 21...).
     * ISO/KWP mode 09 replies carry a message-count byte before the bitmap.
     */
    fun supportedBitsFor(raw: String, service: Int, base: Int, isCan: Boolean): Set<Int> {
        val f = frames(raw).firstOrNull { it.size >= 6 && it[0] == service + 0x40 && it[1] == base } ?: return emptySet()
        val start = if (!isCan && service == 0x09 && f.size >= 7) 3 else 2
        val out = mutableSetOf<Int>()
        for (i in 0 until 32) {
            val byte = f.getOrNull(start + i / 8) ?: break
            if (byte and (0x80 shr (i % 8)) != 0) out += base + i + 1
        }
        return out
    }

    fun dtcName(a: Int, b: Int): String {
        val letter = "PCBU"[a shr 6]
        val d2 = (a shr 4) and 0x3
        return "%c%d%X%X%X".format(letter, d2, a and 0xF, b shr 4, b and 0xF)
    }

    /**
     * Trouble codes from a mode 03 (stored), 07 (pending) or 0A (permanent) reply.
     * CAN replies carry a count byte after the service id; ISO 9141/KWP replies don't
     * and pad every frame to three codes with 00 00.
     */
    fun dtcs(raw: String, service: Int, isCan: Boolean): List<String> {
        val sid = service + 0x40
        val out = linkedSetOf<String>()
        for (f in frames(raw)) {
            if (f.isEmpty() || f[0] != sid) continue
            val start = if (isCan) 2 else 1
            var i = start
            while (i + 1 < f.size) {
                val a = f[i]; val b = f[i + 1]
                if (a != 0 || b != 0) out += dtcName(a, b)
                i += 2
            }
        }
        return out.toList()
    }

    /** "P0171" -> the two J2012 bytes (0x01, 0x71). */
    fun dtcBytes(code: String): Pair<Int, Int>? {
        if (code.length != 5) return null
        val letter = "PCBU".indexOf(code[0].uppercaseChar()); val d2 = code[1].digitToIntOrNull() ?: return null
        val rest = code.substring(2).toIntOrNull(16) ?: return null
        if (letter < 0 || d2 > 3) return null
        return ((letter shl 6) or (d2 shl 4) or (rest shr 8)) to (rest and 0xFF)
    }

    /** Data bytes of a mode-02 (freeze frame) reply for [pid], frame 0: "42 pid 00 data...". */
    fun mode02(raw: String, pid: Int): IntArray? {
        val f = frames(raw).firstOrNull { it.size >= 4 && it[0] == 0x42 && it[1] == pid } ?: return null
        return f.copyOfRange(3, f.size)
    }

    /** VIN from a 09 02 reply (CAN multi-frame or ISO line-per-chunk), or null. */
    fun vin(raw: String): String? {
        val bytes = mutableListOf<Int>()
        for (f in frames(raw)) {
            if (f.size < 3 || f[0] != 0x49 || f[1] != 0x02) continue
            bytes += f.drop(3)
        }
        val s = bytes.filter { it in 0x30..0x5A }.map { it.toChar() }.joinToString("")
        return if (s.length >= 17) s.takeLast(17) else null
    }

    /** Volts from an ATRV reply such as "12.4V". */
    fun volts(raw: String): Double? =
        Regex("(\\d+(?:\\.\\d+)?)\\s*V").find(lines(raw).joinToString(" "))?.groupValues?.get(1)?.toDoubleOrNull()

    /** True for protocols 6–9 (ISO 15765-4 CAN), from an ATDPN reply like "A6" or "6". */
    fun isCanProtocol(dpn: String): Boolean {
        val c = lines(dpn).firstOrNull()?.trimStart('A')?.firstOrNull() ?: return false
        return c in '6'..'9' || c in 'A'..'C'
    }
}

data class Monitor(val name: String, val supported: Boolean, val complete: Boolean)
data class Readiness(val milOn: Boolean, val dtcCount: Int, val monitors: List<Monitor>)

object ReadinessParser {
    private val continuous = listOf("Misfire", "Fuel system", "Components")
    private val spark = listOf(
        "Catalyst", "Heated catalyst", "EVAP system", "Secondary air",
        "A/C refrigerant", "O2 sensor", "O2 sensor heater", "EGR system",
    )

    /** Decodes PID 01 01 for a spark-ignition engine. */
    fun parse(b: IntArray): Readiness? {
        if (b.size < 4) return null
        val mons = mutableListOf<Monitor>()
        continuous.forEachIndexed { i, n ->
            mons += Monitor(n, b[1] and (1 shl i) != 0, b[1] and (1 shl (i + 4)) == 0)
        }
        spark.forEachIndexed { i, n ->
            mons += Monitor(n, b[2] and (1 shl i) != 0, b[3] and (1 shl i) == 0)
        }
        return Readiness(b[0] and 0x80 != 0, b[0] and 0x7F, mons)
    }
}
