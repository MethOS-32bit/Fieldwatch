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
}
