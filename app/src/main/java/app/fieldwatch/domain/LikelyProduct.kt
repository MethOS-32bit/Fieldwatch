package app.fieldwatch.domain

/**
 * A closer guess inside one signature: which Apple, Samsung, or Windows product.
 * Only Microsoft's type number is a documented statement by the device. The rest are
 * patterns seen on devices whose names were known, so those titles say Likely.
 */
object LikelyProduct {
    data class Product(val name: String, val phrase: String, val bucket: String, val stated: Boolean = false) {
        fun title(): String = if (stated) name else "Likely $name"
    }

    private val IPHONE = Product("iPhone", "an iPhone", "phone")
    private val IPAD = Product("iPad", "an iPad", "phone")
    private val IPAD_OR_MAC = Product("iPad or Mac", "an iPad or Mac", "phone")
    private val WATCH = Product("Apple Watch", "an Apple Watch", "wearable")

    private val SAMSUNG = listOf(
        "42048340" to Product("Samsung soundbar", "a Samsung soundbar", "audio-speaker"),
        "021861" to Product("Samsung phone", "a Samsung phone", "phone"),
    )

    private val WINDOWS = mapOf(
        1 to Product("Xbox", "an Xbox", "computer", stated = true),
        9 to Product("Windows PC", "a Windows PC", "computer", stated = true),
        14 to Product("Surface Hub", "a Surface Hub", "computer", stated = true),
        15 to Product("Windows laptop", "a Windows laptop", "computer", stated = true),
        16 to Product("Windows tablet", "a Windows tablet", "computer", stated = true),
    )

    private val IPHONE_FLAGS = setOf(0x19, 0x1A, 0x1B, 0x1E, 0x1F)

    fun read(device: Sighting): Product? {
        if (device.kind != RadioKind.BLE) return null
        val records = device.facts.mfgRecords.ifEmpty {
            device.manufacturerId?.let { listOf(MfgRecord(it, device.manufacturerDataHex)) }.orEmpty()
        }
        val apple = records.filter { it.companyId == 0x004C }.mapNotNull { bytes(it.dataHex) }
        if (apple.isNotEmpty()) return apple(apple, device.facts.txPowerDbm)
        for (record in records) {
            val found = when (record.companyId) {
                0x0075 -> SAMSUNG.firstOrNull { record.dataHex.startsWith(it.first, ignoreCase = true) }?.second
                0x0006 -> bytes(record.dataHex)?.takeIf { it.size >= 2 && it[0] == 1 }?.let { WINDOWS[it[1] and 0x1F] }
                else -> null
            }
            if (found != null) return found
        }
        return null
    }

    /** Apple does not send the model. Its Nearby Info flags and stated power differ by product. */
    private fun apple(payloads: List<IntArray>, power: Int?): Product? {
        val info = payloads.firstNotNullOfOrNull(::nearbyInfo) ?: return null
        val primary = info[0] and 0x10 != 0
        val flags = info[1]
        // An iPhone app in the background sends this. A watch does not.
        val background = payloads.any { it.isNotEmpty() && it[0] == 0x01 }
        return when {
            flags == 0x98 || (flags == 0x18 && !primary) -> if (background) IPHONE else WATCH
            power == 17 -> IPAD
            primary || flags in IPHONE_FLAGS || power == 7 || power == 8 -> IPHONE
            flags == 0x1D -> IPAD_OR_MAC
            else -> null
        }
    }

    private fun nearbyInfo(payload: IntArray): IntArray? {
        var at = 0
        while (at + 2 <= payload.size) {
            val end = at + 2 + payload[at + 1]
            if (payload[at + 1] == 0 || end > payload.size) return null
            if (payload[at] == 0x10 && payload[at + 1] >= 2) return payload.copyOfRange(at + 2, end)
            at = end
        }
        return null
    }

    private fun bytes(hex: String): IntArray? {
        val clean = hex.filter { it.isLetterOrDigit() }
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return IntArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toIntOrNull(16) ?: return null }
    }
}
