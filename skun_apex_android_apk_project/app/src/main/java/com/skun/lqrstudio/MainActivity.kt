package com.skun.lqrstudio

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

class MainActivity : AppCompatActivity() {

    companion object {
        private val SERVICE_UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        private val CHAR_RX_UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        private val CHAR_TX_UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val CCCD_UUID    = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val REQ_PERMISSIONS = 1001
        private const val REQ_ENABLE_BT   = 1002
    }

    private lateinit var webView: WebView
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var activeScanCallback: ScanCallback? = null
    private var isScanning = false

    private var bluetoothGatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var txChar: BluetoothGattCharacteristic? = null

    private val discoveredDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val writeQueue = ConcurrentLinkedQueue<ByteArray>()

    @Volatile private var writeInProgress = false
    @Volatile private var servicesDiscoveredStarted = false
    @Volatile private var readyNotified = false
    private var connectRetryCount = 0
    private var cacheRefreshedOnce = false
    private var targetDevice: BluetoothDevice? = null
    private var lastBackPressMs = 0L

    private val mtuFallbackRunnable = Runnable {
        val gatt = bluetoothGatt
        if (gatt != null && !servicesDiscoveredStarted) {
            servicesDiscoveredStarted = true
            notifyJsStatus("⏳ Đang đọc dịch vụ BLE (fallback)...")
            safeDiscoverServices(gatt)
        }
    }

    private val cccdFallbackRunnable = Runnable {
        val gatt = bluetoothGatt
        if (gatt != null && !readyNotified) {
            finishConnectedReady(gatt)
        }
    }

