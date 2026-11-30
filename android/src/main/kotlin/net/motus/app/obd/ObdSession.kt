package net.motus.app.obd

import net.motus.shared.Elm
import net.motus.shared.Pids
import net.motus.shared.PidDef
import net.motus.shared.Readiness
import net.motus.shared.ReadinessParser
import java.io.IOException

class ObdException(message: String) : Exception(message)

/** The car's snapshot of conditions when a code was set (mode 02, frame 0). */
data class FreezeFrame(val code: String?, val values: Map<String, Double>)

data class Codes(
    val stored: List<String>,
    val pending: List<String>,
    val permanent: List<String>,
    val readiness: Readiness?,
    val readAt: Long = System.currentTimeMillis(),
    val freeze: FreezeFrame? = null,
    /** From the car's own counters (newer cars): distance (km) and engine time (min) since codes were last cleared. */
    val sinceClearKm: Double? = null,
    val sinceClearMin: Double? = null,
)

/** Result of trying to clear particular codes one by one (UDS service 0x14 on CAN cars). */
data class SelectiveClear(val accepted: List<String>, val refused: Map<String, String>)

/** ELM327 session: set-up, protocol detection, PID discovery and reads. */
class ObdSession(private val link: Link) {
    var protocol: String = ""; private set
    var isCan: Boolean = false; private set
    var supported: Set<Int> = emptySet(); private set
    var vin: String? = null; private set

    suspend fun send(cmd: String, timeoutMs: Long = 2_000): String = link.send(cmd, timeoutMs)

    suspend fun init() {
        send("ATZ", 4_000)
        for (c in listOf("ATE0", "ATL0", "ATS1", "ATH0", "ATAT1", "ATSP0")) send(c)
        // The first request makes the adapter search for the car's protocol; it can take a while.
        val first = send("0100", 20_000)
        val bits = Elm.supportedBits(first, 0x00)
        if (bits.isEmpty()) throw ObdException(
            when (Elm.errorOf(first)) {
                "UNABLE TO CONNECT", "BUS INIT: ...ERROR" -> "The car isn't answering. Turn the key to ON (or start the engine) and try again."
                else -> "The car isn't answering (${Elm.errorOf(first) ?: first.trim()}). Turn the key to ON and try again."
            })
        protocol = Elm.lines(send("ATDP")).firstOrNull()?.removePrefix("AUTO, ") ?: ""
        isCan = Elm.isCanProtocol(send("ATDPN"))
        val all = bits.toMutableSet()
        var base = 0x20
        while ((base) in all && base <= 0xC0) {
            all += Elm.supportedBits(send("01%02X".format(base), 3_000), base)
            base += 0x20
        }
        supported = all
        vin = runCatching { Elm.vin(send("0902", 4_000)) }.getOrNull()
    }

    /** Reads one PID; null if the car didn't answer (normal with the engine off). */
    suspend fun read(def: PidDef): Double? = Elm.decodePid(send("01%02X".format(def.pid)), def)

    suspend fun battery(): Double? = Elm.volts(send("ATRV"))

    suspend fun codes(): Codes {
        val stored = Elm.dtcs(send("03", 5_000), 0x03, isCan)
        val pending = Elm.dtcs(send("07", 5_000), 0x07, isCan)
        val permanent = if (isCan) Elm.dtcs(send("0A", 5_000), 0x0A, isCan) else emptyList()
        val readiness = Elm.mode01(send("0101"), 0x01)?.let { ReadinessParser.parse(it) }
        val freeze = runCatching { freezeFrame() }.getOrNull()
        val km = if (0x31 in supported) Pids.byPid[0x31]?.let { read(it) } else null
        val min = if (0x4E in supported) Pids.byPid[0x4E]?.let { read(it) } else null
        return Codes(stored, pending, permanent, readiness, freeze = freeze, sinceClearKm = km, sinceClearMin = min)
    }

    private val freezePids = listOf(0x04, 0x05, 0x06, 0x07, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x2F, 0x46)

    /** Freeze frame 0: which code caused it and the engine conditions at that moment. Null if the car has none. */
    suspend fun freezeFrame(): FreezeFrame? {
        val head = Elm.mode02(send("020200", 3_000), 0x02) ?: return null
        if (head.size < 2 || (head[0] == 0 && head[1] == 0)) return null
        val values = mutableMapOf<String, Double>()
        for (pid in freezePids.filter { it in supported }) {
            val def = Pids.byPid[pid] ?: continue
            val b = Elm.mode02(send("02%02X00".format(pid)), pid) ?: continue
            if (b.size >= def.minBytes) values[def.key] = def.decode(b)
        }
        return FreezeFrame(Elm.dtcName(head[0], head[1]), values)
    }

    /**
     * Asks the engine (7E0) then transmission (7E1) module to clear each code individually
     * (UDS ClearDiagnosticInformation with that one code). CAN cars only; many accept it,
     * some refuse and only allow clearing everything. Callers re-read codes to confirm.
     */
    suspend fun clearSelected(codes: List<String>): SelectiveClear {
        if (!isCan) return SelectiveClear(emptyList(), codes.associateWith { "this car (pre-CAN) can only clear all codes at once" })
        val accepted = mutableListOf<String>(); val refused = mutableMapOf<String, String>()
        try {
            for (code in codes) {
                val bytes = Elm.dtcBytes(code)
                if (bytes == null) { refused[code] = "not a valid code"; continue }
                val (a, b) = bytes
                var ok = false; var why = "no answer"
                for (h in listOf("7E0", "7E1")) {
                    send("ATSH$h")
                    val f = Elm.frames(send("14%02X%02X00".format(a, b), 3_000))
                    if (f.any { it.firstOrNull() == 0x54 }) { ok = true; break }
                    f.firstOrNull { it.size >= 3 && it[0] == 0x7F && it[1] == 0x14 }?.let { why = nrc(it[2]) }
                }
                if (ok) accepted += code else refused[code] = why
            }
        } finally { runCatching { send("ATSH7DF") } }
        return SelectiveClear(accepted, refused)
    }

    private fun nrc(c: Int) = when (c) {
        0x11 -> "the module doesn't support clearing single codes"
        0x12, 0x31 -> "the module only clears all codes at once"
        0x13 -> "the module rejected the request format"
        0x22 -> "conditions not right (try with the engine off, key on)"
        0x33 -> "the module requires a security unlock"
        0x7F -> "not allowed in the normal diagnostic session"
        else -> "refused (code %02X)".format(c)
    }

    /** Mode 04: clears stored codes, turns off the check-engine light and resets readiness monitors. */
    suspend fun clearCodes() {
        val r = send("04", 5_000)
        if (Elm.frames(r).none { it.firstOrNull() == 0x44 }) throw IOException("the car didn't confirm clearing codes (${r.trim()})")
    }

    fun close() = link.close()
}
