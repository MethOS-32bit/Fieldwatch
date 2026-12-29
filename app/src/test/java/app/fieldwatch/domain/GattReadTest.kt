package app.fieldwatch.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GattReadTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun value(code: Int, bytes: ByteArray) = GattRead.field(code, bytes)?.value

    @Test
    fun textIsCleaned() {
        assertEquals(GattField("gatt.maker", "Acme"), GattRead.field(0x2A29, "Acme\u0000junk".toByteArray()))
        assertEquals("ab", value(0x2A24, "a\u202E\nb ".toByteArray()))
        assertNull(value(0x2A24, bytes()))
        assertNull(value(0x2A24, bytes(0, 0)))
        assertEquals(80, value(0x2A00, ByteArray(300) { 'x'.code.toByte() })!!.length)
    }

    @Test
    fun numbersOutOfRangeAreLeftOut() {
        assertEquals("87%", value(0x2A19, bytes(87)))
        assertNull(value(0x2A19, bytes(255)))
        assertNull(value(0x2A19, bytes()))
        assertNull(value(0x2A01, bytes(0, 0)))
        assertNull(value(0x2A01, bytes(1)))
        assertEquals("USB 0x046D · 0xB02A", value(0x2A50, bytes(2, 0x6D, 0x04, 0x2A, 0xB0, 1, 0)))
        assertNull(value(0x2A50, bytes(2, 0x6D)))
        assertNull(value(0x2A50, bytes(9, 0, 0, 0, 0, 0, 0)))
    }

    @Test
    fun everyReadableValueHasADecoderAndTheSerialNumberIsNotRead() {
        val sample = mapOf(0x2A19 to bytes(5), 0x2A01 to bytes(0x40, 0), 0x2A50 to bytes(1, 0x4C, 0, 1, 0, 1, 0))
        GattRead.READABLE.forEach { code ->
            assertTrue("$code", GattRead.field(code, sample[code] ?: "x".toByteArray()) != null)
        }
        assertTrue(0x2A25 !in GattRead.READABLE)
        assertNull(GattRead.field(0x2A25, "1234".toByteArray()))
    }

    @Test
    fun services() {
        assertNull(GattRead.service("00001800-0000-1000-8000-00805f9b34fb"))
        assertTrue(GattRead.service("0000180f-0000-1000-8000-00805f9b34fb")!!.contains("180F"))
        val own = "4FAFC201-1FB5-459E-8FCC-C5C9C331914B"
        assertEquals(own, GattRead.service(own.lowercase()))
        assertNull(GattRead.code(own))
    }

    @Test
    fun aReadShowsOnlyOnItsOwnPage() {
        val state = GattState("AA:BB:CC:00:11:22", GattPhase.READING)
        assertEquals(state, state.of("aa:bb:cc:00:11:22"))
        assertEquals(GattPhase.IDLE, state.of("AA:BB:CC:00:11:23").phase)
        GattPhase.entries.forEach { assertTrue(LanguageText.text(it.textKey) != it.textKey) }
    }
}