    private val scanTimeoutRunnable = Runnable {
        stopScanInternal()
        if (discoveredDevices.isEmpty()) {
            notifyJsStatus("Không thấy thiết bị BLE nào. Hãy bật nguồn xe & GPS/Bluetooth rồi bấm Quét lại.")
        } else {
            notifyJsStatus("Đã tìm thấy ${discoveredDevices.size} thiết bị — bấm vào tên xe để kết nối.")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = btManager.adapter

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#070c17"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(BleJsBridge(), "AndroidBLE")
        }
        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val now = System.currentTimeMillis()
        if (now - lastBackPressMs < 1800L) {
            super.onBackPressed()
        } else {
            lastBackPressMs = now
            Toast.makeText(this, "Nhấn Back lần nữa để thoát SKUN APEX", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        stopScanInternal()
        closeGattInternal()
        super.onDestroy()
    }

    // ==================== JS <-> ANDROID NATIVE BLE BRIDGE ====================
    inner class BleJsBridge {
        @JavascriptInterface
        fun startScan() {
            mainHandler.post { checkPermissionsAndStartScan() }
        }

        @JavascriptInterface
        fun stopScan() {
            mainHandler.post { stopScanInternal() }
        }

        @JavascriptInterface
        fun connect(address: String) {
            mainHandler.post {
                stopScanInternal()
                val dev = discoveredDevices[address] ?: try {
                    bluetoothAdapter?.getRemoteDevice(address)
                } catch (_: Exception) {
                    null
                }
                if (dev == null) {
                    notifyJsError("Không tìm thấy địa chỉ thiết bị: $address")
                } else {
                    connectRetryCount = 0
                    cacheRefreshedOnce = false
                    targetDevice = dev
                    connectToDeviceInternal(dev)
                }
            }
        }

        @JavascriptInterface
        fun disconnect() {
            mainHandler.post {
                stopScanInternal()
                targetDevice = null
                closeGattInternal()
                evalJs("window.__onAndroidBleDisconnected && window.__onAndroidBleDisconnected()")
            }
        }

        @JavascriptInterface
        fun send(data: String) {
            val bytes = data.toByteArray(Charsets.UTF_8)
            if (data.startsWith("M:") && writeQueue.size > 1) {
                writeQueue.clear()
            }
            writeQueue.offer(bytes)
            mainHandler.post { drainWriteQueue() }
        }
    }

    private fun evalJs(script: String) {
        mainHandler.post {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    private fun notifyJsStatus(msg: String) {
        evalJs("window.__onAndroidBleStatus && window.__onAndroidBleStatus(${JSONObject.quote(msg)})")
    }

    private fun notifyJsError(msg: String) {
        evalJs("window.__onAndroidBleError && window.__onAndroidBleError(${JSONObject.quote(msg)})")
    }

    // ==================== PERMISSIONS & LOCATION CHECK ====================
    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
    }

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun isLocationEnabled(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    @SuppressLint("MissingPermission")
    private fun checkPermissionsAndStartScan() {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            notifyJsError("Điện thoại không hỗ trợ Bluetooth!")
            return
        }
        if (!hasAllPermissions()) {
            ActivityCompat.requestPermissions(this, requiredPermissions(), REQ_PERMISSIONS)
            return
        }
        if (!adapter.isEnabled) {
            try {
                startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT)
            } catch (_: Exception) {
                notifyJsError("Vui lòng bật Bluetooth trên điện thoại trước!")
            }
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && !isLocationEnabled()) {
            Toast.makeText(this, "Android 11 trở xuống cần bật Vị trí (GPS) để quét BLE!", Toast.LENGTH_LONG).show()
        }
        startBleScanInternal()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                checkPermissionsAndStartScan()
            } else {
                notifyJsError("Bạn cần cấp quyền Bluetooth (Thiết bị lân cận) để kết nối xe!")
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ENABLE_BT && bluetoothAdapter?.isEnabled == true) {
            startBleScanInternal()
        }
    }

    // ==================== BLE SCANNER ====================
    @SuppressLint("MissingPermission")
    private fun startBleScanInternal() {
        stopScanInternal()
        discoveredDevices.clear()
        evalJs("window.__onAndroidBleScanStarted && window.__onAndroidBleScanStarted()")

        // 1) Also list bonded BLE/dual devices immediately
        try {
            bluetoothAdapter?.bondedDevices?.forEach { dev ->
                if (dev.type == BluetoothDevice.DEVICE_TYPE_LE || dev.type == BluetoothDevice.DEVICE_TYPE_DUAL) {
                    val addr = dev.address ?: return@forEach
                    val name = dev.name ?: ""
                    discoveredDevices[addr] = dev
                    emitFoundDevice(name, addr, 0, false)
                }
            }
        } catch (_: Exception) {
        }

        // 2) Active low-latency BLE scan
        bleScanner = bluetoothAdapter?.bluetoothLeScanner
        if (bleScanner == null) {
            notifyJsError("Không khởi động được bộ quét BLE — hãy tắt bật lại Bluetooth!")
            return
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val addr = dev.address ?: return
                val scanName = result.scanRecord?.deviceName
                val devName = try { dev.name } catch (_: Exception) { null }
                val name = when {
                    !scanName.isNullOrBlank() -> scanName
                    !devName.isNullOrBlank() -> devName
                    else -> ""
                }
                val hasNus = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true

                // Show all named devices, NUS devices, or strong-signal nearby BLE devices
                if (name.isEmpty() && !hasNus && result.rssi < -78) return

                discoveredDevices[addr] = dev
                emitFoundDevice(name, addr, result.rssi, hasNus)
            }

            override fun onScanFailed(errorCode: Int) {
                notifyJsError("Lỗi quét BLE (mã $errorCode) — thử bật Vị trí (GPS) và quét lại!")
            }
        }

        activeScanCallback = cb
        try {
            bleScanner?.startScan(null, settings, cb)
            isScanning = true
            notifyJsStatus("🔍 Đang quét thiết bị BLE (ESP32)...")
            mainHandler.removeCallbacks(scanTimeoutRunnable)
            mainHandler.postDelayed(scanTimeoutRunnable, 12000L)
        } catch (e: Exception) {
            notifyJsError("Không thể quét BLE: ${e.message}")
        }
    }

    private fun emitFoundDevice(name: String, addr: String, rssi: Int, hasNus: Boolean) {
        evalJs(
            "window.__onAndroidBleDeviceFound && window.__onAndroidBleDeviceFound(" +
                "${JSONObject.quote(name)}, ${JSONObject.quote(addr)}, $rssi, $hasNus)"
        )
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        if (isScanning && activeScanCallback != null) {
            try {
                bleScanner?.stopScan(activeScanCallback)
            } catch (_: Exception) {
            }
        }
        isScanning = false
        activeScanCallback = null
    }

