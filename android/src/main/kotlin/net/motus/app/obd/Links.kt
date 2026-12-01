package net.motus.app.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/** A text connection to an ELM327: send a command, get everything up to the '>' prompt. */
interface Link {
    suspend fun send(cmd: String, timeoutMs: Long = 2_000): String
    fun close()
}

class BluetoothLink private constructor(private val socket: BluetoothSocket) : Link {
    private val input = socket.inputStream
    private val output = socket.outputStream

    override suspend fun send(cmd: String, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        while (input.available() > 0) input.read(ByteArray(input.available())) // drop stale bytes
        output.write((cmd + "\r").toByteArray()); output.flush()
        val sb = StringBuilder()
        val buf = ByteArray(256)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val n = input.available()
            if (n > 0) {
                val r = input.read(buf, 0, minOf(n, buf.size))
                if (r < 0) throw IOException("adapter closed the connection")
                sb.append(String(buf, 0, r, Charsets.ISO_8859_1))
                if (sb.contains('>')) return@withContext sb.toString()
            } else delay(4)
        }
        throw IOException("no reply to $cmd within ${timeoutMs}ms")
    }

    override fun close() { runCatching { socket.close() } }

    companion object {
        private val SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        /** Which socket kind worked last per adapter, so background probes try only that one. */
        private val worked = java.util.concurrent.ConcurrentHashMap<String, Int>()

        /**
         * Connects over classic Bluetooth serial. The adapter must be paired in Android settings first.
         * [quick]: try only the socket kind that worked before (a background probe of an absent adapter
         * then costs one page timeout, about 5 s, instead of three).
         */
        @SuppressLint("MissingPermission")
        suspend fun connect(mac: String, quick: Boolean = false): BluetoothLink = withContext(Dispatchers.IO) {
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: throw IOException("this phone has no Bluetooth")
            if (!adapter.isEnabled) throw IOException("Bluetooth is off")
            val device = adapter.getRemoteDevice(mac)
            val attempts = listOf<() -> BluetoothSocket>(
                { device.createRfcommSocketToServiceRecord(SPP) },
                { device.createInsecureRfcommSocketToServiceRecord(SPP) },
                // Some clones only answer on channel 1 without an SDP record.
                { device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(device, 1) as BluetoothSocket },
            )
            var last: Exception? = null
            val order = worked[mac]?.let { w -> if (quick) listOf(w) else listOf(w) + attempts.indices.filter { it != w } } ?: attempts.indices.toList()
            for (i in order) {
                val s = runCatching { attempts[i]() }.getOrElse { last = it as? Exception; null } ?: continue
                try { s.connect(); worked[mac] = i; return@withContext BluetoothLink(s) }
                catch (e: Exception) { last = e; runCatching { s.close() } }
            }
            throw IOException("couldn't connect to the adapter (${last?.message ?: "unknown error"}). Is it plugged in and paired?")
        }
    }
}

/**
 * A pretend ELM327 on a pretend 2004 Corolla (ISO 9141-2), built from replies captured
 * from the real car. The engine "starts" a few seconds after connecting and goes for a drive.
 */
class DemoLink : Link {
    private val t0 = System.currentTimeMillis()
    private var coolant = 18.0
    private var cleared = false

    private fun secs() = (System.currentTimeMillis() - t0) / 1000.0
    private fun engineOn() = secs() > 6
    private fun speed(): Double { val s = secs() - 40; return if (s < 0 || !engineOn()) 0.0 else max(0.0, 65 + 30 * sin(s / 25) + Random.nextDouble(-2.0, 2.0)) }
    private fun rpm() = if (!engineOn()) 0.0 else if (speed() < 1) 760 + Random.nextDouble(-20.0, 20.0) else 1200 + speed() * 22
    private fun load() = if (!engineOn()) 0.0 else if (speed() < 1) 23.0 else 30 + 30 * max(0.0, sin(secs() / 7))
    private fun hex(vararg b: Int) = b.joinToString(" ") { "%02X".format(it.coerceIn(0, 255)) }

    override suspend fun send(cmd: String, timeoutMs: Long): String {
        delay(if (cmd.startsWith("AT")) 15 else 70) // roughly K-line speed
        coolant = (coolant + if (engineOn() && coolant < 88) 0.08 else 0.0)
        val c = cmd.uppercase().replace(" ", "")
        val reply = when {
            c == "ATZ" -> "\r\rELM327 v1.5"
            c == "ATI" -> "ELM327 v1.5"
            c == "ATRV" -> when {
                secs() in 5.5..6.3 -> "%.1fV".format(9.9)
                engineOn() -> "%.1fV".format(14.1 + Random.nextDouble(-0.1, 0.1))
                else -> "12.4V"
            }
            c == "ATDPN" -> "A3"
            c == "ATDP" -> "AUTO, ISO 9141-2"
            c.startsWith("AT") -> "OK"
            c == "0100" -> "41 00 BE 1F B8 10"
            c == "0101" -> if (cleared) "41 01 00 07 65 65" else "41 01 85 07 65 00"
            c == "03" -> if (cleared) "43 00 00 00 00 00 00" else "43 01 71 04 20 04 41\r43 04 42 04 46 00 00"
            c == "04" -> { cleared = true; "44" }
            c.length == 4 && c.startsWith("01") -> pid(c.substring(2).toInt(16)) ?: "NO DATA"
            c == "020200" -> if (cleared) "42 02 00 00 00" else "42 02 00 01 71"
            c.length == 6 && c.startsWith("02") && !cleared -> when (c.substring(2, 4)) {
                "0C" -> "42 0C 00 0B B8"; "0D" -> "42 0D 00 2D"; "05" -> "42 05 00 7B"; "07" -> "42 07 00 99"; "06" -> "42 06 00 8C"; else -> "NO DATA"
            }
            else -> "NO DATA"
        }
        return "$reply\r\r>"
    }

    private fun pid(p: Int): String? {
        val warm = coolant > 70
        val v = when (p) {
            0x04 -> hex(0x41, p, (load() * 2.55).roundToInt())
            0x05 -> hex(0x41, p, (coolant + 40).roundToInt())
            0x06 -> hex(0x41, p, (128 + (if (warm) Random.nextDouble(-5.0, 9.0) else 0.0) * 1.28).roundToInt())
            0x07 -> hex(0x41, p, (128 + (if (warm) 12.5 else 0.0) * 1.28).roundToInt())
            0x0C -> (rpm() * 4).roundToInt().let { hex(0x41, p, it shr 8, it and 0xFF) }
            0x0D -> hex(0x41, p, speed().roundToInt())
            0x0E -> hex(0x41, p, ((10 + Random.nextDouble(-2.0, 2.0) + 64) * 2).roundToInt())
            0x0F -> hex(0x41, p, 15 + 40)
            0x10 -> (rpm() * load() / 9000 * 100).roundToInt().let { hex(0x41, p, it shr 8, it and 0xFF) }
            0x11 -> hex(0x41, p, ((14 + load() / 4) * 2.55).roundToInt())
            0x14 -> hex(0x41, p, ((if (warm) 0.45 + 0.4 * sin(secs() * 2 * PI / 1.3) else 0.1) * 200).roundToInt(), 0xFF)
            0x15 -> hex(0x41, p, ((0.62 + 0.05 * sin(secs() / 3)) * 200).roundToInt(), 0xFF)
            0x13 -> hex(0x41, p, 0x03)
            0x1C -> hex(0x41, p, 0x06)
            else -> null
        }
        return if (!engineOn() && p != 0x05 && p != 0x0F && p != 0x0C) "NO DATA" else v
    }

    override fun close() {}
}
