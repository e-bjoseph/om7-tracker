package com.lochan.omtracker.gimbal

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.lochan.omtracker.core.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Raw BLE link to the gimbal: scan, connect, subscribe to notifications, write frames to FFF5. */
@SuppressLint("MissingPermission")
class GimbalLink(private val context: Context, private val listenFff3: () -> Boolean = { false }) {
    enum class State { IDLE, SCANNING, CONNECTING, SETTING_UP, READY, DISCONNECTED, ERROR }

    data class Found(val address: String, val name: String, val rssi: Int, val hasGimbalService: Boolean, val likelyGimbal: Boolean)

    data class Info(
        val state: State = State.IDLE,
        val name: String? = null,
        val address: String? = null,
        val mtu: Int = 23,
        val message: String? = null,
        /** Paired in the phone's Bluetooth settings (e.g. by DJI Mimo). */
        val bonded: Boolean? = null,
        /** Another app (probably DJI Mimo) was already connected to the gimbal when we connected. */
        val sharedWithOtherApp: Boolean = false,
    )

    companion object {
        private const val TAG = "BLE"
        val SERVICE: UUID = uuid16(0xFFF0)
        val NOTIFY: UUID = uuid16(0xFFF4)
        val WRITE: UUID = uuid16(0xFFF5)
        val FFF3: UUID = uuid16(0xFFF3)
        val CCCD: UUID = uuid16(0x2902)
        fun uuid16(v: Int): UUID = UUID.fromString(String.format("%08X-0000-1000-8000-00805F9B34FB", v))
        fun short(u: UUID): String = u.toString().substring(4, 8).uppercase()
    }

    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = manager?.adapter
    private val thread = HandlerThread("gimbal-ble").apply { start() }
    private val handler = Handler(thread.looper)

    private val _info = MutableStateFlow(Info())
    val info: StateFlow<Info> = _info.asStateFlow()
    private val _found = MutableStateFlow<List<Found>>(emptyList())
    val found: StateFlow<List<Found>> = _found.asStateFlow()

    val writes = AtomicLong()
    val writeFailures = AtomicLong()
    val notifications = AtomicLong()

    @Volatile var onBytes: ((ByteArray) -> Unit)? = null
    @Volatile var onReady: ((String) -> Unit)? = null

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private val notifyQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writeInFlight = false
    private var writeStartedAt = 0L
    private var mtu = 23
    private var wanted: String? = null
    private var reconnectDelayMs = 1000L
    private var scanning = false

    val isReady: Boolean get() = _info.value.state == State.READY
    val bluetoothOn: Boolean get() = adapter?.isEnabled == true

    // ---------------------------------------------------------------- scanning

