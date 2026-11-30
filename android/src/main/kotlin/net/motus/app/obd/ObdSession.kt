package net.motus.app.obd

import net.motus.shared.Elm
import net.motus.shared.PidDef
import net.motus.shared.Readiness
import net.motus.shared.ReadinessParser
import java.io.IOException

class ObdException(message: String) : Exception(message)

data class Codes(
    val stored: List<String>,
    val pending: List<String>,
    val permanent: List<String>,
    val readiness: Readiness?,
    val readAt: Long = System.currentTimeMillis(),
)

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
        return Codes(stored, pending, permanent, readiness)
    }

    /** Mode 04: clears stored codes, turns off the check-engine light and resets readiness monitors. */
    suspend fun clearCodes() {
        val r = send("04", 5_000)
        if (Elm.frames(r).none { it.firstOrNull() == 0x44 }) throw IOException("the car didn't confirm clearing codes (${r.trim()})")
    }

    fun close() = link.close()
}
