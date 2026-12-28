package app.fieldwatch.domain

import java.time.OffsetDateTime
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiscuitProtocolTest {
    private fun line(text: String) = BiscuitProtocol.parse(text, 1_000L)
    private fun heard(text: String) = (line(text) as BiscuitProtocol.Line.Heard).observation

    @Test
    fun wifiRecordKeepsEveryField() {
        val ap = heard("DATA:AP:Cafe,aa:bb:cc:00:11:22,149,-43,[WPA2_WPA3_PSK]")
        assertEquals(RadioKind.WIFI, ap.kind)
        assertEquals("Cafe", ap.name)
        assertEquals("AA:BB:CC:00:11:22", ap.mac)
        assertEquals(-43, ap.rssi)
        assertEquals(149, ap.channel)
        assertEquals(5745, ap.frequencyMhz)
        assertEquals("[WPA2_WPA3_PSK]", ap.facts.security)
        assertTrue(ap.fresh)
    }

    @Test
    fun wifiNameMayBeEmptyOrHoldCommas() {
        assertTrue(heard("DATA:AP:,AA:BB:CC:00:11:22,6,-70,[OPEN]").hiddenSsid)
        val ap = heard("DATA:AP:a,b,c,AA:BB:CC:00:11:22,6,-70,[OPEN]")
        assertEquals("a,b,c", ap.name)
        assertEquals(2437, ap.frequencyMhz)
    }

    @Test
    fun recordsFromPairedNodesCount() {
        val ap = heard("DATA:NODEAP:Cafe,AA:BB:CC:00:11:22,1,-60,[WPA2_PSK],11:22:33:44:55:66")
        assertEquals("AA:BB:CC:00:11:22", ap.mac)
        val bt = heard("DATA:NODEBT:Tag,AA:BB:CC:00:11:23,-61,BLE,11:22:33:44:55:66,SF=02")
        assertEquals("AA:BB:CC:00:11:23", bt.mac)
        assertEquals("", bt.rawHex)
    }

    @Test
    fun bluetoothRecordWithAndWithoutPayload() {
        val plain = heard("DATA:BT:My, Tag,AA:BB:CC:00:11:23,-58,BLE")
        assertEquals("My, Tag", plain.name)
        assertEquals("", plain.rawHex)
        assertEquals("", heard("DATA:BT:,AA:BB:CC:00:11:23,-58,BLE,,SF=0a").rawHex)
        assertEquals("", heard("DATA:BT:,AA:BB:CC:00:11:23,-58,BLE,SF=0A").rawHex)
        assertEquals("05FF4C001219", heard("DATA:BT:,AA:BB:CC:00:11:23,-58,BLE,4c001219").rawHex)
        assertEquals("Public", heard("DATA:BT:Car,AA:BB:CC:00:11:23,-58,Classic").facts.addressType)
    }

    @Test
    fun aWholeAdvertisementIsNotWrappedAgain() {
        val whole = byteArrayOf(2, 1, 6, 3, -1, 0x4C, 0)
        assertArrayEquals(whole, BiscuitProtocol.advertisement(whole))
        assertNull(BiscuitProtocol.advertisement(byteArrayOf(1)))
        fun kept(hex: String) = assertEquals(hex, heard("DATA:BT:,AA:BB:CC:00:11:23,-58,BLE,$hex").rawHex)
        kept("0616F3FE4A1723")
        kept("07FF4C0012020001")
        // Zeros at the end, and a last part cut short.
        kept("0616F3FE4A17230000")
        kept("02011A0AFF4C0010")
    }

    @Test
    fun turns() {
        BiscuitListen.entries.forEach { choice ->
            listOf(true, false).forEach { details ->
                val turns = choice.turns(details)
                assertTrue(turns.isNotEmpty())
                if (!details) assertTrue(turns.none { it.command == BiscuitListen.DETAILS })
                if (turns.size > 1) assertTrue(turns.all { it.ms > 0 })
            }
        }
        assertEquals(listOf("CMD:wardriveall:", "CMD:sniffbt:type=all"), BiscuitListen.ALL.turns(true).map { it.command })
        assertEquals(listOf("CMD:wardriveall:", "CMD:scansta:"), BiscuitListen.CLIENTS.turns(true).map { it.command })
        assertEquals("CMD:btwardrive:", BiscuitListen.BLUETOOTH.turns(false).single().command)
        assertEquals(BiscuitProtocol.Line.Started, line("RSP:sniffbt:OK"))
        assertEquals(BiscuitProtocol.Line.Refused("UNKNOWN"), line("RSP:sniffbt:UNKNOWN"))
    }

    @Test
    fun badRecordsAreDropped() {
        listOf(
            "DATA:AP:Cafe,AA:BB:CC:00:11,6,-70,[OPEN]",
            "DATA:AP:Cafe,AA:BB:CC:00:11:22,x,-70,[OPEN]",
            "DATA:AP:Cafe,AA:BB:CC:00:11:22,6,,[OPEN]",
            "DATA:AP:Cafe,AA:BB:CC:00:11:22,6,0,[OPEN]",
            "DATA:AP:",
            "DATA:BT:Tag,AA:BB:CC:00:11:22",
            "DATA:BT:Tag,AA:BB:CC:00:11:22,strong,BLE",
            "DATA:FLOCK:whatever",
        ).forEach { assertEquals(it, BiscuitProtocol.Line.Other, line(it)) }
    }

    @Test
    fun controlLines() {
        assertEquals(BiscuitProtocol.Line.TimeRequest, line("TIME:REQUEST:"))
        assertEquals(BiscuitProtocol.Line.Started, line("RSP:wardriveall:OK"))
        assertEquals(BiscuitProtocol.Line.Started, line("STATUS:2:Scan started: wardriveall"))
        assertEquals(BiscuitProtocol.Line.Ready, line("STATUS:1:Ready"))
        assertEquals(BiscuitProtocol.Line.Refused("BUSY"), line("RSP:wardriveall:BUSY"))
        assertEquals(BiscuitProtocol.Line.Other, line("RSP:stopscan:OK"))
    }

    @Test
    fun eachChoiceHasItsOwnCommandAndReply() {
        assertEquals(
            listOf("CMD:wardriveall:", "CMD:wardrive:", "CMD:wardrive5g:", "CMD:btwardrive:", "CMD:scansta:"),
            BiscuitListen.entries.map { it.command },
        )
        BiscuitListen.entries.forEach {
            val reply = it.command.replace("CMD", "RSP")
            assertEquals(BiscuitProtocol.Line.Started, line(reply + "OK"))
            assertEquals(BiscuitProtocol.Line.Refused("UNKNOWN"), line(reply + "UNKNOWN"))
        }
    }

    @Test
    fun flockRecords() {
        val probe = heard("DATA:FLOCK:11:22:33:44:55:66,,-60,,WPROBE,WIFI")
        assertEquals(RadioKind.WIFI, probe.kind)
        assertEquals("", probe.name)
        assertEquals(-60, probe.rssi)
        assertEquals("WPROBE", probe.facts.biscuitFlock)
        val named = heard("DATA:FLOCK:11:22:33:44:55:66,FS Ext Battery,-71,,NAME")
        assertEquals(RadioKind.BLE, named.kind)
        assertEquals("FS Ext Battery", named.name)
        assertEquals(RadioKind.WIFI, heard("DATA:FLOCK:B4:1E:52:AA:BB:CC,x,-58,9876543210,OUI,WIFI").kind)
        // The signal of a frame sent to this radio is not this radio's signal.
        assertTrue(!Rssi.measured(heard("DATA:FLOCK:11:22:33:44:55:66,,-60,,WADDR1,WIFI").rssi))
    }

    @Test
    fun aFlockRecordWithoutAClearRadioIsDropped() {
        listOf(
            "DATA:FLOCK:B4:1E:52:AA:BB:CC,Penguin-9876543210,-58,9876543210,OUI",
            "DATA:FLOCK:B4:1E:52:AA:BB:CC,,-58,,WPROBE,UNKNOWN",
            "DATA:FLOCK:B4:1E:52:AA:BB:CC,,-58,,WPROBE,BLE",
            "DATA:FLOCK:B4:1E:52:AA:BB:CC,,loud,,WPROBE,WIFI",
        ).forEach { assertEquals(it, BiscuitProtocol.Line.Other, line(it)) }
    }

    @Test
    fun aWeakFlockHintDoesNotReplaceAStrongOne() {
        assertEquals("WPROBE", BiscuitFlock.merge("WPROBE", "SOUI"))
        assertEquals("WPROBE", BiscuitFlock.merge("SOUI", "WPROBE"))
        assertEquals("MFR", BiscuitFlock.merge("MFR", null))
    }

    @Test
    fun rateCountsOneMinute() {
        val rate = BiscuitRate()
        rate.hear(0L, "a")
        rate.hear(30_000L, "a")
        rate.hear(40_000L, "b")
        assertEquals(3 to 2, rate.lastMinute(59_999L))
        assertEquals(2 to 2, rate.lastMinute(60_000L))
        assertEquals(0 to 0, rate.lastMinute(200_000L))
    }

    @Test
    fun timeSyncHasAnOffset() {
        assertEquals(
            "TIME:SYNC:2026-05-01T14:30:00-04:00:",
            BiscuitProtocol.timeSync(OffsetDateTime.parse("2026-05-01T14:30:00.123-04:00")),
        )
        assertEquals(
            "TIME:SYNC:2026-05-01T14:30:00+00:00:",
            BiscuitProtocol.timeSync(OffsetDateTime.parse("2026-05-01T14:30:00Z")),
        )
    }

    @Test
    fun linesSurviveAnySplit() {
        val bytes = "DATA:AP:Café,x\r\nSTATUS:1:Ready\n\npart".toByteArray()
        for (size in 1..bytes.size) {
            val lines = BiscuitLines()
            val out = bytes.toList().chunked(size).flatMap { lines.feed(it.toByteArray()) }
            assertEquals(listOf("DATA:AP:Café,x", "STATUS:1:Ready"), out)
        }
    }

    @Test
    fun anOversizedLineIsDroppedWhole() {
        val lines = BiscuitLines(maxBytes = 8)
        assertEquals(emptyList<String>(), lines.feed("0123456789DATA".toByteArray()))
        assertEquals(listOf("ok"), lines.feed("tail\nok\n".toByteArray()))
    }

    @Test
    fun sourceNeedsTheSwitchAndAnAddress() {
        assertNull(AppSettings().biscuitSource())
        assertNull(AppSettings(biscuitOn = true).biscuitSource())
        assertNull(AppSettings(biscuitAddress = "AA:BB:CC:00:11:22").biscuitSource())
        val on = AppSettings(biscuitOn = true, biscuitAddress = "AA:BB:CC:00:11:22")
        assertEquals("AA:BB:CC:00:11:22", on.biscuitSource())
    }
}