    fun startScan(durationMs: Long = 12_000) {
        handler.post {
            val scanner = adapter?.bluetoothLeScanner
            if (scanner == null) { setState(State.ERROR, "Bluetooth is off"); return@post }
            if (scanning) return@post
            _found.value = emptyList()
            try {
                scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanCallback)
                scanning = true
                if (!isReady) setState(State.SCANNING, null)
                handler.postDelayed({ stopScanInternal() }, durationMs)
                AppLog.i(TAG, "Scanning…")
            } catch (e: Exception) {
                AppLog.e(TAG, "Scan failed", e)
                setState(State.ERROR, "Scan failed: ${e.message}")
            }
        }
    }

    fun stopScan() { handler.post { stopScanInternal() } }

    private fun stopScanInternal() {
        if (!scanning) return
        try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (_: Exception) {}
        scanning = false
        if (_info.value.state == State.SCANNING) setState(State.IDLE, null)
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device
            val name = safeName(dev) ?: result.scanRecord?.deviceName ?: ""
            val hasSvc = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE } == true
            val n = name.lowercase()
            val likely = hasSvc || n.startsWith("om") || n.contains("osmo") || n.contains("dji")
            val item = Found(dev.address, name.ifEmpty { "(no name)" }, result.rssi, hasSvc, likely)
            _found.update { list ->
                (list.filterNot { it.address == item.address } + item)
                    .sortedWith(compareByDescending<Found> { it.likelyGimbal }.thenByDescending { it.rssi })
            }
        }

        override fun onScanFailed(errorCode: Int) {
            AppLog.w(TAG, "Scan failed: $errorCode")
            scanning = false
            setState(State.ERROR, "Scan failed ($errorCode)")
        }
    }

    // ---------------------------------------------------------------- connection

    fun connect(address: String) {
        handler.post {
            val s = _info.value.state
            if (address == wanted && gatt != null && (s == State.READY || s == State.CONNECTING || s == State.SETTING_UP)) {
                AppLog.d(TAG, "Already ${if (s == State.READY) "connected" else "connecting"} to $address")
                return@post
            }
            stopScanInternal()
            wanted = address
            reconnectDelayMs = 1000
            connectInternal(address)
        }
    }

    private fun connectInternal(address: String) {
        val a = adapter
        if (a == null) { setState(State.ERROR, "No Bluetooth adapter"); return }
        if (!a.isEnabled) { setState(State.ERROR, "Bluetooth is off"); scheduleReconnect(); return }
        closeGatt()
        val device = try { a.getRemoteDevice(address) } catch (e: IllegalArgumentException) { setState(State.ERROR, "Bad address"); return }
        // If another app already holds a connection, it shares our link and may be the one in control.
        val shared = try { manager?.getConnectedDevices(BluetoothProfile.GATT)?.any { it.address == address } == true } catch (_: Exception) { false }
        val bonded = try { device.bondState == BluetoothDevice.BOND_BONDED } catch (_: Exception) { null }
        _info.update {
            it.copy(
                state = State.CONNECTING, address = address, name = safeName(device) ?: it.name, bonded = bonded, sharedWithOtherApp = shared,
                message = if (shared) "Another app (DJI Mimo?) is connected to the gimbal too. Force-stop Mimo." else null,
            )
        }
        AppLog.i(TAG, "Connecting to $address (paired in phone settings: $bonded, already connected by another app: $shared)")
        if (shared) AppLog.w(TAG, "Another app already has a connection to the gimbal — probably DJI Mimo running in the background")
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler)
        handler.removeCallbacks(connectTimeout)
        handler.postDelayed(connectTimeout, 15_000)
    }

    private val connectTimeout = Runnable {
        val s = _info.value.state
        if (s == State.CONNECTING || s == State.SETTING_UP) {
            AppLog.w(TAG, "Connect timeout")
            closeGatt()
            setState(State.DISCONNECTED, "Timed out. Is DJI Mimo closed and the gimbal on?")
            scheduleReconnect()
        }
    }

    fun disconnect(forget: Boolean = false) {
        handler.post {
            wanted = null
            handler.removeCallbacks(reconnectRunnable)
            handler.removeCallbacks(connectTimeout)
            try { gatt?.disconnect() } catch (_: Exception) {}
            closeGatt()
            setState(State.IDLE, if (forget) "Forgotten" else "Disconnected")
            AppLog.i(TAG, "Disconnected by user")
        }
    }

    private val reconnectRunnable = Runnable { wanted?.let { connectInternal(it) } }

    private fun scheduleReconnect() {
        if (wanted == null) return
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, reconnectDelayMs)
        AppLog.i(TAG, "Reconnecting in $reconnectDelayMs ms")
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(15_000)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            AppLog.i(TAG, "Connection state $newState (status $status)")
            if (g != gatt) { g.close(); return }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                setState(State.SETTING_UP, null)
                if (!g.requestMtu(247)) g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                handler.removeCallbacks(connectTimeout)
                closeGatt()
                setState(State.DISCONNECTED, if (status != 0) "Connection lost (status $status)" else "Disconnected")
                scheduleReconnect()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            mtu = if (status == BluetoothGatt.GATT_SUCCESS) newMtu else 23
            _info.update { it.copy(mtu = mtu) }
            AppLog.i(TAG, "MTU $mtu (status $status)")
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            if (!g.discoverServices()) setState(State.ERROR, "Service discovery failed to start")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val svc = g.getService(SERVICE)
            if (status != BluetoothGatt.GATT_SUCCESS || svc == null) {
                AppLog.w(TAG, "No FFF0 service (status $status). Services: ${g.services.joinToString { short(it.uuid) }}")
                setState(State.ERROR, "This device has no FFF0 service. Is it the gimbal?")
                return
            }
            AppLog.i(TAG, "FFF0 characteristics: " + svc.characteristics.joinToString { "${short(it.uuid)}(props=${it.properties})" })
            // 1812 here would mean the gimbal can also act as a Bluetooth keyboard (shutter as a volume key).
            AppLog.i(TAG, "Services: " + g.services.joinToString { short(it.uuid) })
            writeChar = svc.getCharacteristic(WRITE)
                ?: svc.characteristics.firstOrNull { (it.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0 }
            notifyQueue.clear()
            // Only FFF4 (and FFF5 if it can notify), like the projects that move an OM 7P. FFF3 is opt-in.
            val notifyMask = BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE
            val subscribe = setOfNotNull(NOTIFY, WRITE, FFF3.takeIf { listenFff3() })
            svc.characteristics.filter { (it.properties and notifyMask) != 0 && it.uuid in subscribe }.forEach { notifyQueue.addLast(it) }
            AppLog.i(TAG, "Subscribing to " + notifyQueue.joinToString { short(it.uuid) })
            enableNextNotification(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            AppLog.d(TAG, "Notifications on ${short(d.characteristic.uuid)} (status $status)")
            enableNextNotification(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeInFlight = false
            if (status != BluetoothGatt.GATT_SUCCESS) writeFailures.incrementAndGet()
            pumpWrites()
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                val v = c.value
                if (v != null) deliver(v)
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            deliver(value)
        }
    }

    private fun deliver(bytes: ByteArray) {
        notifications.incrementAndGet()
        try { onBytes?.invoke(bytes) } catch (t: Throwable) { AppLog.e(TAG, "Notification handler failed", t) }
    }

    private fun enableNextNotification(g: BluetoothGatt) {
        val c = notifyQueue.removeFirstOrNull()
        if (c == null) {
            handler.removeCallbacks(connectTimeout)
            reconnectDelayMs = 1000
            setState(State.READY, null)
            AppLog.i(TAG, "Gimbal ready (write=${writeChar?.uuid?.let { short(it) }}, mtu=$mtu)")
            _info.value.address?.let { addr -> onReady?.invoke(addr) }
            return
        }
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(CCCD)
        if (d == null) { enableNextNotification(g); return }
        val value = if ((c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        if (!writeDescriptorCompat(g, d, value)) {
            AppLog.w(TAG, "Could not enable notifications on ${short(c.uuid)}")
            enableNextNotification(g)
        }
    }

    // ---------------------------------------------------------------- writing

    /** Queues one DUML frame. Returns false if the link isn't ready. */
    fun write(frame: ByteArray): Boolean {
        if (!isReady) return false
        handler.post {
            val chunkSize = (mtu - 3).coerceAtLeast(20)
            if (writeQueue.size > 24) writeQueue.clear() // stale commands are useless; keep latency low
            var off = 0
            while (off < frame.size) {
                val end = minOf(off + chunkSize, frame.size)
                writeQueue.addLast(frame.copyOfRange(off, end))
                off = end
            }
            pumpWrites()
        }
        return true
    }

    private fun pumpWrites() {
        val g = gatt ?: return
        val c = writeChar ?: return
        if (writeInFlight && SystemClock.uptimeMillis() - writeStartedAt < 200) return
        val chunk = writeQueue.removeFirstOrNull()
        if (chunk == null) { writeInFlight = false; return }
        writeInFlight = true
        writeStartedAt = SystemClock.uptimeMillis()
        val ok = try { writeCharacteristicCompat(g, c, chunk) } catch (e: Exception) { false }
        if (ok) writes.incrementAndGet() else { writeInFlight = false; writeFailures.incrementAndGet() }
    }

    @Suppress("DEPRECATION")
    private fun writeCharacteristicCompat(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            c.value = value
            g.writeCharacteristic(c)
        }

    @Suppress("DEPRECATION")
    private fun writeDescriptorCompat(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        } else {
            d.value = value
            g.writeDescriptor(d)
        }

    // ---------------------------------------------------------------- helpers

    private fun closeGatt() {
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        writeChar = null
        writeQueue.clear()
        notifyQueue.clear()
        writeInFlight = false
    }

    private fun setState(s: State, msg: String?) {
        _info.update { it.copy(state = s, message = msg) }
    }

    private fun safeName(d: BluetoothDevice): String? = try { d.name } catch (_: SecurityException) { null }
}
