package dev.bandlab

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

private const val SCAN_MS = 15_000L

/**
 * Geliştirici aracı: tarar, bağlanır, servisleri listeler ve okunabilen alanları okur.
 * Bilekliğe veri yazmaz. Ana ekran Bluetooth iznini aldıktan sonra açılır.
 */
@SuppressLint("MissingPermission")
class DiscoveryActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val adapter by lazy { getSystemService(BluetoothManager::class.java).adapter }
    private val found = LinkedHashMap<String, ScanResult>()
    private val readQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var gatt: BluetoothGatt? = null
    private var scanning = false

    private lateinit var list: LinearLayout
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(Palette.background)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        root.addView(button("Tara (15 sn)") { startScan() })
        root.addView(button("Eşleşmiş cihazlar") { showBonded() })
        root.addView(button("Bağlantıyı kes") { disconnect() })

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))

        logView = label("", 12f, Palette.muted).apply { setTextIsSelectable(true) }
        root.addView(ScrollView(this).apply { addView(logView) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onDestroy() {
        stopScan()
        disconnect()
        super.onDestroy()
    }

    private fun button(label: String, onClick: () -> Unit) =
        pill(label, Palette.card, Palette.text, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }

    private fun log(line: String) {
        BandLog.write(this, line)
        main.post { logView.append(line + "\n") }
    }


    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val isNew = found.put(result.device.address, result) == null
            if (isNew) {
                log("BULUNDU ${describe(result)}")
                renderScan()
            }
        }

        override fun onScanFailed(errorCode: Int) = log("Tarama hatası: $errorCode")
    }

    private val stopTask = Runnable {
        stopScan()
        renderScan()
        log("Tarama bitti: ${found.size} cihaz.")
    }

    private fun startScan() {
        val scanner = adapter?.bluetoothLeScanner ?: return log("BLE tarayıcı yok.")
        stopScan()
        found.clear()
        list.removeAllViews()
        log("--- Tarama başladı ---")
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
        scanning = true
        main.postDelayed(stopTask, SCAN_MS)
    }

    private fun stopScan() {
        main.removeCallbacks(stopTask)
        if (scanning) runCatching { adapter.bluetoothLeScanner?.stopScan(scanCallback) }
        scanning = false
    }

    private fun describe(r: ScanResult): String {
        val record = r.scanRecord
        val services = record?.serviceUuids?.joinToString { short(it.uuid.toString()) }.orEmpty()
        val serviceData = record?.serviceData?.entries
            ?.joinToString { "${short(it.key.uuid.toString())}=${hex(it.value)}" }.orEmpty()
        val makers = record?.manufacturerSpecificData?.let { data ->
            (0 until data.size()).joinToString { "0x%04X=%s".format(data.keyAt(it), hex(data.valueAt(it))) }
        }.orEmpty()
        return "${nameOf(r)} [${r.device.address}] rssi=${r.rssi} servis=[$services] sdata=[$serviceData] mfg=[$makers]"
    }

    private fun renderScan() {
        list.removeAllViews()
        found.values
            .sortedWith(compareByDescending<ScanResult> { looksLikeBand(nameOf(it)) }.thenByDescending { it.rssi })
            .forEach { r ->
                val mark = if (looksLikeBand(nameOf(r))) "★ " else ""
                list.addView(button("$mark${nameOf(r)}\n${r.device.address}  ${r.rssi} dBm") { connect(r.device) })
            }
    }


    private fun showBonded() {
        stopScan()
        list.removeAllViews()
        val bonded = adapter.bondedDevices.orEmpty()
        log("--- Eşleşmiş cihazlar: ${bonded.size} ---")
        bonded.forEach { d ->
            val type = when (d.type) {
                BluetoothDevice.DEVICE_TYPE_CLASSIC -> "Klasik"
                BluetoothDevice.DEVICE_TYPE_LE -> "BLE"
                BluetoothDevice.DEVICE_TYPE_DUAL -> "Klasik+BLE"
                else -> "?"
            }
            // Kulaklık vb. cihazları günlüğe dökme, yalnızca bilekliğe benzeyenleri ayrıntıla.
            if (looksLikeBand(d.name.orEmpty())) {
                val uuids = d.uuids?.joinToString { it.uuid.toString() }.orEmpty()
                log("ESLESMIS ${d.name} [${d.address}] tip=$type uuids=[$uuids]")
            }
            list.addView(button("${d.name}\n${d.address}  $type") { connect(d) })
        }
    }


    private fun connect(device: BluetoothDevice) {
        stopScan()
        disconnect()
        log("--- Bağlanılıyor: ${device.name} [${device.address}] ---")
        gatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun disconnect() {
        readQueue.clear()
        gatt?.let {
            it.disconnect()
            it.close()
            log("Bağlantı kapatıldı.")
        }
        gatt = null
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            log("Bağlantı durumu=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) g.discoverServices()
            if (newState == BluetoothProfile.STATE_DISCONNECTED) main.post {
                if (gatt === g) disconnect()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = onMain(g) {
            log("Servis keşfi status=$status, ${g.services.size} servis")
            readQueue.clear()
            g.services.forEach { s ->
                log("SERVIS ${short(s.uuid.toString())}")
                s.characteristics.forEach { c ->
                    log("  CHAR ${short(c.uuid.toString())} [${props(c.properties)}]")
                    if (c.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) readQueue.add(c)
                }
            }
            readNext(g)
        }

        @Deprecated("Android 13 öncesi için")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (android.os.Build.VERSION.SDK_INT < 33) {
                @Suppress("DEPRECATION")
                val value = c.value?.copyOf() ?: ByteArray(0)
                onMain(g) { handleRead(g, c, value, status) }
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int,
        ) = onMain(g) { handleRead(g, c, value, status) }
    }

    /** Okuma sırası yalnızca ana iş parçacığında değişir; kapatılmış bağlantının olayları yok sayılır. */
    private fun onMain(g: BluetoothGatt, block: () -> Unit) {
        main.post { if (gatt === g) block() }
    }

    private fun handleRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        val text = value.toString(Charsets.UTF_8).filter { !it.isISOControl() }
        log("OKUNDU ${short(c.uuid.toString())} status=$status hex=${hex(value)} metin=$text")
        readNext(g)
    }

    private fun readNext(g: BluetoothGatt) {
        while (true) {
            val next = readQueue.removeFirstOrNull() ?: return log("=== Keşif tamamlandı ===")
            if (g.readCharacteristic(next)) return
            log("Okuma başlatılamadı: ${short(next.uuid.toString())}")
        }
    }

    private fun props(p: Int) = listOf(
        BluetoothGattCharacteristic.PROPERTY_READ to "read",
        BluetoothGattCharacteristic.PROPERTY_WRITE to "write",
        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE to "write-nr",
        BluetoothGattCharacteristic.PROPERTY_NOTIFY to "notify",
        BluetoothGattCharacteristic.PROPERTY_INDICATE to "indicate",
    ).filter { p and it.first != 0 }.joinToString { it.second }

    /** Standart Bluetooth UUID'lerini 16 bitlik kısa haline indirger. */
    private fun short(uuid: String) =
        if (uuid.startsWith("0000") && uuid.endsWith("-0000-1000-8000-00805f9b34fb")) uuid.substring(4, 8) else uuid

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}
