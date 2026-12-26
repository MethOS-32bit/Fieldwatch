package app.fieldwatch.domain

import java.io.ByteArrayOutputStream
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * The text protocol a Biscuit (Ultra, Pro, Crumb, DIY) speaks over Bluetooth.
 * No Android types, so unit tests can feed it bytes.
 *
 * The Biscuit Shop documents it for other apps:
 * https://codehedge.github.io/Biscuit-Wiki/3rd-party-integration/wardrive.html
 */
object BiscuitProtocol {
    /** Every Biscuit advertises the same name, so match on the service. */
    const val SERVICE = "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
    const val COMMAND = "beb5483e-36e1-4688-b7f5-ea07361b26a8"
    const val RESPONSE = "beb5483e-36e1-4688-b7f5-ea07361b26a9"

    /** 2.4 GHz Wi-Fi, 5 GHz Wi-Fi, and Bluetooth on one stream until it is stopped. */
    const val START = "CMD:wardriveall:"
    const val STOP = "CMD:stopscan:"

    fun timeSync(now: OffsetDateTime = OffsetDateTime.now()): String =
        "TIME:SYNC:" + now.truncatedTo(ChronoUnit.SECONDS).format(TIME) + ":"

    private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")

    sealed interface Line {
        /** One radio the Biscuit heard. */
        data class Heard(val observation: Observation) : Line
        data object TimeRequest : Line
        /** The Biscuit accepted the scan command, or says that a scan is running. */
        data object Started : Line
        /** The Biscuit is idle. No more records follow. */
        data object Ready : Line
        /** The Biscuit refused the scan command. */
        data class Refused(val reason: String) : Line
        data object Other : Line
    }

    fun parse(line: String, at: Long): Line = when {
        line.startsWith("DATA:AP:") -> heard(wifi(line.substring(8), node = false, at))
        line.startsWith("DATA:NODEAP:") -> heard(wifi(line.substring(12), node = true, at))
        line.startsWith("DATA:BT:") -> heard(bluetooth(line.substring(8), node = false, at))
        line.startsWith("DATA:NODEBT:") -> heard(bluetooth(line.substring(12), node = true, at))
        line.startsWith("TIME:REQUEST") -> Line.TimeRequest
        line.startsWith("RSP:wardriveall:") -> {
            val result = line.substring(16).trim().trimEnd(':')
            if (result.startsWith("OK", ignoreCase = true)) Line.Started else Line.Refused(result.take(80))
        }
        line.startsWith("STATUS:2:") -> Line.Started
        line.startsWith("STATUS:1:") -> Line.Ready
        line.startsWith("ERROR:") -> Line.Refused(line.substring(6).trim().take(80))
        else -> Line.Other
    }

    private fun heard(observation: Observation?): Line =
        if (observation == null) Line.Other else Line.Heard(observation)

    /** SSID,BSSID,Channel,RSSI,Security. A record from a paired node ends with the node's address. */
    private fun wifi(body: String, node: Boolean, at: Long): Observation? {
        // Split from the right, so a comma in the name does not move the other fields.
        val fields = body.split(',').let { if (node) it.dropLast(1) else it }
        if (fields.size < 5) return null
        val tail = fields.takeLast(4).map { it.trim() }
        val mac = address(tail[0]) ?: return null
        val channel = tail[1].toIntOrNull()?.takeIf { it in 1..196 } ?: return null
        val rssi = signal(tail[2]) ?: return null
        val security = tail[3].takeIf { it.isNotEmpty() }
        val ssid = fields.dropLast(4).joinToString(",").trim { it <= ' ' || it == '\u007F' }
        return Observation(
            kind = RadioKind.WIFI,
            mac = mac,
            name = ssid,
            rssi = rssi,
            channel = channel,
            frequencyMhz = frequency(channel),
            hiddenSsid = ssid.isEmpty(),
            serviceUuids = emptyList(),
            manufacturerId = null,
            manufacturerDataHex = "",
            rawHex = "",
            extras = "",
            at = at,
            facts = RadioFacts(capabilities = security, security = security),
        )
    }

    /** Name,MAC,RSSI,Type[,Payload][,SF=XX]. A record from a paired node has the node's address, not a payload. */
    private fun bluetooth(body: String, node: Boolean, at: Long): Observation? {
        val fields = body.split(',')
        // The address right before a number is the radio, even when the name has a comma in it.
        val index = (1 until fields.size - 2).firstOrNull {
            address(fields[it].trim()) != null && signal(fields[it + 1].trim()) != null
        } ?: return null
        val mac = address(fields[index].trim()) ?: return null
        val rssi = signal(fields[index + 1].trim()) ?: return null
        val classic = fields[index + 2].trim().equals("Classic", ignoreCase = true)
        val payload = if (node) null else {
            fields.getOrNull(index + 3)?.trim()?.takeUnless { it.startsWith("SF=", ignoreCase = true) }
        }
        val ad = payload?.let(::hexBytes)?.let(::advertisement)
        return Observation(
            kind = RadioKind.BLE,
            mac = mac,
            name = fields.take(index).joinToString(",").trim(),
            rssi = rssi,
            channel = 0,
            frequencyMhz = 0,
            hiddenSsid = false,
            serviceUuids = emptyList(),
            manufacturerId = null,
            manufacturerDataHex = "",
            rawHex = ad?.toHexUpper().orEmpty(),
            extras = "",
            at = at,
            // Classic Bluetooth addresses are never random.
            facts = if (classic) RadioFacts(addressType = "Public") else RadioFacts.Empty,
        )
    }

