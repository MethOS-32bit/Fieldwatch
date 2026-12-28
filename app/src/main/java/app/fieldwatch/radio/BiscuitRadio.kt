package app.fieldwatch.radio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import app.fieldwatch.domain.BiscuitFill
import app.fieldwatch.domain.WifiClients
import app.fieldwatch.domain.BiscuitFound
import app.fieldwatch.domain.BiscuitLines
import app.fieldwatch.domain.BiscuitListen
import app.fieldwatch.domain.BiscuitPhase
import app.fieldwatch.domain.BiscuitProtocol
import app.fieldwatch.domain.BiscuitRate
import app.fieldwatch.domain.BiscuitState
import app.fieldwatch.domain.BiscuitTurn
import app.fieldwatch.domain.Observation
import app.fieldwatch.domain.RadioKind
import java.util.ArrayDeque
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Hears Wi-Fi and Bluetooth through a Biscuit instead of this phone's radios.
 * The phone's Bluetooth is only the link to it.
 *
 * It connects only to the address chosen in Settings, never to another Biscuit
 * that happens to be near. A Biscuit takes one phone at a time.
 *
 * All link state belongs to one handler thread. Android calls back on it too.
 */
@SuppressLint("MissingPermission")
class BiscuitRadio(private val context: Context) {
    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val thread = HandlerThread("fieldwatch-biscuit").apply { start() }
    private val handler = Handler(thread.looper)

    private val _state = MutableStateFlow(BiscuitState())
    val state: StateFlow<BiscuitState> = _state.asStateFlow()

    private var wanted: String? = null
    private var listen = BiscuitListen.ALL
    private var sink: ((Observation) -> Unit)? = null
    private var gatt: BluetoothGatt? = null
    private var command: BluetoothGattCharacteristic? = null
    private var searcher: BluetoothLeScanner? = null
    private var finder: BluetoothLeScanner? = null
    private val lines = BiscuitLines()
    private val writes = ArrayDeque<String>()
    private var writing = false
    private var failures = 0
    private var bonding = false
    private var lastRecordAt = 0L
    private var lastTimeSyncAt = 0L
    /** The scan was told to stop and start. Records still on their way belong to the old one. */
    private var restarting = false
    private var records = 0L
    private var countedAt = 0L
    private val rate = BiscuitRate()
    private val fill = BiscuitFill()
    private val clients = WifiClients()
    /** Which of the choice's scans runs now, and since when. */
    private var turn = 0
    private var turnAt = 0L
    /** The next turn is starting. The link still counts as listening. */
    private var switching = false
    /** Off once this Biscuit did not run the detailed Bluetooth scan. */
    private var details = true

    private val hitLock = Any()
    private val bleHits = ArrayDeque<Long>()

    /** The same address keeps the link. A new [hear] choice restarts only the Biscuit's scan. */
    fun start(address: String, hear: BiscuitListen, onObservation: (Observation) -> Unit) = post {
        sink = onObservation
        val changed = listen != hear
        listen = hear
        if (wanted == address) {
            if (changed && command != null) {
                rate.reset()
                turn = 0
                switching = false
                phase(BiscuitPhase.STARTING)
                write(BiscuitProtocol.STOP)
                restartScan(RESTART_MS)
            }
            return@post
        }
        drop()
        wanted = address
        details = true
        failures = 0
        search()
    }

    /** What this phone's own scan heard. Returns a row update when it adds something. Safe on any thread. */
    fun phoneHeard(observation: Observation): Observation? = fill.phone(observation)

    fun stop() = post {
        if (wanted == null) return@post
        wanted = null
        sink = null
        handler.removeCallbacksAndMessages(LINK)
        stopSearch()
        val link = gatt
        val target = command
        if (link != null && target != null) {
            // Leave the Biscuit idle, then let go. The link closes even if the write is lost.
            writes.clear()
            writing = false
            write(BiscuitProtocol.STOP)
            command = null
            later({ if (gatt === link) drop() }, LINK, STOP_GRACE_MS)
        } else {
            drop()
        }
        phase(BiscuitPhase.OFF)
    }

