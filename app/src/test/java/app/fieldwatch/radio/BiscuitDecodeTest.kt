package app.fieldwatch.radio

import app.fieldwatch.data.DeviceStore
import app.fieldwatch.domain.BiscuitProtocol
import app.fieldwatch.domain.DefaultCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** From a line off the Biscuit to the labeled row Live shows. */
class BiscuitDecodeTest {
    private fun heard(text: String) = BleAdParser.decoded(
        (BiscuitProtocol.parse(text, System.currentTimeMillis()) as BiscuitProtocol.Line.Heard).observation,
    )

    @Test
    fun manufacturerPayloadIsRead() {
        val tag = heard("DATA:BT:,C1:22:33:44:55:66,-50,BLE,4C0012190011223344")
        assertEquals(0x004C, tag.manufacturerId)
        assertEquals("12190011223344", tag.manufacturerDataHex)
        assertEquals(0x004C, tag.facts.mfgRecords.single().companyId)
    }

    @Test
    fun aWholeAdvertisementIsReadToo() {
        val tag = heard("DATA:BT:,C1:22:33:44:55:66,-50,BLE,02010605FFC8091122")
        assertEquals(0x09C8, tag.manufacturerId)
        assertEquals(6, tag.facts.advFlags)
    }

    @Test
    fun aCatalogSignatureMatchesABiscuitRecord() {
        val fleets = DefaultCatalog.fleets()
        val store = DeviceStore()
        val row = store.ingest(heard("DATA:BT:,C1:22:33:44:55:66,-50,BLE,C8091122"), fleets, 30)
        assertEquals(-50, row.rssi)
        assertTrue("XUNTONG battery", row.fleetIds.isNotEmpty())
    }

    @Test
    fun theDetailedScanNamesAppleSamsungAndFlipperRadios() {
        val fleets = DefaultCatalog.fleets()
        fun ids(tail: String) =
            DeviceStore().ingest(heard("DATA:BT:$tail"), fleets, 30).fleetIds
        // Same layout as a Biscuit Ultra sends. Addresses and changing bytes are made up.
        assertTrue("fleet-apple-device" in ids(",4D:00:00:00:00:01,-69,BLE,02011A0AFF4C0010051098112233020A00"))
        assertTrue("fleet-apple-device" in ids(",4E:00:00:00:00:02,-95,BLE,02011A020A110BFF4C001006111122334455"))
        assertTrue("fleet-apple-findmy" in ids(",DF:00:00:00:00:03,-73,BLE,07FF4C0012020001"))
        assertTrue("fleet-flipper" in ids("Bob,80:E1:26:00:00:04,-79,BLE,02010603038030"))
        val quick = heard("DATA:BT:,0C:00:00:00:00:05,-79,BLE,0616F3FE4A1723")
        assertEquals(null, quick.manufacturerId)
        assertEquals(1, quick.facts.serviceData.size)
    }

    @Test
    fun aNestWifiProIsNamedByItsSetupName() {
        val fleets = DefaultCatalog.fleets()
        fun ids(tail: String) = DeviceStore().ingest(heard("DATA:BT:$tail"), fleets, 30).fleetIds
        assertEquals(setOf("fleet-google-wifi"), ids("setup1234.ynk,5C:00:00:00:00:01,-50,BLE,020102050356FEAAFE"))
        assertEquals(setOf("fleet-google-wifi"), ids("setup1234.ynk,5C:00:00:00:00:01,-50,BLE"))
        assertTrue(ids("setup1234,5C:00:00:00:00:02,-50,BLE").isEmpty())
        assertTrue(ids("setup1234.abc,5C:00:00:00:00:03,-50,BLE").isEmpty())
    }

    @Test
    fun anUnlabeledRadioIsTitledByItsPayload() {
        val fleets = DefaultCatalog.fleets()
        val store = DeviceStore()
        fun title(tail: String) = store.ingest(heard("DATA:BT:$tail"), fleets, 30).let {
            assertTrue(it.fleetIds.isEmpty())
            it.listTitle()
        }
        assertEquals("Samsung device", title(",5B:00:00:00:00:01,-79,BLE,02010209FF7500021811223344"))
        // The combined scan has no payload. The title stays.
        assertEquals("Samsung device", title(",5B:00:00:00:00:01,-79,BLE"))
        assertEquals("Android or Google device", title(",4C:00:00:00:00:02,-79,BLE,0616F3FE4A1723"))
        assertEquals("unnamed LE", title(",4C:00:00:00:00:03,-79,BLE,020106"))
    }

    @Test
    fun onlyAStrongFlockMethodLabelsTheRadio() {
        val fleets = DefaultCatalog.fleets()
        val store = DeviceStore()
        val weak = store.ingest(heard("DATA:FLOCK:02:22:33:44:55:66,,-60,,SOUI,WIFI"), fleets, 30)
        assertTrue(weak.fleetIds.isEmpty())
        val strong = store.ingest(heard("DATA:FLOCK:02:22:33:44:55:66,,-60,,WPROBE,WIFI"), fleets, 30)
        assertEquals(setOf("fleet-flock-cameras"), strong.fleetIds)
        // An ordinary record and a refresh keep it.
        val later = store.ingest(heard("DATA:AP:x,02:22:33:44:55:66,6,-61,[OPEN]"), fleets, 30)
        assertTrue("fleet-flock-cameras" in later.fleetIds)
        store.refresh(fleets, 30)
        assertTrue("fleet-flock-cameras" in store.devices.value.single().fleetIds)
    }

    @Test
    fun aFlockSignatureTurnedOffStaysOff() {
        val fleets = DefaultCatalog.fleets().map { it.copy(enabled = it.id != "fleet-flock-cameras") }
        val row = DeviceStore().ingest(heard("DATA:FLOCK:02:22:33:44:55:66,,-60,,WPROBE,WIFI"), fleets, 30)
        assertTrue(row.fleetIds.isEmpty())
    }
}
