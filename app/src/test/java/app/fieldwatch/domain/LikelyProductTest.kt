package app.fieldwatch.domain

import app.fieldwatch.data.ADDED_BY_FORK
import app.fieldwatch.data.DeviceStore
import app.fieldwatch.data.forkMigrate
import app.fieldwatch.radio.BleAdParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Layouts are what real devices send. Addresses and changing bytes are made up. */
class LikelyProductTest {
    private val fleets = DefaultCatalog.fleets()
    private val names = fleets.associate { it.id to it.name }

    private fun hear(hex: String, name: String = ""): Sighting {
        val line = "DATA:BT:$name,4C:00:00:00:00:01,-70,BLE,${hex.uppercase()}"
        val heard = BiscuitProtocol.parse(line, System.currentTimeMillis()) as BiscuitProtocol.Line.Heard
        return DeviceStore().ingest(BleAdParser.decoded(heard.observation), fleets, 30)
    }

    private fun title(hex: String): String = hear(hex).let { row -> row.listTitle(row.fleetIds.map(names::getValue)) }
    private fun ids(hex: String, name: String = "") = hear(hex, name).fleetIds
    private fun maker(id: String, data: String) = "%02X".format(3 + data.length / 2) + "FF" + id.drop(2) + id.take(2) + data

    @Test
    fun appleProducts() {
        assertEquals("Likely Apple Watch", title("02011a0aff4c0010052098112233020a00"))
        assertEquals("Likely iPhone", title("02011a0bff4c0010063c1911223344020a00"))
        assertEquals("Likely iPad", title("02011a020a110bff4c001006021d11223344"))
        assertEquals("Likely iPad or Mac", title("02011a020a0c0bff4c001006011d11223344"))
        // The same flags as a watch, next to what a background iPhone app sends.
        assertEquals("Likely iPhone", title("02011a020a0c0aff4c001005231811223314ff4c000100000000000000000000000080000000"))
        assertEquals("iPhone, iPad, or Mac", title("02011a0aff4c0010052838112233020a00"))
        // A length past the end.
        assertNull(LikelyProduct.read(hear(maker("004C", "10FF01"))))
    }

    @Test
    fun samsungAndWindowsProducts() {
        assertEquals("Likely Samsung soundbar", title(maker("0075", "4204834011")))
        assertEquals("Likely Samsung phone", title(maker("0075", "0218611122")))
        assertEquals(setOf("fleet-samsung-tv"), ids(maker("0075", "0218341122")))
        assertEquals(setOf("fleet-galaxy-watch"), ids(maker("0075", "0100020001AA")))
        assertEquals("Windows PC", title(maker("0006", "010920221122")))
        assertEquals("Windows laptop", title(maker("0006", "010F20221122")))
        assertEquals("Xbox", title(maker("0006", "010120221122")))
    }

    @Test
    fun onlyAStatedAirTagIsAnAirTag() {
        val key = "11".repeat(24)
        assertEquals(setOf("fleet-apple-findmy"), ids("07ff4c0012020001"))
        assertEquals(setOf("fleet-apple-findmy"), ids(maker("004C", "121900$key")))
        assertEquals(setOf("fleet-airtag"), ids(maker("004C", "121910$key")))
        assertEquals(setOf("fleet-airtag"), ids(maker("004C", "121920$key")))
        assertEquals(setOf("fleet-airtag"), ids("07ff4c0012020001", name = "AirTag"))
        assertEquals("Apple device using Find My", title("07ff4c0012020001"))
        // The new row does not need the AirTag row switched on.
        val line = "DATA:BT:,4C:00:00:00:00:01,-70,BLE,07FF4C0012020001"
        val heard = BiscuitProtocol.parse(line, System.currentTimeMillis()) as BiscuitProtocol.Line.Heard
        val without = fleets.filter { it.id != "fleet-airtag" }
        assertEquals(setOf("fleet-apple-findmy"), DeviceStore().ingest(BleAdParser.decoded(heard.observation), without, 30).fleetIds)
        // Tracker warnings skip Apple Device. A home-made tag with no type must not land there.
        assertTrue("fleet-apple-device" !in ids(maker("004C", "121900$key")))
        assertTrue(OwnerClaim.AWAY in OwnerStatus.claims(hear(maker("004C", "121900$key"))))
    }

    @Test
    fun newAndWiderSignatures() {
        assertEquals(setOf("fleet-fabtronics"), ids(maker("0447", "010203")))
        assertEquals(setOf("fleet-fabtronics"), ids("1107023064740116" + "3fa0294eb79801000045"))
        assertEquals(setOf("fleet-holman"), ids(maker("0374", "010203")))
        assertEquals(setOf("fleet-goodwe"), ids("07ff474f4f445745"))
        assertEquals(setOf("fleet-dyson"), ids(maker("0A12", "010203")))
        assertEquals(setOf("fleet-haier"), ids(maker("0929", "010203")))
        assertEquals(setOf("fleet-shokz"), ids(maker("0CAC", "010203")))
        assertEquals(setOf("fleet-byd"), ids("02010611069ecadc240ee5a9e04f54554120445942"))
        assertEquals(setOf("fleet-android-tv"), ids("1107fc9dd0b3cb84e0840642f3f7e1e0bfcb"))
        assertEquals(setOf("fleet-amazon"), ids("0201060616" + "00fe112233"))
        assertEquals(setOf("fleet-jbl"), ids("0303dffd"))
        // One stray byte after the last part.
        assertEquals(setOf("fleet-ecoflow"), ids("07ffb5b51352463411"))
        assertEquals(setOf("fleet-aiper"), ids("020106", "Aiper S1"))
        assertEquals(setOf("fleet-dometic"), ids("020106", "CFX3 55"))
        assertEquals(setOf("fleet-obd"), ids("020106", "OBDII"))
        assertEquals(setOf("fleet-minn-kota"), ids("020106", "Minn Kota 1"))
        assertTrue(ids("020106", "AD_101_MODEL").size == 1)
    }

    @Test
    fun anInstalledCopyGetsTheNewRowsOnce() {
        val stock = fleets.associateBy { it.id }
        val old = fleets.filter { it.id !in ADDED_BY_FORK }
        val next = forkMigrate(old, stock)
        assertEquals(fleets.map { it.id }.toSet(), next.map { it.id }.toSet())
        assertEquals(next, forkMigrate(next, stock))
        ADDED_BY_FORK.forEach { assertTrue(it, it in stock) }
    }
}
