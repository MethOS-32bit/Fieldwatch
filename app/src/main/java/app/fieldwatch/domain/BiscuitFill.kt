package app.fieldwatch.domain

/**
 * Adds what this phone hears to the Bluetooth radios a Biscuit hears.
 *
 * Most Biscuit records have only a name and an address. The phone hears the rest of
 * the same advertisement. Presence, signal, and distance stay the
 * Biscuit's. A radio only the phone hears is not shown.
 */
class BiscuitFill(private val registered: (String) -> Boolean? = ::registeredPrefix) {
    private class Radio {
        var biscuitAt = 0L
        var phone: Observation? = null
        /** From Android 15 the phone knows it. It never changes for one address. */
        var addressType: String? = null
        var sentRaw = ""
        var sentAt = 0L
        var filled = false
    }

    private val radios = object : LinkedHashMap<String, Radio>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Radio>): Boolean = size > CAP
    }

    /** Different radios that got details from the phone since [reset]. */
    @Volatile
    var filled = 0
        private set

    @Synchronized
    fun reset() {
        radios.clear()
        filled = 0
    }

    /** A record from the Biscuit, with the phone's recent details and the address type. */
    @Synchronized
    fun heard(record: Observation): Observation {
        if (record.kind != RadioKind.BLE) return record
        val mac = MacUtil.normalize(record.mac)
        val radio = radios.getOrPut(mac) { Radio() }
        radio.biscuitAt = record.at
        // A record with its own payload is newer than what the phone heard.
        val details = radio.phone?.takeIf { record.rawHex.isEmpty() && record.at - it.at <= RECENT_MS }
        return if (details == null) typed(record, radio) else join(record, details, radio, record.at)
    }

    /**
     * Something this phone heard. Returns a row update when the Biscuit heard the same
     * radio lately and these details are new. The update has no signal, and the time is
     * the Biscuit's, so it cannot keep a radio on the list.
     */
    @Synchronized
    fun phone(heard: Observation): Observation? {
        if (heard.kind != RadioKind.BLE || heard.rawHex.isEmpty()) return null
        val mac = MacUtil.normalize(heard.mac)
        val radio = radios.getOrPut(mac) { Radio() }
        radio.phone = heard
        heard.facts.addressType?.takeIf { it == "Public" || it == "Random" }?.let { radio.addressType = it }
        if (radio.biscuitAt == 0L || heard.at - radio.biscuitAt > RECENT_MS) return null
        if (heard.rawHex == radio.sentRaw || heard.at - radio.sentAt < GAP_MS) return null
        return join(heard.copy(rssi = NO_SIGNAL, at = radio.biscuitAt), heard, radio, heard.at)
    }

    private fun join(base: Observation, details: Observation, radio: Radio, now: Long): Observation {
        radio.sentRaw = details.rawHex
        radio.sentAt = now
        if (!radio.filled) {
            radio.filled = true
            filled++
        }
        return typed(
            base.copy(
                name = base.name.ifBlank { details.name },
                serviceUuids = (base.serviceUuids + details.serviceUuids).distinct(),
                manufacturerId = details.manufacturerId ?: base.manufacturerId,
                manufacturerDataHex = details.manufacturerDataHex.ifEmpty { base.manufacturerDataHex },
                rawHex = details.rawHex,
                facts = base.facts.merge(details.facts),
            ),
            radio,
        )
    }

    private fun typed(record: Observation, radio: Radio): Observation {
        val said = record.facts.addressType?.takeIf { it == "Public" || it == "Random" }
        val type = radio.addressType ?: said ?: guess(record.mac) ?: return record
        return if (type == record.facts.addressType) record else record.copy(facts = record.facts.copy(addressType = type))
    }

    /**
     * Random when no maker owns the address prefix. A maker's address never has the local
     * bit set, and a random address never starts with the bits 10. Null when it could be either.
     */
    private fun guess(mac: String): String? {
        val first = MacUtil.normalize(mac).substringBefore(":").toIntOrNull(16) ?: return null
        if (first shr 6 == 2) return null
        if (first and 0x02 != 0) return "Random"
        return if (registered(mac) == false) "Random" else null
    }

    companion object {
        const val RECENT_MS = 60_000L
        private const val GAP_MS = 1_000L
        private const val CAP = 4_000

        /** [Rssi] reads this as not available. */
        private const val NO_SIGNAL = 127

        /** Null until the maker list is loaded. */
        private fun registeredPrefix(mac: String): Boolean? =
            if (RadioDb.isReady()) RadioDb.vendorForMac(mac) != null else null
    }
}