    /** Looks for Biscuits near this phone for Settings. It does not connect to one. */
    fun find() = post {
        stopFind()
        val scanner = scanner()
        if (scanner == null) {
            _state.update { it.copy(finding = false, found = emptyList()) }
            return@post
        }
        _state.update { it.copy(finding = true, found = emptyList()) }
        finder = scanner
        if (runCatching { scanner.startScan(filters(), settings(), findCallback) }.isFailure) {
            stopFind()
            return@post
        }
        later({ stopFind() }, FIND, FIND_MS)
    }

    fun bluetoothOn(): Boolean = runCatching { manager.adapter?.isEnabled }.getOrNull() == true

    fun hitsLastMinute(now: Long): Int = synchronized(hitLock) {
        while (bleHits.isNotEmpty() && bleHits.first() < now - 60_000L) bleHits.removeFirst()
        bleHits.size
    }

    // Finding the chosen Biscuit

    private fun search() {
        val address = wanted ?: return
        handler.removeCallbacksAndMessages(LINK)
        stopSearch()
        val scanner = scanner()
        if (scanner == null) {
            phase(BiscuitPhase.BLUETOOTH_OFF)
            later({ search() }, LINK, BLUETOOTH_OFF_RETRY_MS)
            return
        }
        phase(BiscuitPhase.SEARCHING)
        // The service filter lets the search run with the screen off.
        searcher = scanner
        if (runCatching { scanner.startScan(filters(), settings(), searchCallback) }.isFailure) {
            Log.w(TAG, "search did not start")
            retry()
            return
        }
        later({
            if (wanted == address) retry()
        }, LINK, SEARCH_MS)
    }

    private val searchCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = post {
            val device = result.device ?: return@post
            if (searcher == null || !device.address.equals(wanted, ignoreCase = true)) return@post
            stopSearch()
            connect(device)
        }

