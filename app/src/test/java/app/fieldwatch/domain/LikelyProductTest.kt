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
    fun paddingDoesNotHideWhatFollows() {
        val pool = maker("0447", "0102")
        assertEquals(setOf("fleet-fabtronics"), ids("0201060000000000${pool}0000"))
        assertEquals(setOf("fleet-fabtronics", "fleet-jbl"), ids("0303dffd0000000000$pool"))
        assertEquals("BATT", hear("0201060509424154540000$pool").name)
        // Zeros in front, or inside one maker's data, are not padding.
        assertTrue(BiscuitProtocol.advertisement(byteArrayOf(0, 0, 3, 3, 0x2C, 0xFE.toByte()))!![1] == 0xFF.toByte())
        assertEquals(setOf("fleet-fabtronics"), ids("470400000102"))
    }

    @Test
    fun quickShareIsAPhoneAndNotEarbuds() {
        assertEquals(setOf("fleet-android-phone"), ids("0a162cfefc128e01420000"))
        assertEquals("Android phone or tablet", title("0a162cfefc128e01420000"))
        assertEquals(setOf("fleet-fast-pair"), ids("06162cfe00f1f2"))
    }

    @Test
    fun rowsAddedInOnePointEightPointOne() {
        fun named(name: String) = ids("020106", name)
        mapOf(
            "FMC230_0000000_LE" to "fleet-vehicle-tracker", "TFT_BLE_000000000000000" to "fleet-vehicle-tracker",
            "Battery Monitor" to "fleet-battery-monitor", "iTECH120X-00000" to "fleet-battery-monitor",
            "SPB20240000000000" to "fleet-battery-monitor", "SPB-20250000-000" to "fleet-battery-monitor",
            "AL12000BT000000000" to "fleet-battery-monitor", "LT00BX0000A0000E00000" to "fleet-battery-monitor",
            "LTACX0000A0000C00000" to "fleet-battery-monitor", "BT-TH-0000" to "fleet-renogy",
            "TBB_0" to "fleet-tbb-power", "Yuka-0000" to "fleet-mammotion", "BAT-BT-0" to "fleet-rain-bird",
            "SP105E" to "fleet-led-controller", "SpinTouch-0" to "fleet-spintouch", "OfficeJet 1" to "fleet-hp",
            "FineVu X" to "fleet-finevu", "8BitDo Pro" to "fleet-8bitdo", "OM8-000000" to "fleet-osmo",
            "Buds4 Pro" to "fleet-galaxy-buds", "HUAWEI WATCH 4" to "fleet-huawei-watch", "SRS-XB13" to "fleet-sony",
            "XRS-375C_1" to "fleet-gme-cb", "Zeekr X" to "fleet-zeekr", "SAIC_1" to "fleet-saic",
            "Leapmotor C10" to "fleet-leapmotor",
        ).forEach { (name, id) -> assertEquals(name, setOf(id), named(name)) }
        listOf("LTX100", "Earbuds4", "FMRadio", "Liverpool").forEach { assertEquals(it, emptySet<String>(), named(it)) }
        assertEquals(setOf("fleet-spotify"), ids("110724e67fa88ab71c8e7d423e7ecd501d3e"))
        assertEquals(setOf("fleet-setec"), ids("03030efe"))
        assertEquals(setOf("fleet-hp"), ids("0303f7fd"))
        assertEquals(setOf("fleet-battery-monitor"), ids(maker("05C9", "0102")))
        assertEquals(setOf("fleet-dometic"), ids(maker("0845", "0102")))
        assertEquals(setOf("fleet-fujifilm"), ids(maker("04D8", "0102")))
        assertEquals(setOf("fleet-nintendo"), ids(maker("0553", "0102")))
        assertEquals(setOf("fleet-segway-ninebot"), ids(maker("424E", "0102")))
        assertEquals("Epson device", title(maker("0040", "0102")))
        assertEquals("Canon device", title(maker("01A9", "0102")))
    }

    @Test
    fun anInstalledCopyGetsEachListOfNewRowsOnce() {
        val stock = fleets.associateBy { it.id }
        val (first, second) = ADDED_BY_FORK
        ADDED_BY_FORK.flatten().forEach { assertTrue(it, it in stock) }
        val before = fleets.filter { it.id !in first && it.id !in second }
        assertEquals(fleets.map { it.id }.toSet(), forkMigrate(before, stock, 0).map { it.id }.toSet())
        // Someone on 1.8.0 who deleted a 1.8.0 row does not get it back.
        val next = forkMigrate(before, stock, 1).map { it.id }.toSet()
        assertTrue(second.all { it in next } && first.none { it in next })
        assertEquals(before, forkMigrate(before, stock, 2))
    }
}
