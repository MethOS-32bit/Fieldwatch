package app.fieldwatch.radio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import app.fieldwatch.domain.GattField
import app.fieldwatch.domain.GattPhase
import app.fieldwatch.domain.GattRead
import app.fieldwatch.domain.GattState
import java.util.ArrayDeque
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Connects this phone to one device and reads its public details, only when the user asks.
 * It never writes and never pairs. A Biscuit link keeps running beside it.
 *
 * All state belongs to one handler thread. Android calls back on it too.
 */
@SuppressLint("MissingPermission")
class GattReader(private val context: Context) {
    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val thread = HandlerThread("fieldwatch-gatt").apply { start() }
    private val handler = Handler(thread.looper)

    private val _state = MutableStateFlow(GattState())
    val state: StateFlow<GattState> = _state.asStateFlow()

    private var scanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var heard = false
    private val queue = ArrayDeque<BluetoothGattCharacteristic>()

    fun read(mac: String) = post {
        close()
        _state.value = GattState(mac, GattPhase.SEARCHING)
        val found = manager.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (found == null) {
            finish(GattPhase.BLUETOOTH_OFF)
            return@post
        }
        heard = false
        scanner = found
        // Hearing it first tells Android whether the address is random, and that it is in range.
        // No address filter: Android takes one to mean a public address.
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        found.startScan(null, settings, search)
        later(SEARCH_MS) { finish(if (heard) GattPhase.REFUSED else GattPhase.UNHEARD) }
    }

    /** Leaving the page ends a read and forgets the last one. */
    fun stop() = post {
        close()
        _state.value = GattState()
    }

    private val search = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = post {
            val device = result.device ?: return@post
            if (scanner == null || !device.address.equals(_state.value.mac, ignoreCase = true)) return@post
            heard = true
            if (result.isConnectable) connect(device)
        }

        override fun onScanFailed(errorCode: Int) = post {
            if (scanner == null || errorCode == SCAN_FAILED_ALREADY_STARTED) return@post
            Log.w(TAG, "search failed $errorCode")
            finish(GattPhase.UNHEARD)
        }
    }

    private fun connect(device: BluetoothDevice) {
        close()
        phase(GattPhase.CONNECTING)
        gatt = device.connectGatt(
            context,
            false,
            callback,
            BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK,
            handler,
        )
        if (gatt == null) {
            finish(GattPhase.REFUSED)
            return
        }
        later(CONNECT_MS) { finish(GattPhase.REFUSED) }
        if (device.bondState == BluetoothDevice.BOND_NONE) watchPairing(device)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, newState: Int) = on(link) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                handler.removeCallbacksAndMessages(STEP)
                phase(GattPhase.READING)
                // A device that stops answering still shows what it said before.
                later(READ_MS) { end() }
                if (!link.discoverServices()) end()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (_state.value.phase == GattPhase.CONNECTING) finish(GattPhase.REFUSED) else end()
            }
        }

        override fun onServicesDiscovered(link: BluetoothGatt, status: Int) = on(link) {
            if (_state.value.phase != GattPhase.READING) return@on
            if (status != BluetoothGatt.GATT_SUCCESS) {
                end()
                return@on
            }
            val names = link.services.mapNotNull { GattRead.service(it.uuid.toString()) }.distinct()
            _state.update { it.copy(services = names) }
            val open = link.services.flatMap { it.characteristics }
                .filter { it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0 }
                .groupBy { GattRead.code(it.uuid.toString()) }
            queue.clear()
            GattRead.READABLE.forEach { code -> open[code]?.firstOrNull()?.let(queue::add) }
            next(link)
        }

        // The form with three arguments runs on every supported Android.
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            link: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            val value = characteristic.value?.copyOf()
            on(link) {
                val code = GattRead.code(characteristic.uuid.toString())
                val field = if (status == BluetoothGatt.GATT_SUCCESS && value != null && code != null) {
                    GattRead.field(code, value)
                } else {
                    null
                }
                if (field != null) add(field)
                next(link)
            }
        }
    }

    /** Android allows one read at a time. */
    @Suppress("DEPRECATION")
    private fun next(link: BluetoothGatt) {
        while (true) {
            val target = queue.pollFirst()
            if (target == null) {
                finish(GattPhase.DONE)
                return
            }
            if (link.readCharacteristic(target)) return
        }
    }

    private fun add(field: GattField) = _state.update { it.copy(fields = it.fields + field) }

    /** Android offers to pair by itself when a device wants that. Letting go cancels it. */
    private fun watchPairing(device: BluetoothDevice) {
        handler.postAtTime({
            guard {
                if (gatt == null) return@guard
                if (device.bondState == BluetoothDevice.BOND_BONDING) end() else watchPairing(device)
            }
        }, PAIRING, SystemClock.uptimeMillis() + PAIRING_MS)
    }

    /** Over before everything was read. */
    private fun end() {
        val some = _state.value.let { it.fields.isNotEmpty() || it.services.isNotEmpty() }
        finish(if (some) GattPhase.DONE else GattPhase.LOST)
    }

    private fun finish(phase: GattPhase) {
        close()
        phase(phase)
    }

    private fun phase(next: GattPhase) = _state.update { it.copy(phase = next) }

    private fun close() {
        handler.removeCallbacksAndMessages(STEP)
        handler.removeCallbacksAndMessages(PAIRING)
        queue.clear()
        val scan = scanner
        scanner = null
        if (scan != null) runCatching { scan.stopScan(search) }
        val link = gatt
        gatt = null
        if (link != null) {
            runCatching { link.disconnect() }
            runCatching { link.close() }
        }
    }

    private fun post(block: () -> Unit) {
        handler.post { guard(block) }
    }

    /** Callbacks from a link that was already let go are ignored. */
    private fun on(link: BluetoothGatt, block: () -> Unit) = post {
        if (gatt === link) block()
    }

    private fun later(ms: Long, block: () -> Unit) {
        handler.postAtTime({ guard(block) }, STEP, SystemClock.uptimeMillis() + ms)
    }

    /** Android throws when the Bluetooth permission is taken away. */
    private fun guard(block: () -> Unit) {
        try {
            block()
        } catch (t: Exception) {
            Log.e(TAG, "read failed", t)
            finish(GattPhase.LOST)
        }
    }

    private companion object {
        const val TAG = "FieldwatchGatt"

        /** Timer groups on the handler. */
        val STEP = Any()
        val PAIRING = Any()

        const val SEARCH_MS = 15_000L
        const val CONNECT_MS = 15_000L
        const val READ_MS = 15_000L
        const val PAIRING_MS = 250L
    }
}