        override fun onScanFailed(errorCode: Int) = post {
            if (searcher == null || errorCode == SCAN_FAILED_ALREADY_STARTED) return@post
            Log.w(TAG, "search failed $errorCode")
            retry()
        }
    }

    private val findCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) = post {
            val address = result.device?.address ?: return@post
            if (finder == null) return@post
            _state.update { state ->
                val rest = state.found.filter { it.address != address }
                state.copy(found = (rest + BiscuitFound(address, result.rssi)).sortedBy { it.address })
            }
        }

        override fun onScanFailed(errorCode: Int) = post { stopFind() }
    }

    private fun stopSearch() {
        val scanner = searcher ?: return
        searcher = null
        runCatching { scanner.stopScan(searchCallback) }
    }

    private fun stopFind() {
        handler.removeCallbacksAndMessages(FIND)
        finder?.let { scanner -> runCatching { scanner.stopScan(findCallback) } }
        finder = null
        _state.update { it.copy(finding = false) }
    }

    private fun scanner(): BluetoothLeScanner? = runCatching {
        manager.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
    }.getOrNull()

    private fun filters() = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build())

    private fun settings() = ScanSettings.Builder()
        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        .build()

    // The link

    private fun connect(device: BluetoothDevice) {
        handler.removeCallbacksAndMessages(LINK)
        phase(BiscuitPhase.CONNECTING)
        lines.reset()
        records = 0L
        rate.reset()
        fill.reset()
        restarting = false
        switching = false
        _state.update { it.copy(records = 0L, minuteRecords = 0, minuteRadios = 0, filled = 0, refusal = "") }
        gatt = runCatching {
            device.connectGatt(
                context,
                false,
                callback,
                BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_LE_1M_MASK,
                handler,
            )
        }.getOrNull()
        if (gatt == null) {
            retry()
            return
        }
        linkTimeout(CONNECT_MS)
    }

    /** Every step to the first record has to finish in time, or the link starts over. */
    private fun linkTimeout(ms: Long) {
        handler.removeCallbacksAndMessages(LINK)
        later({
            Log.w(TAG, "link step timed out")
            // No answer at all to the detailed scan. Do not ask this Biscuit for it again.
            if (command != null && !restarting && scan().command == BiscuitListen.DETAILS) details = false
            retry()
        }, LINK, ms)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(link: BluetoothGatt, status: Int, newState: Int) = on(link) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                linkTimeout(SETUP_MS)
                // The default link is slow enough to back up in a busy place.
                link.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                // Records are longer than the default 20 bytes.
                if (!link.requestMtu(MTU)) link.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(TAG, "disconnected $status")
                retry()
            }
        }

        override fun onMtuChanged(link: BluetoothGatt, mtu: Int, status: Int) = on(link) {
            if (command == null && !link.discoverServices()) retry()
        }

        override fun onServicesDiscovered(link: BluetoothGatt, status: Int) = on(link) {
            if (command == null) subscribe(link)
        }

        override fun onDescriptorWrite(
            link: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) = on(link) {
            when (status) {
                BluetoothGatt.GATT_SUCCESS -> begin()
                // Biscuit characteristics are open today. Pair once if a later firmware asks for it.
                BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION,
                BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION,
                -> if (!bonding && link.device.createBond()) {
                    bonding = true
                    linkTimeout(BOND_MS)
                    awaitBond(link)
                } else {
                    retry()
                }
                else -> retry()
            }
        }

        override fun onCharacteristicWrite(
            link: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) = on(link) {
            if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "command write $status")
            writing = false
            flush()
        }

        // The two-argument form runs on every supported Android. From 13 the
        // three-argument form calls it, unless that one is overridden too.
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            link: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            // The value is reused by the next notification. Copy it on this call.
            val value = characteristic.value?.copyOf() ?: return
            on(link) { lines.feed(value).forEach(::hear) }
        }
    }

    private fun awaitBond(link: BluetoothGatt) {
        later({
            if (gatt !== link) return@later
            when (link.device.bondState) {
                BluetoothDevice.BOND_BONDED -> subscribe(link)
                BluetoothDevice.BOND_BONDING -> awaitBond(link)
                else -> retry()
            }
        }, BOND, 500L)
    }

    /** Nothing comes back from a Biscuit until this phone subscribes. */
    @Suppress("DEPRECATION")
    private fun subscribe(link: BluetoothGatt) {
        val service = link.getService(SERVICE)
        val response = service?.getCharacteristic(RESPONSE)
        val target = service?.getCharacteristic(COMMAND)
        val switch = response?.getDescriptor(NOTIFY)
        if (response == null || target == null || switch == null) {
            Log.w(TAG, "no Biscuit service on this device")
            retry()
            return
        }
        command = target
        phase(BiscuitPhase.STARTING)
        link.setCharacteristicNotification(response, true)
        switch.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (!link.writeDescriptor(switch)) retry()
    }

    private fun begin() {
        bonding = false
        linkTimeout(SETUP_MS)
        turn = 0
        later({
            syncTime()
            write(scan().command)
        }, LINK, SETTLE_MS)
    }

    private fun hear(line: String) {
        val now = System.currentTimeMillis()
        when (val parsed = BiscuitProtocol.parse(line, now)) {
            is BiscuitProtocol.Line.Heard -> {
                if (sink == null) return
                listening()
                val record = parsed.observation
                // A Flock record can be a camera looking for a network, not a network.
                val wasClient = record.kind == RadioKind.WIFI && record.facts.biscuitFlock == null &&
                    clients.network(record)
                deliver(record.takeIf { listen != BiscuitListen.CLIENTS || wasClient }, now)
            }
            is BiscuitProtocol.Line.Station -> {
                // One still on its way after a change of choice is not wanted.
                if (sink == null || listen != BiscuitListen.CLIENTS) return
                listening()
                deliver(clients.client(parsed), now)
            }
            BiscuitProtocol.Line.TimeRequest -> syncTime()
            BiscuitProtocol.Line.Started -> if (wanted != null) listening()
            BiscuitProtocol.Line.Ready -> if (_state.value.listening && !switching && wanted != null) {
                // Something else stopped the scan, such as a button on the Biscuit.
                phase(BiscuitPhase.STARTING)
                restartScan(RESTART_MS)
            }
            is BiscuitProtocol.Line.Refused -> if (wanted != null && (!_state.value.listening || switching) && !restarting) {
                Log.w(TAG, "scan refused")
                if (scan().command == BiscuitListen.DETAILS && !parsed.reason.contains("BUSY", ignoreCase = true)) {
                    withoutDetails()
                    return
                }
                _state.update { it.copy(refusal = parsed.reason) }
                // It may already be busy with another scan. Stop that one, then ask again.
                write(BiscuitProtocol.STOP)
                restartScan(REFUSED_RETRY_MS)
            }
            BiscuitProtocol.Line.Other -> Unit
        }
    }

    /** Counts a record, and passes it on unless it only taught something. */
    private fun deliver(record: Observation?, now: Long) {
        lastRecordAt = SystemClock.elapsedRealtime()
        records++
        if (record != null) {
            if (record.kind == RadioKind.BLE) recordHit(now)
            rate.hear(lastRecordAt, record.mac)
        }
        if (lastRecordAt - countedAt >= COUNT_MS) count()
        if (record != null) sink?.invoke(fill.heard(BleAdParser.decoded(record)))
    }

    private fun scan(): BiscuitTurn = listen.turns(details).let { it[turn % it.size] }

    /** Older firmware may not have the detailed scan. Everything else still works. */
    private fun withoutDetails() {
        Log.w(TAG, "no detailed Bluetooth scan")
        details = false
        turn = 0
        write(BiscuitProtocol.STOP)
        restartScan(RESTART_MS)
    }

    private fun listening() {
        if (restarting || (_state.value.listening && !switching)) return
        switching = false
        failures = 0
        lastRecordAt = SystemClock.elapsedRealtime()
        turnAt = lastRecordAt
        phase(BiscuitPhase.LISTENING)
        handler.removeCallbacksAndMessages(LINK)
        watch()
    }

    /** Not on every record. A busy place sends many each second. */
    private fun count() {
        val now = SystemClock.elapsedRealtime()
        countedAt = now
        val (heard, radios) = rate.lastMinute(now)
        _state.update {
            it.copy(
                records = records,
                minuteRecords = heard,
                minuteRadios = radios,
                filled = fill.filled,
                refusal = if (it.listening) "" else it.refusal,
            )
        }
    }

    /** A connected Biscuit that goes silent gets the scan command again. */
    private fun watch() {
        later({
            count()
            // One band can be quiet for real.
            val silent = if (listen == BiscuitListen.ALL) SILENT_MS else SILENT_MS * 3
            val now = SystemClock.elapsedRealtime()
            val turns = listen.turns(details)
            if (now - lastRecordAt >= silent) {
                if (turns.size == 1 && scan().command == BiscuitListen.DETAILS) details = false
                Log.w(TAG, "no records, starting the scan again")
                phase(BiscuitPhase.STARTING)
                write(BiscuitProtocol.STOP)
                restartScan(RESTART_MS)
            } else if (turns.size > 1 && now - turnAt >= scan().ms) {
                turn = (turn + 1) % turns.size
                switching = true
                write(BiscuitProtocol.STOP)
                restartScan(RESTART_MS)
            } else {
                watch()
            }
        }, LINK, 5_000L)
    }

    private fun restartScan(waitMs: Long) {
        restarting = true
        linkTimeout(waitMs + SETUP_MS)
        later({
            restarting = false
            write(scan().command)
        }, LINK, waitMs)
    }

    private fun syncTime() {
        val now = SystemClock.elapsedRealtime()
        if (lastTimeSyncAt != 0L && now - lastTimeSyncAt < TIME_SYNC_GAP_MS) return
        lastTimeSyncAt = now
        write(BiscuitProtocol.timeSync())
    }

    /** Android allows one write at a time. */
    private fun write(text: String) {
        writes.addLast(text)
        flush()
    }

    @Suppress("DEPRECATION")
    private fun flush() {
        if (writing) return
        val link = gatt ?: return
        val target = command ?: return
        val text = writes.pollFirst() ?: return
        val acknowledged = target.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
        target.writeType = if (acknowledged) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        target.value = (text + "\n").toByteArray(Charsets.UTF_8)
        writing = link.writeCharacteristic(target)
        if (!writing) {
            Log.w(TAG, "command not sent")
            if (wanted != null) retry()
        }
    }

    private fun retry() {
        stopSearch()
        drop()
        if (wanted == null) return
        phase(BiscuitPhase.RETRYING)
        failures = (failures + 1).coerceAtMost(4)
        later({ search() }, LINK, 2_000L shl (failures - 1))
    }

    private fun drop() {
        handler.removeCallbacksAndMessages(LINK)
        handler.removeCallbacksAndMessages(BOND)
        val link = gatt
        gatt = null
        command = null
        writes.clear()
        writing = false
        bonding = false
        lastTimeSyncAt = 0L
        lines.reset()
        if (link != null) {
            runCatching { link.disconnect() }
            runCatching { link.close() }
        }
    }

    private fun recordHit(now: Long) = synchronized(hitLock) {
        bleHits.addLast(now)
        while (bleHits.size > 4_000) bleHits.removeFirst()
    }

    private fun phase(next: BiscuitPhase) = _state.update { it.copy(phase = next) }

    private fun post(block: () -> Unit) {
        handler.post { guard(block) }
    }

    /** Callbacks from a link that was already let go are ignored. */
    private fun on(link: BluetoothGatt, block: () -> Unit) = post {
        if (gatt === link) block()
    }

    /** Taking Bluetooth permission away mid-scan throws. The link starts over instead. */
    private fun guard(block: () -> Unit) {
        try {
            block()
        } catch (t: Exception) {
            Log.e(TAG, "link failed", t)
            retry()
        }
    }

    private fun later(block: () -> Unit, token: Any, ms: Long) {
        handler.postAtTime({ guard(block) }, token, SystemClock.uptimeMillis() + ms)
    }

    private companion object {
        const val TAG = "FieldwatchBiscuit"
        val SERVICE: UUID = UUID.fromString(BiscuitProtocol.SERVICE)
        val COMMAND: UUID = UUID.fromString(BiscuitProtocol.COMMAND)
        val RESPONSE: UUID = UUID.fromString(BiscuitProtocol.RESPONSE)
        val NOTIFY: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** Timer groups on the handler. */
        val LINK = Any()
        val FIND = Any()
        val BOND = Any()

        const val MTU = 517
        const val SEARCH_MS = 20_000L
        const val FIND_MS = 12_000L
        const val CONNECT_MS = 20_000L
        const val SETUP_MS = 15_000L
        const val BOND_MS = 45_000L
        const val SETTLE_MS = 1_000L
        const val STOP_GRACE_MS = 500L
        const val RESTART_MS = 1_500L
        const val REFUSED_RETRY_MS = 5_000L
        const val COUNT_MS = 1_000L
        const val SILENT_MS = 45_000L
        const val BLUETOOTH_OFF_RETRY_MS = 5_000L
        const val TIME_SYNC_GAP_MS = 10_000L
    }
}
