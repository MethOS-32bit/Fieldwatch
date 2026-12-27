package app.fieldwatch.domain

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

/** How fast a signal fades with distance. 2 is empty space. Walls and people raise it. */
@Serializable
enum class Surroundings(val exponent: Double) {
    OPEN(2.0),
    STREET(2.7),
    INDOORS(3.3);

    fun label(): String = when (this) {
        OPEN -> LanguageText.text("distance.open")
        STREET -> LanguageText.text("distance.street")
        INDOORS -> LanguageText.text("distance.indoors")
    }
}

/**
 * Meters from signal strength, by the log-distance path loss formula:
 * d = 10 ^ ((strength at 1 m - strength here) / (10 * exponent)).
 *
 * Only a guess. A wall, a pocket, or a stronger transmitter moves it as much as
 * walking does, so it always comes with a range.
 */
data class DistanceGuess(val meters: Double, val low: Double, val high: Double, val basis: Basis) {
    /** Where the strength at 1 m came from, best first. */
    enum class Basis { BEACON, CLAIMED, TYPICAL }

    /** For a list row. */
    fun short(): String = when {
        meters < 1.0 -> "<1 m"
        meters > FAR_M -> ">1 km"
        else -> "≈" + text(meters)
    }

    fun full(): String = LanguageText.text(
        "distance.range",
        mapOf("n" to short(), "low" to text(low), "high" to text(high)),
    )

    fun basisLine(): String = LanguageText.text(
        when (basis) {
            Basis.BEACON -> "distance.basis.beacon"
            Basis.CLAIMED -> "distance.basis.claimed"
            Basis.TYPICAL -> "distance.basis.typical"
        },
    )

    companion object {
        /** Null when nothing measured the signal, or the radio is no longer heard. */
        fun of(device: Sighting, surroundings: Surroundings): DistanceGuess? {
            if (device.gone) return null
            val rssi = steady(device) ?: return null
            val (atOneMeter, basis) = reference(device)
            val fade = 10.0 * surroundings.exponent
            val meters = 10.0.pow((atOneMeter - rssi) / fade)
            // A stated strength leaves fading as the error. An assumed one adds the unknown transmitter.
            val spread = 10.0.pow((if (basis == Basis.TYPICAL) 10.0 else 6.0) / fade)
            return DistanceGuess(meters, meters / spread, meters * spread, basis)
        }

        /** The nearest of [devices]. Radios no longer heard, or never measured, do not count. */
        fun closest(devices: List<Sighting>, surroundings: Surroundings): DistanceGuess? =
            devices.mapNotNull { of(it, surroundings) }.minByOrNull { it.meters }

        /** The middle of the last few seconds, so one odd reading does not move it. */
        private fun steady(device: Sighting): Double? {
            val recent = device.rssiHistory
                .filter { it.at >= device.lastSeen - STEADY_MS && Rssi.measured(it.rssi) }
                .map { it.rssi }
                .sorted()
            if (recent.isEmpty()) return device.rssi.takeIf(Rssi::measured)?.toDouble()
            val middle = recent.size / 2
            return if (recent.size % 2 == 1) recent[middle].toDouble() else (recent[middle - 1] + recent[middle]) / 2.0
        }

        private fun reference(device: Sighting): Pair<Double, Basis> {
            if (device.kind == RadioKind.WIFI) {
                // About 20 dBm sent, less free-space loss over 1 m, less what a small antenna gives up.
                val mhz = if (device.frequencyMhz > 0) device.frequencyMhz else 2437
                // Phones and small devices send about 5 dB less than an access point.
                val sent = if (device.isWifiClient) 15.0 else 20.0
                return (sent - (20.0 * log10(mhz.toDouble()) - 27.55) - 12.0) to Basis.TYPICAL
            }
            beaconPower(device)?.let { return it.toDouble() to Basis.BEACON }
            // 0 dBm sent is about -59 dBm at 1 m, the usual beacon figure.
            device.facts.txPowerDbm?.takeIf { it in -40..20 }?.let { return (it - 59.0) to Basis.CLAIMED }
            return -59.0 to Basis.TYPICAL
        }

        /** The last byte of an iBeacon: strength measured at 1 m by its maker. */
        private fun beaconPower(device: Sighting): Int? {
            val hex = device.facts.mfgRecords
                .firstOrNull { it.companyId == 0x004C && it.dataHex.startsWith("0215") && it.dataHex.length >= 46 }
                ?.dataHex ?: return null
            return hex.substring(44, 46).toIntOrNull(16)?.toByte()?.toInt()?.takeIf { it in -100..-20 }
        }

        /** Whole meters, then tens. More would claim an accuracy this does not have. */
        internal fun text(meters: Double): String = when {
            meters < 1.0 -> "<1 m"
            meters < 100.0 -> "${meters.roundToInt()} m"
            meters <= FAR_M -> "${(meters / 10.0).roundToInt() * 10} m"
            else -> ">1 km"
        }

        private const val FAR_M = 1_000.0
        private const val STEADY_MS = 10_000L
    }
}
