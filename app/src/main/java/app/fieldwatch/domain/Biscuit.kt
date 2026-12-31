package app.fieldwatch.domain

import java.io.ByteArrayOutputStream
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlinx.serialization.Serializable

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

    const val STOP = "CMD:stopscan:"

    fun timeSync(now: OffsetDateTime = OffsetDateTime.now()): String =
        "TIME:SYNC:" + now.truncatedTo(ChronoUnit.SECONDS).format(TIME) + ":"

    private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")

    sealed interface Line {
        /** One radio the Biscuit heard. */
        data class Heard(val observation: Observation) : Line
        /** One Wi-Fi frame: who sent it, and who it was for. The signal is the sender's. */
        data class Station(val from: String, val to: String, val channel: Int, val rssi: Int, val at: Long) : Line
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
        line.startsWith("DATA:STA:") -> station(line.substring(9), at) ?: Line.Other
        line.startsWith("TIME:REQUEST") -> Line.TimeRequest
        line.startsWith("DATA:FLOCK:") -> heard(flock(line.substring(11), at))
        SCAN_REPLIES.any { line.startsWith(it) } -> {
            val result = line.substring(line.indexOf(':', 4) + 1).trim().trimEnd(':')
            if (result.startsWith("OK", ignoreCase = true)) Line.Started else Line.Refused(result.take(80))
        }
        line.startsWith("STATUS:2:") -> Line.Started
        line.startsWith("STATUS:1:") -> Line.Ready
        line.startsWith("ERROR:") -> Line.Refused(line.substring(6).trim().take(80))
        else -> Line.Other
    }

    private fun heard(observation: Observation?): Line =
        if (observation == null) Line.Other else Line.Heard(observation)

    /** Sender,Receiver,Channel,RSSI. Not in the shop's documents. Read from a Biscuit Ultra. */
    private fun station(body: String, at: Long): Line.Station? {
        val fields = body.split(',').map { it.trim() }
        if (fields.size < 4) return null
        return Line.Station(
            from = address(fields[0]) ?: return null,
            to = address(fields[1]) ?: return null,
            channel = fields[2].toIntOrNull()?.takeIf { it in 1..196 } ?: return null,
            rssi = signal(fields[3]) ?: return null,
            at = at,
        )
    }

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
     * MAC,Name,RSSI,Serial,Method[,Radio]. The Biscuit's own check for Flock cameras.
     * It also hears a camera that only probes for a network, which no AP record shows.
     */
    private fun flock(body: String, at: Long): Observation? {
        var fields = body.split(',').map { it.trim() }
        val said = fields.last().uppercase().takeIf { it == "WIFI" || it == "BLE" || it == "UNKNOWN" }
        if (said != null) fields = fields.dropLast(1)
        if (fields.size < 5) return null
        val mac = address(fields[0]) ?: return null
        val method = fields.last().uppercase().takeIf { METHOD.matches(it) } ?: return null
        val implied = BiscuitFlock.radio(method)
        val radio = when (said) {
            "WIFI" -> RadioKind.WIFI
            "BLE" -> RadioKind.BLE
            "UNKNOWN" -> return null
            else -> implied
        } ?: return null
        if (implied != null && implied != radio) return null
        val rssi = signal(fields[fields.size - 3]) ?: return null
        return Observation(
            kind = radio,
            mac = mac,
            name = fields.subList(1, fields.size - 3).joinToString(","),
            // WADDR1 names the receiver of a frame. The signal belongs to whoever sent it.
            rssi = if (method == "WADDR1") NO_SIGNAL else rssi,
            channel = 0,
            frequencyMhz = 0,
            hiddenSsid = false,
            serviceUuids = emptyList(),
            manufacturerId = null,
            manufacturerDataHex = "",
            rawHex = "",
            extras = "",
            at = at,
            facts = RadioFacts(biscuitFlock = method),
        )
    }

    private val SCAN_REPLIES = (BiscuitListen.entries.map { it.word } + "sniffbt").map { "RSP:$it:" }
    private val METHOD = Regex("[A-Z0-9_]{1,16}")

    /** [Rssi] reads this as not available. */
    private const val NO_SIGNAL = 127

    /**
     * The payload field as advertisement structures.
     * The Biscuit documents it as manufacturer data, which starts with the company ID.
     * Bytes that are already a whole advertisement stay as they are.
     */
    internal fun advertisement(bytes: ByteArray): ByteArray? {
        if (wholeAdvertisement(bytes)) return unpadded(bytes)
        if (bytes.size !in 2..254) return null
        return byteArrayOf((bytes.size + 1).toByte(), 0xFF.toByte()) + bytes
    }

    /**
     * The Biscuit pads the advertisement with zeros and can put the scan response after them.
     * A zero ends an advertisement, so the gap comes out.
     */
    private fun unpadded(bytes: ByteArray): ByteArray {
        val out = ArrayList<Byte>(bytes.size)
        var at = 0
        while (at < bytes.size) {
            val length = bytes[at].toInt() and 0xFF
            if (length == 0) {
                // Zeros up to the end already end it.
                at = (at until bytes.size).firstOrNull { bytes[it].toInt() != 0 }
                    ?: return out.toByteArray() + bytes.copyOfRange(at, bytes.size)
                continue
            }
            val end = minOf(at + length + 1, bytes.size)
            for (i in at until end) out += bytes[i]
            at = end
        }
        return out.toByteArray()
    }

    /** Starts with Flags, or is length-prefixed structures. Zeros can sit between them or at the end. */
    private fun wholeAdvertisement(bytes: ByteArray): Boolean {
        // The last structure can be cut short. Flags still say what the rest is.
        if (bytes.size > 3 && bytes[0].toInt() == 2 && bytes[1].toInt() == 1) return true
        var at = 0
        while (at < bytes.size) {
            val length = bytes[at].toInt() and 0xFF
            if (length == 0) {
                if (at == 0) return false
                at++
                continue
            }
            // Some lines carry a stray or cut tail. One whole structure is enough to know the layout.
            if (length < 2 || at + length >= bytes.size) return at > 0
            if (bytes[at + 1].toInt() and 0xFF !in AD_TYPES) return at > 0
            at += length + 1
        }
        return at > 0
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

/** One scan the Biscuit runs, and how long before the next one's turn. */
data class BiscuitTurn(val command: String, val ms: Long)

/** What the Biscuit listens for. Fewer bands can come around sooner. */
@Serializable
enum class BiscuitListen(internal val word: String, val wifi: Boolean, val bluetooth: Boolean) {
    /** 2.4 GHz Wi-Fi, 5 GHz Wi-Fi, Bluetooth, and the Biscuit's Flock check on one stream. */
    ALL("wardriveall", true, true),
    WIFI_24("wardrive", true, false),
    WIFI_5("wardrive5g", true, false),
    BLUETOOTH("btwardrive", false, true),
    /** Devices that use Wi-Fi networks. The networks themselves are only learned, not listed. */
    CLIENTS("scansta", true, false);

    /** Runs until [BiscuitProtocol.STOP]. */
    val command: String get() = "CMD:$word:"

    /**
     * The scans this choice goes around. One alone never ends.
     * The combined scan sends no Bluetooth payload, so [details] gives that a turn of its own.
     */
    fun turns(details: Boolean): List<BiscuitTurn> = when (this) {
        ALL -> listOf(BiscuitTurn(command, 45_000L)) +
            if (details) listOf(BiscuitTurn(DETAILS, 15_000L)) else emptyList()
        BLUETOOTH -> listOf(BiscuitTurn(if (details) DETAILS else command, 0L))
        // First which networks are here, two sweeps of both bands, then who uses them.
        CLIENTS -> listOf(BiscuitTurn(ALL.command, 20_000L), BiscuitTurn(command, 100_000L))
        else -> listOf(BiscuitTurn(command, 0L))
    }

    fun hears(kind: RadioKind): Boolean = if (kind == RadioKind.WIFI) wifi else bluetooth

    fun label(): String = when (this) {
        ALL -> LanguageText.text("biscuit.listen.all")
        WIFI_24 -> LanguageText.text("biscuit.listen.wifi24")
        WIFI_5 -> LanguageText.text("biscuit.listen.wifi5")
        BLUETOOTH -> LanguageText.text("biscuit.listen.bluetooth")
        CLIENTS -> LanguageText.text("biscuit.listen.clients")
    }

    companion object {
        /** Every Bluetooth radio with its whole advertisement. */
        const val DETAILS = "CMD:sniffbt:type=all"
    }
}

/**
 * What a Biscuit's Flock method is worth. The Biscuit Shop rates MFR, NAME, and
 * WPROBE as strong, and a serial-only name or an address prefix as a suspicion.
 */
object BiscuitFlock {
    fun strong(method: String): Boolean = method == "MFR" || method == "NAME" || method == "WPROBE"

    fun radio(method: String): RadioKind? = when (method) {
        "WPROBE", "WADDR1", "WADDR2" -> RadioKind.WIFI
        "MFR", "NAME", "SNAME" -> RadioKind.BLE
        else -> null
    }

    /** A later weak method does not replace a strong one. */
    fun merge(old: String?, newer: String?): String? =
        if (newer == null || (old != null && strong(old) && !strong(newer))) old else newer

    /**
     * The signature a strong method stands for. NAME needs none, because the name
     * itself is matched. A suspicion never labels a radio, so it never alerts.
     */
    fun fleetId(method: String?): String? = when (method) {
        "WPROBE" -> "fleet-flock-cameras"
        "MFR" -> "fleet-penguin"
        else -> null
    }

    fun line(method: String): String = LanguageText.text(
        if (strong(method)) "biscuit.flock.strong" else "biscuit.flock.weak",
        mapOf("method" to method),
    )
}

/** Records and different radios in the last minute, to compare one choice or place with another. */
class BiscuitRate {
    private val heard = ArrayDeque<Pair<Long, String>>()

    fun reset() = heard.clear()

    fun hear(at: Long, radio: String) {
        heard.addLast(at to radio)
        trim(at)
    }

    /** Records, then radios. */
    fun lastMinute(now: Long): Pair<Int, Int> {
        trim(now)
        return heard.size to heard.mapTo(HashSet()) { it.second }.size
    }

    private fun trim(now: Long) {
        while (heard.isNotEmpty() && (heard.first().first <= now - 60_000L || heard.size > 20_000)) heard.removeFirst()
    }
}

enum class BiscuitPhase { OFF, BLUETOOTH_OFF, SEARCHING, CONNECTING, STARTING, LISTENING, RETRYING }

data class BiscuitFound(val address: String, val rssi: Int)

data class BiscuitState(
    val phase: BiscuitPhase = BiscuitPhase.OFF,
    /** Records heard since the link came up. */
    val records: Long = 0L,
    /** Records and different radios in the last minute. */
    val minuteRecords: Int = 0,
    val minuteRadios: Int = 0,
    /** Radios this phone added details to since the link came up. */
    val filled: Int = 0,
    /** The Biscuit's own words when it refused the scan. */
    val refusal: String = "",
    /** The Settings search. Separate from the scan's own search for the chosen Biscuit. */
    val finding: Boolean = false,
    val found: List<BiscuitFound> = emptyList(),
) {
    val listening: Boolean get() = phase == BiscuitPhase.LISTENING

    fun filledLine(): String = LanguageText.text("biscuit.filled", mapOf("n" to filled.toString()))

    fun rateLine(): String = LanguageText.text(
        "biscuit.rate",
        mapOf("n" to minuteRecords.toString(), "radios" to minuteRadios.toString()),
    )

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
