package app.fieldwatch.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiClientsTest {
    private val ap = "A4:00:00:00:00:01"
    private val phone = "02:AA:BB:00:00:02"

    private fun frame(from: String, to: String, tail: String = "149,-34") =
        BiscuitProtocol.parse("DATA:STA:${from.lowercase()},${to.lowercase()},$tail", 1_000L) as BiscuitProtocol.Line.Station

    private fun beacon(mac: String, name: String) =
        (BiscuitProtocol.parse("DATA:AP:$name,$mac,149,-60,[WPA2_PSK]", 2_000L) as BiscuitProtocol.Line.Heard).observation

    private fun row(record: Observation) = LogRadio(
        record.kind, record.mac, record.name, null, null, "", emptyList(), emptyList(), false,
        record.hiddenSsid, record.rssi, 1L, 1L, 1,
    ).toSighting().copy(facts = record.facts)

    @Test
    fun aClientCarriesItsOwnSignalAndItsNetwork() {
        val clients = WifiClients()
        clients.network(beacon(ap, "Cafe"))
        val heard = clients.client(frame(phone, ap))!!
        assertEquals(phone, heard.mac)
        assertEquals(-34, heard.rssi)
        assertEquals(5745, heard.frequencyMhz)
        assertFalse(heard.hiddenSsid)
        assertEquals(WifiClient(ap, "Cafe"), heard.facts.wifiClient)
        val row = row(heard)
        assertTrue(row.isWifiClient)
        assertEquals("Client of Cafe", row.listTitle())
        assertEquals("STA", row.radioKindTag())
        assertEquals("Cafe A4:00:00:**:**:**", heard.facts.wifiClient!!.line(true))
    }

    @Test
    fun anAccessPointIsNeverAClient() {
        val clients = WifiClients()
        clients.network(beacon(ap, "Cafe"))
        assertNull(clients.client(frame(ap, phone)))
        // Only an access point sends multicast to others, so the frame gives it away.
        val quiet = "06:AA:BB:00:00:03"
        assertNull(clients.client(frame(quiet, "01:00:5E:00:00:07")))
        assertNull(clients.client(frame(quiet, phone)))
        assertNull(clients.client(frame("0A:AA:BB:00:00:04", "33:33:FF:00:00:01")))
    }

    @Test
    fun aBroadcastSettlesNothing() {
        val clients = WifiClients()
        assertNull(clients.client(frame(phone, "FF:FF:FF:FF:FF:FF")))
        assertNotNull(clients.client(frame(phone, ap)))
    }

    @Test
    fun aRowThatTurnsOutToBeAnAccessPointIsCorrected() {
        val clients = WifiClients()
        val wrong = clients.client(frame(ap, phone))!!
        val beacon = beacon(ap, "Cafe")
        assertTrue(clients.network(beacon))
        assertFalse(clients.network(beacon))
        val fixed = wrong.facts.merge(beacon.facts)
        assertNull(fixed.wifiClient)
        assertNull(fixed.merge(wrong.facts).wifiClient)
    }

    @Test
    fun aLaterFrameKeepsAKnownNameAndFollowsANewNetwork() {
        val known = WifiClient(ap, "Cafe")
        assertEquals(known, WifiClient.merge(known, WifiClient(ap)))
        assertEquals(known, WifiClient.merge(known, null))
        assertEquals(WifiClient(phone), WifiClient.merge(known, WifiClient(phone)))
    }

    @Test
    fun brokenRecordsAreDropped() {
        listOf("", "x,$ap,6,-50", "$phone,$ap,0,-50", "$phone,$ap,6,", "$phone,$ap,6,0", "$phone,$ap,6").forEach {
            assertEquals(BiscuitProtocol.Line.Other, BiscuitProtocol.parse("DATA:STA:$it", 1L))
        }
    }

    @Test
    fun byClassKeepsClientsApartFromNetworks() {
        val clients = WifiClients()
        val device = row(clients.client(frame(phone, ap))!!)
        val network = row(beacon(ap, "Cafe"))
        val slices = ClassOutline.of(listOf(device, network), emptyMap())
        val group = slices.single { it.label() == "Unmatched Wi-Fi clients" }
        assertEquals(listOf(device), group.radios)
        assertEquals(listOf(network), slices.single { it.label() == "Unmatched Wi-Fi" }.radios)
        assertEquals(setOf(group.id), ClassOutline.reveal(device, emptyMap()).classIds)
    }

    @Test
    fun logsKeepTheMark() {
        val csv = "timestamp,kind,mac,name,rssi,flags\n1,WIFI,$phone,,-40,RAND CLIENT\n1,WIFI,$ap,Cafe,-40,\n"
        val rows = LogReplay.parse(csv)
        assertEquals(listOf(true, false), rows.map { it.wifiClient })
        assertTrue(rows[0].toSighting().isWifiClient)
        val json = """{"ts":1,"kind":"WIFI","mac":"$phone","client":true}"""
        assertTrue(LogReplay.parse(json).single().wifiClient)
    }

    @Test
    fun aSitKeepsTheMark() {
        val device = row(WifiClients().client(frame(phone, ap))!!)
        assertTrue(LogReplay.parse(SitExport.jsonl(listOf(device), LogExportRadios.BOTH, emptyMap(), emptyMap(), emptySet())).single().wifiClient)
    }
}
