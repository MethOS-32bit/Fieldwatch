package app.fieldwatch.domain

import app.fieldwatch.data.DeviceStore
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiscuitFillTest {
    private val mac = "4C:11:22:33:44:55"
    private val t0 = System.currentTimeMillis() - 5_000L

    private fun biscuit(at: Long, address: String = mac, rssi: Int = -50) =
        (BiscuitProtocol.parse("DATA:BT:,$address,$rssi,BLE", at) as BiscuitProtocol.Line.Heard).observation

    private fun phone(at: Long, raw: String = "0201060302AAFE", type: String? = null) = biscuit(at, rssi = -90).copy(
        name = "Sensor", serviceUuids = listOf("FEAA"), rawHex = raw,
        facts = RadioFacts(addressType = type, advFlags = 6, serviceData = listOf(ServiceDataRecord("FEAA", "00"))),
    )

    @Test
    fun aBiscuitRecordGetsThePhonesDetailsAndKeepsItsSignal() {
        val fill = BiscuitFill { null }
        assertNull("the Biscuit has not heard it", fill.phone(phone(t0)))
        val row = fill.heard(biscuit(t0 + 1_000L))
        assertEquals("Sensor", row.name)
        assertEquals(listOf("FEAA"), row.serviceUuids)
        assertEquals(1, row.facts.serviceData.size)
        assertEquals(-50, row.rssi)
        assertEquals(t0 + 1_000L, row.at)
        assertEquals(1, fill.filled)
        assertEquals("", fill.heard(biscuit(t0 + BiscuitFill.RECENT_MS + 1L)).name)
    }

    @Test
    fun laterDetailsUpdateTheRowOnceWithoutTouchingSignalOrTime() {
        val fill = BiscuitFill { null }
        val store = DeviceStore()
        store.ingest(fill.heard(biscuit(t0)), emptyList(), 30)
        val row = store.ingest(fill.phone(phone(t0 + 2_000L))!!, emptyList(), 30)
        assertEquals("Sensor", row.name)
        assertEquals(-50, row.rssi)
        assertEquals(1, row.rssiHistory.size)
        assertEquals(t0, row.lastSeen)
        assertNull("same bytes", fill.phone(phone(t0 + 4_000L)))
        assertTrue(fill.phone(phone(t0 + 6_000L, raw = "020106")) != null)
        assertNull("too soon", fill.phone(phone(t0 + 6_100L, raw = "020107")))
        assertNull("the Biscuit lost it", fill.phone(phone(t0 + 90_000L, raw = "020108")))
    }

    @Test
    fun thePhonesAddressTypeOutlivesItsDetails() {
        val fill = BiscuitFill { false }
        assertEquals("Random", fill.heard(biscuit(t0)).facts.addressType)
        fill.phone(phone(t0 + 1_000L, type = "Public"))
        assertEquals("Public", fill.heard(biscuit(t0 + 200_000L)).facts.addressType)
        // Before Android 15 the phone does not say.
        assertEquals("Random", BiscuitFill { false }.run { phone(phone(t0, type = "Unknown")); heard(biscuit(t0)) }.facts.addressType)
    }

    @Test
    fun addressGuess() {
        fun type(address: String, registered: Boolean?) = BiscuitFill { registered }.heard(biscuit(t0, address)).facts.addressType
        assertEquals("Random", type("4C:11:22:33:44:55", false))
        assertNull(type("4C:11:22:33:44:55", true))
        assertNull("list not loaded", type("4C:11:22:33:44:55", null))
        assertEquals("Random", type("C2:11:22:33:44:55", true))
        assertNull("no random address starts this way", type("84:11:22:33:44:55", false))
    }

    @Test
    fun theRealMakerListTellsMostRandomAddressesApart() {
        val file = listOf("src/main/assets", "app/src/main/assets").map { File("$it/lookups/radiodb.bin") }.first { it.isFile }
        val db = makers(file.readBytes())
        assertTrue("${db.size} makers", db.size > 30_000)
        val fill = BiscuitFill { it.replace(":", "").take(6).toInt(16) in db }
        val dice = Random(7)
        val macs = List(4_000) {
            val b = dice.nextBytes(6)
            b[0] = ((b[0].toInt() and 0x3F) or 0x40).toByte()
            b.joinToString(":") { "%02X".format(it) }
        }
        val now = macs.count { fill.heard(biscuit(t0, it)).facts.addressType == "Random" }
        val before = macs.count { MacUtil.isRandomized(it) }
        println("random addresses recognized: before $before, now $now of ${macs.size}")
        assertTrue(now > macs.size * 95 / 100)
        // Makers' own addresses: Apple, Samsung, Espressif, Flock.
        listOf("F0:18:98", "8C:F5:A3", "24:0A:C4", "B4:1E:52").forEach {
            assertFalse(it, fill.heard(biscuit(t0, "$it:01:02:03")).facts.addressType == "Random")
        }
    }

    /** The 24-bit maker prefixes in the bundled list. Read here, so other tests still run without the list. */
    private fun makers(bytes: ByteArray): Set<Int> {
        val head = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        head.position(12)
        repeat(head.int) {
            val tag = ByteArray(4).also { head.get(it) }.toString(Charsets.US_ASCII).trimEnd('\u0000')
            val at = head.int
            if (tag == "mal") {
                val part = ByteBuffer.wrap(bytes, at, bytes.size - at).order(ByteOrder.LITTLE_ENDIAN)
                return List(part.int) { part.int }.toSet()
            }
        }
        error("no maker list")
    }
}
