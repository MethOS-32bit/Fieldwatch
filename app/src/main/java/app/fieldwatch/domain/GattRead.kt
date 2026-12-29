package app.fieldwatch.domain

/** Where one GATT read is. The last five are endings. */
enum class GattPhase(val textKey: String, val active: Boolean = false) {
    IDLE("gatt.read"),
    SEARCHING("gatt.searching", active = true),
    CONNECTING("gatt.connecting", active = true),
    READING("gatt.reading", active = true),
    DONE("gatt.done"),
    UNHEARD("gatt.unheard"),
    REFUSED("gatt.refused"),
    LOST("gatt.lost"),
    BLUETOOTH_OFF("gatt.bluetooth"),
}

data class GattField(val titleKey: String, val value: String)

/** One read the user asked for. It stays on the radio page and is not logged or exported. */
data class GattState(
    val mac: String = "",
    val phase: GattPhase = GattPhase.IDLE,
    val fields: List<GattField> = emptyList(),
    val services: List<String> = emptyList(),
) {
    /** The state as the page for [address] should show it. */
    fun of(address: String): GattState = if (mac.equals(address, ignoreCase = true)) this else GattState()
}

/**
 * What is read from a device, and how to print it.
 * Only values the Bluetooth standard describes as public facts about the product.
 * Reading anything else can make both devices ask to pair. The serial number is left out.
 */
object GattRead {
    private const val NAME = 0x2A00
    private const val APPEARANCE = 0x2A01
    private const val BATTERY = 0x2A19
    private const val PNP_ID = 0x2A50
    private const val MAX_TEXT = 80

    private val TEXTS = mapOf(
        NAME to "gatt.name",
        0x2A29 to "gatt.maker",
        0x2A24 to "gatt.model",
        0x2A27 to "gatt.hardware",
        0x2A26 to "gatt.firmware",
        0x2A28 to "gatt.software",
    )

    /** In the order they are read and shown. */
    val READABLE: List<Int> = listOf(NAME, 0x2A29, 0x2A24, 0x2A27, 0x2A26, 0x2A28, APPEARANCE, PNP_ID, BATTERY)

    fun field(code: Int, value: ByteArray): GattField? {
        fun byte(at: Int) = value[at].toInt() and 0xFF
        fun short(at: Int) = byte(at) or (byte(at + 1) shl 8)
        TEXTS[code]?.let { title -> return text(value)?.let { GattField(title, it) } }
        return when (code) {
            BATTERY -> value.takeIf { it.size == 1 && byte(0) <= 100 }?.let { GattField("gatt.battery", "${byte(0)}%") }
            APPEARANCE -> {
                val number = if (value.size == 2) short(0) else 0
                if (number == 0) null else GattField("gatt.type", RadioDb.appearance(number) ?: hex(number))
            }
            PNP_ID -> {
                if (value.size != 7) return null
                val maker = short(1)
                // 1 is a Bluetooth company id. 2 is a USB vendor id, which this app has no list for.
                val from = when (byte(0)) {
                    1 -> RadioDb.company(maker) ?: "Bluetooth ${hex(maker)}"
                    2 -> "USB ${hex(maker)}"
                    else -> return null
                }
                GattField("gatt.product", "$from · ${hex(short(3))}")
            }
            else -> null
        }
    }

    /** Two services every device has say nothing about it. */
    fun service(uuid: String): String? {
        val code = code(uuid) ?: return uuid.uppercase()
        if (code == 0x1800 || code == 0x1801) return null
        val number = "%04X".format(code)
        return RadioDb.serviceUuid(uuid)?.let { "$it ($number)" } ?: number
    }

    /** The assigned 16-bit number, or null for a maker's own UUID. */
    fun code(uuid: String): Int? {
        val text = uuid.lowercase()
        if (!text.startsWith("0000") || !text.endsWith("-0000-1000-8000-00805f9b34fb")) return null
        return text.substring(4, 8).toIntOrNull(16)
    }

    /** The device wrote this. Control and direction marks could change how the page reads. */
    private fun text(value: ByteArray): String? = value.toString(Charsets.UTF_8)
        .substringBefore('\u0000')
        .filter { it != '\uFFFD' && !it.isISOControl() && it.category != CharCategory.FORMAT }
        .trim()
        .take(MAX_TEXT)
        .ifEmpty { null }

    private fun hex(value: Int) = "0x%04X".format(value)
}
