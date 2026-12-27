package app.fieldwatch.domain

/** The network a Wi-Fi client was talking to. Blank when it is not known. */
data class WifiClient(val ap: String = "", val network: String = "") {
    /** Network name and address for the radio page. Privacy mode masks the address. */
    fun line(demo: Boolean): String = "$network ${MacUtil.screenMac(ap, demo)}".trim()

    companion object {
        /** The newest network. A frame that names none, or the same one without its name, keeps the old. */
        fun merge(old: WifiClient?, newer: WifiClient?): WifiClient? = when {
            old == null || newer == null -> newer ?: old
            newer.ap.isBlank() || (newer.ap == old.ap && newer.network.isBlank()) -> old
            else -> newer
        }
    }
}

/** Not a network: a phone, laptop, camera, or other device that uses one. */
val Sighting.isWifiClient: Boolean get() = kind == RadioKind.WIFI && facts.wifiClient != null

/** "Client of Cafe", or "Wi-Fi client" when the network has no known name. */
fun WifiClient.title(): String =
    if (network.isBlank()) LanguageText.text("biscuit.client")
    else LanguageText.text("biscuit.client.of", mapOf("name" to network))

/**
 * Finds the client in a Biscuit station record. A record names who sent a frame and
 * who it was for, and either side can be the access point. The signal is the sender's,
 * so only a client that sent something counts.
 */
class WifiClients {
    /** Access point address to its network name. */
    private val networks = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > CAP
    }
    private val shown = object : LinkedHashMap<String, Unit>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>): Boolean = size > CAP
    }

    /** Learns an access point. True when it was listed as a client before, so its row needs this record. */
    fun network(record: Observation): Boolean {
        val mac = MacUtil.normalize(record.mac)
        networks[mac] = record.name.ifBlank { networks[mac].orEmpty() }
        return shown.remove(mac) != null
    }

    /** Null when the sender is an access point, or is not a real address. */
    fun client(frame: BiscuitProtocol.Line.Station): Observation? {
        val from = MacUtil.normalize(frame.from)
        val to = MacUtil.normalize(frame.to)
        if (group(from) || from == EMPTY || to == EMPTY || from == to) return null
        if (group(to)) {
            // A client sends its multicast through the access point, so this one is an access point.
            // Broadcast can also be a client looking for networks. It settles nothing.
            if (to != BROADCAST && from !in networks) networks[from] = ""
            return null
        }
        if (from in networks) return null
        shown[from] = Unit
        return Observation(
            kind = RadioKind.WIFI,
            mac = from,
            name = "",
            rssi = frame.rssi,
            channel = frame.channel,
            frequencyMhz = BiscuitProtocol.frequency(frame.channel),
            hiddenSsid = false,
            serviceUuids = emptyList(),
            manufacturerId = null,
            manufacturerDataHex = "",
            rawHex = "",
            extras = "",
            at = frame.at,
            facts = RadioFacts(wifiClient = WifiClient(to, networks[to].orEmpty())),
        )
    }

    private fun group(mac: String): Boolean = (mac.take(2).toIntOrNull(16) ?: 1) and 1 != 0

    private companion object {
        const val CAP = 4_000
        const val BROADCAST = "FF:FF:FF:FF:FF:FF"
        const val EMPTY = "00:00:00:00:00:00"
    }
}
