package app.fieldwatch.domain

import app.fieldwatch.data.DeviceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DistanceGuessTest {
    private val now = System.currentTimeMillis()

    private fun heard(kind: RadioKind, vararg rssi: Int, mhz: Int = 0, facts: RadioFacts = RadioFacts.Empty): Sighting {
        val store = DeviceStore()
        return rssi.mapIndexed { i, level ->
            store.ingest(
                Observation(
                    kind = kind, mac = "00:11:22:33:44:55", name = "", rssi = level, channel = 0,
                    frequencyMhz = mhz, hiddenSsid = false, serviceUuids = emptyList(), manufacturerId = null,
                    manufacturerDataHex = "", rawHex = "", extras = "", at = now + i * 1_000L, facts = facts,
                ),
                emptyList(), 30,
            )
        }.last()
    }

    private fun guess(device: Sighting, where: Surroundings = Surroundings.OPEN) = DistanceGuess.of(device, where)!!

    @Test
    fun theFormulaInOpenSpace() {
        // 20 dB weaker is ten times as far when the exponent is 2.
        assertEquals(1.0, guess(heard(RadioKind.BLE, -59)).meters, 0.001)
        assertEquals(10.0, guess(heard(RadioKind.BLE, -79)).meters, 0.001)
        assertEquals("≈10 m", guess(heard(RadioKind.BLE, -79)).short())
    }

    @Test
    fun clutterMakesTheSameSignalNearer() {
        val device = heard(RadioKind.BLE, -85)
        val meters = Surroundings.entries.map { guess(device, it).meters }
        assertEquals(meters.sortedDescending(), meters)
    }

    @Test
    fun anIBeaconUsesItsOwnFigure() {
        val body = "0215" + "00".repeat(20) + "C5" // -59
        val strong = "0215" + "00".repeat(20) + "BB" // -69
        fun beacon(hex: String) = guess(heard(RadioKind.BLE, -79, facts = RadioFacts(mfgRecords = listOf(MfgRecord(0x004C, hex)))))
        assertEquals(DistanceGuess.Basis.BEACON, beacon(body).basis)
        assertEquals(10.0, beacon(body).meters, 0.001)
        assertTrue(beacon(strong).meters < 4.0)
        // Zero is not a strength at 1 m.
        assertEquals(DistanceGuess.Basis.TYPICAL, beacon("0215" + "00".repeat(21)).basis)
    }

    @Test
    fun claimedPowerMovesTheGuessAndNarrowsIt() {
        val plain = guess(heard(RadioKind.BLE, -79))
        val claimed = guess(heard(RadioKind.BLE, -79, facts = RadioFacts(txPowerDbm = -20)))
        assertEquals(DistanceGuess.Basis.CLAIMED, claimed.basis)
        assertEquals(1.0, claimed.meters, 0.001)
        assertTrue(claimed.high / claimed.low < plain.high / plain.low)
    }

    @Test
    fun fiveGigahertzFadesSooner() {
        val low = guess(heard(RadioKind.WIFI, -70, mhz = 2437))
        val high = guess(heard(RadioKind.WIFI, -70, mhz = 5745))
        assertTrue(high.meters < low.meters)
        assertEquals(low.meters, guess(heard(RadioKind.WIFI, -70)).meters, 0.001)
    }

    @Test
    fun oneOddReadingDoesNotMoveIt() {
        assertEquals(10.0, guess(heard(RadioKind.BLE, -79, -79, -40)).meters, 0.001)
    }

    @Test
    fun noSignalNoDistance() {
        assertNull(DistanceGuess.of(heard(RadioKind.BLE, 127), Surroundings.OPEN))
        assertNull(DistanceGuess.of(heard(RadioKind.BLE, -60).copy(gone = true), Surroundings.OPEN))
    }

    @Test
    fun closestSkipsRadiosWithoutASignal() {
        val near = heard(RadioKind.BLE, -59)
        val far = heard(RadioKind.BLE, -79)
        val unread = heard(RadioKind.BLE, 127)
        fun closest(vararg radios: Sighting) = DistanceGuess.closest(radios.toList(), Surroundings.OPEN)
        assertEquals(1.0, closest(far, near, unread)!!.meters, 0.001)
        assertEquals(10.0, closest(near.copy(gone = true), far)!!.meters, 0.001)
        assertNull(closest(unread))
        assertNull(closest())
    }

    @Test
    fun wording() {
        assertEquals("<1 m", DistanceGuess.text(0.4))
        assertEquals("42 m", DistanceGuess.text(42.4))
        assertEquals("130 m", DistanceGuess.text(127.0))
        assertEquals(">1 km", DistanceGuess.text(1_500.0))
    }
}