    /**
     * The payload field as advertisement structures.
     * The Biscuit documents it as manufacturer data, which starts with the company ID.
     * Bytes that are already a whole advertisement stay as they are.
     */
    internal fun advertisement(bytes: ByteArray): ByteArray? {
        if (wholeAdvertisement(bytes)) return bytes
        if (bytes.size !in 2..254) return null
        return byteArrayOf((bytes.size + 1).toByte(), 0xFF.toByte()) + bytes
    }

    /** Length-prefixed structures that end exactly at the last byte, and start with Flags or hold manufacturer data. */
    private fun wholeAdvertisement(bytes: ByteArray): Boolean {
        var at = 0
        var known = false
        while (at < bytes.size) {
            val length = bytes[at].toInt() and 0xFF
            if (length < 2 || at + length >= bytes.size) return false
            val type = bytes[at + 1].toInt() and 0xFF
            if (type !in AD_TYPES) return false
            if (type == 0xFF || (type == 0x01 && length == 2)) known = true
            at += length + 1
        }
        return known
    }

    private val AD_TYPES = (0x01..0x0A).toSet() + setOf(0x0D, 0x14, 0x15, 0x16, 0x19, 0x1A, 0x1B, 0x1F, 0x20, 0x21, 0xFF)

    fun frequency(channel: Int): Int = when (channel) {
        in 1..13 -> 2407 + channel * 5
        14 -> 2484
        in 32..177 -> 5000 + channel * 5
        else -> 0
    }

    private val MAC = Regex("(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")

    private fun address(text: String): String? = text.uppercase().takeIf { MAC.matches(it) }

    /** A missing or bad number drops the record. It never becomes 0 dBm. */
    private fun signal(text: String): Int? = text.toIntOrNull()?.takeIf { it in -127..-1 }

    private fun hexBytes(text: String): ByteArray? {
        if (text.isEmpty() || text.length % 2 != 0 || text.length > 1024) return null
        if (text.any { it.digitToIntOrNull(16) == null }) return null
        return ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

/**
 * Notifications in, whole lines out. A line can be split across notifications,
 * also inside one character, so bytes are kept until the line ends.
 * A line over [maxBytes] is dropped whole, so its end is not read as a record.
 */
class BiscuitLines(private val maxBytes: Int = 2_048) {
    private val pending = ByteArrayOutputStream()
    private var dropping = false

    fun reset() {
        pending.reset()
        dropping = false
    }

    fun feed(chunk: ByteArray): List<String> {
        val out = ArrayList<String>(4)
        for (byte in chunk) {
            if (byte == '\n'.code.toByte()) {
                if (!dropping) {
                    val line = pending.toByteArray().toString(Charsets.UTF_8).trim()
                    if (line.isNotEmpty()) out += line
                }
                reset()
            } else if (!dropping) {
                if (pending.size() >= maxBytes) {
                    pending.reset()
                    dropping = true
                } else {
                    pending.write(byte.toInt())
                }
            }
        }
        return out
    }
}

enum class BiscuitPhase { OFF, BLUETOOTH_OFF, SEARCHING, CONNECTING, STARTING, LISTENING, RETRYING }

data class BiscuitFound(val address: String, val rssi: Int)

data class BiscuitState(
    val phase: BiscuitPhase = BiscuitPhase.OFF,
    /** Records heard since the link came up. */
    val records: Long = 0L,
    /** The Biscuit's own words when it refused the scan. */
    val refusal: String = "",
    /** The Settings search. Separate from the scan's own search for the chosen Biscuit. */
    val finding: Boolean = false,
    val found: List<BiscuitFound> = emptyList(),
) {
    val listening: Boolean get() = phase == BiscuitPhase.LISTENING

    fun line(): String = when (phase) {
        BiscuitPhase.OFF -> LanguageText.text("biscuit.state.off")
        BiscuitPhase.BLUETOOTH_OFF -> LanguageText.text("biscuit.state.bluetooth")
        BiscuitPhase.SEARCHING -> LanguageText.text("biscuit.state.searching")
        BiscuitPhase.CONNECTING -> LanguageText.text("biscuit.state.connecting")
        BiscuitPhase.STARTING -> LanguageText.text("biscuit.state.starting")
        BiscuitPhase.LISTENING -> LanguageText.text("biscuit.state.listening")
        BiscuitPhase.RETRYING -> LanguageText.text("biscuit.state.retrying")
    }
}