    // ==================== SEQUENTIAL ROCK-SOLID GATT CONNECTION ====================
    @SuppressLint("MissingPermission")
    private fun connectToDeviceInternal(device: BluetoothDevice) {
        closeGattInternal()
        servicesDiscoveredStarted = false
        readyNotified = false
        notifyJsStatus("1/3 Đang mở kết nối GATT tới ${device.name ?: device.address}...")

        bluetoothGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(this, false, gattCallback)
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGattInternal() {
        mainHandler.removeCallbacks(mtuFallbackRunnable)
        mainHandler.removeCallbacks(cccdFallbackRunnable)
        writeQueue.clear()
        writeInProgress = false
        servicesDiscoveredStarted = false
        readyNotified = false
        rxChar = null
        txChar = null
        try {
            bluetoothGatt?.disconnect()
            bluetoothGatt?.close()
        } catch (_: Exception) {
        }
        bluetoothGatt = null
    }

    private fun refreshGattCache(gatt: BluetoothGatt): Boolean {
        return try {
            val refresh = gatt.javaClass.getMethod("refresh")
            (refresh.invoke(gatt) as? Boolean) ?: false
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeDiscoverServices(gatt: BluetoothGatt) {
        mainHandler.post {
            notifyJsStatus("2/3 Đang tìm dịch vụ Nordic UART...")
            if (!gatt.discoverServices()) {
                notifyJsError("Không gọi được discoverServices — thử kết nối lại!")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun finishConnectedReady(gatt: BluetoothGatt) {
        if (readyNotified) return
        readyNotified = true
        mainHandler.removeCallbacks(cccdFallbackRunnable)
        val devName = try { gatt.device?.name } catch (_: Exception) { null } ?: "Skun_BalanceBot"
        evalJs("window.__onAndroidBleConnected && window.__onAndroidBleConnected(${JSONObject.quote(devName)})")
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    connectRetryCount = 0
                    notifyJsStatus("1/3 Đã nối GATT — đang đàm phán MTU 247...")
                    // Wait 300ms for ESP32 BLE stack to settle, then request MTU cleanly BEFORE discoverServices
                    mainHandler.postDelayed({
                        val current = bluetoothGatt ?: return@postDelayed
                        val mtuRequested = try { current.requestMtu(247) } catch (_: Exception) { false }
                        if (!mtuRequested) {
                            servicesDiscoveredStarted = true
                            safeDiscoverServices(current)
                        } else {
                            // Fallback in case Android phone doesn't invoke onMtuChanged
                            mainHandler.postDelayed(mtuFallbackRunnable, 1200L)
                        }
                    }, 300L)
                } else {
                    val wasReady = readyNotified
                    closeGattInternal()

                    // Auto-retry on transient Android GATT error 133 / 8 / 22 during initial connect
                    val retryDev = targetDevice
                    if (!wasReady && retryDev != null && connectRetryCount < 2) {
                        connectRetryCount++
                        notifyJsStatus("⚠ Lỗi GATT ($status) — đang tự kết nối lại lần $connectRetryCount/2...")
                        mainHandler.postDelayed({
                            if (targetDevice != null) connectToDeviceInternal(retryDev)
                        }, 550L)
                    } else {
                        if (!wasReady && status != BluetoothGatt.GATT_SUCCESS) {
                            notifyJsError("Kết nối thất bại (GATT status $status). Hãy tắt bật nguồn xe và thử lại!")
                        }
                        evalJs("window.__onAndroidBleDisconnected && window.__onAndroidBleDisconnected()")
                    }
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            mainHandler.post {
                mainHandler.removeCallbacks(mtuFallbackRunnable)
                if (!servicesDiscoveredStarted) {
                    servicesDiscoveredStarted = true
                    mainHandler.postDelayed({ safeDiscoverServices(gatt) }, 150L)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    notifyJsError("Không đọc được danh sách dịch vụ BLE (status $status)")
                    closeGattInternal()
                    return@post
                }

                // 1) Look for exact Nordic UART Service
                var service = gatt.getService(SERVICE_UUID)
                var foundRx = service?.getCharacteristic(CHAR_RX_UUID)
                var foundTx = service?.getCharacteristic(CHAR_TX_UUID)

                // 2) Fallback: search across all services in case characteristics exist under another wrapper
                if (foundRx == null || foundTx == null) {
                    for (svc in gatt.services) {
                        for (ch in svc.characteristics) {
                            if (ch.uuid == CHAR_RX_UUID) foundRx = ch
                            if (ch.uuid == CHAR_TX_UUID) foundTx = ch
                        }
                    }
                }

                // 3) If still missing, clear Android's stale GATT cache once and re-discover!
                if (foundRx == null || foundTx == null) {
                    if (!cacheRefreshedOnce) {
                        cacheRefreshedOnce = true
                        notifyJsStatus("🔄 Đang làm mới bộ nhớ đệm GATT trên điện thoại...")
                        refreshGattCache(gatt)
                        mainHandler.postDelayed({ safeDiscoverServices(gatt) }, 450L)
                        return@post
                    }
                    val svcList = gatt.services.joinToString(", ") { it.uuid.toString().take(8) }
                    notifyJsError("Thiết bị này không có dịch vụ UART ESP32! (Services: $svcList)")
                    closeGattInternal()
                    return@post
                }

                rxChar = foundRx
                txChar = foundTx

                // 4) Enable notifications strictly BEFORE telling JS we are ready!
                notifyJsStatus("3/3 Đang bật kênh nhận dữ liệu từ xe...")
                gatt.setCharacteristicNotification(foundTx, true)
                val cccd = foundTx.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    val useIndicate = (foundTx.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0 &&
                        (foundTx.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                    val enableVal = if (useIndicate) {
                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    } else {
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    }

                    val started = try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            gatt.writeDescriptor(cccd, enableVal) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                        } else {
                            @Suppress("DEPRECATION")
                            cccd.value = enableVal
                            @Suppress("DEPRECATION")
                            gatt.writeDescriptor(cccd)
                        }
                    } catch (_: Exception) {
                        false
                    }

                    if (started) {
                        // Wait for onDescriptorWrite; fallback after 1500ms if stack omits callback
                        mainHandler.postDelayed(cccdFallbackRunnable, 1500L)
                    } else {
                        mainHandler.postDelayed({ finishConnectedReady(gatt) }, 250L)
                    }
                } else {
                    finishConnectedReady(gatt)
                }
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            mainHandler.post {
                if (descriptor.uuid == CCCD_UUID) {
                    finishConnectedReady(gatt)
                }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == CHAR_TX_UUID) {
                val text = String(value, Charsets.UTF_8)
                evalJs("window.__onAndroidBleData && window.__onAndroidBleData(${JSONObject.quote(text)})")
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && characteristic.uuid == CHAR_TX_UUID) {
                @Suppress("DEPRECATION")
                val bytes = characteristic.value ?: return
                val text = String(bytes, Charsets.UTF_8)
                evalJs("window.__onAndroidBleData && window.__onAndroidBleData(${JSONObject.quote(text)})")
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            mainHandler.post {
                writeInProgress = false
                drainWriteQueue()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun drainWriteQueue() {
        if (writeInProgress || !readyNotified) return
        val gatt = bluetoothGatt ?: return
        val ch = rxChar ?: return
        val payload = writeQueue.poll() ?: return

        writeInProgress = true
        val supportsNoResp = (ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        val writeType = if (supportsNoResp) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        val ok = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(ch, payload, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = writeType
                @Suppress("DEPRECATION")
                ch.value = payload
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(ch)
            }
        } catch (_: Exception) {
            false
        }

        if (!ok) {
            writeInProgress = false
            mainHandler.postDelayed({ drainWriteQueue() }, 40L)
        } else {
            // Watchdog unlock in case a phone skips onCharacteristicWrite on WRITE_NO_RESPONSE
            mainHandler.postDelayed({
                if (writeInProgress) {
                    writeInProgress = false
                    drainWriteQueue()
                }
            }, if (supportsNoResp) 45L else 250L)
        }
    }
}
