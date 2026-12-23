package com.skun.lqrstudio

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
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
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

class MainActivity : AppCompatActivity() {

    companion object {
        private val SERVICE_UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        private val CHAR_RX_UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        private val CHAR_TX_UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val REQ_PERMISSIONS = 1001
        private const val REQ_ENABLE_BT = 1002
    }

    private lateinit var webView: WebView
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null
    private var bluetoothGatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var txChar: BluetoothGattCharacteristic? = null

    private var isScanning = false
    private var writeInProgress = false
    private val writeQueue = ConcurrentLinkedQueue<ByteArray>()
    private var lastBackPressMs = 0L

    private val discoveredDevices = LinkedHashMap<String, BluetoothDevice>()
    private var deviceListAdapter: ArrayAdapter<String>? = null
    private var scanDialog: AlertDialog? = null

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
            Toast.makeText(this, "Nhấn Back lần nữa để thoát SKUN LQR Studio", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        stopScan()
        closeGatt()
        super.onDestroy()
    }

    // ==================== JS <-> ANDROID BLE BRIDGE ====================
    inner class BleJsBridge {
        @JavascriptInterface
        fun isAvailable(): Boolean = true

        @JavascriptInterface
        fun scanAndConnect() {
            mainHandler.post { checkPermissionsAndScan() }
        }

        @JavascriptInterface
        fun disconnect() {
            mainHandler.post {
                stopScan()
                closeGatt()
                evalJs("window.__onAndroidBleDisconnected && window.__onAndroidBleDisconnected()")
            }
        }

        @JavascriptInterface
        fun send(data: String) {
            val bytes = data.toByteArray(Charsets.UTF_8)
            // Keep queue tight for real-time 60ms joystick drive packets
            if (data.startsWith("M:") && writeQueue.size > 2) {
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

    private fun notifyJsError(msg: String) {
        evalJs("window.__onAndroidBleError && window.__onAndroidBleError(${JSONObject.quote(msg)})")
    }

    // ==================== PERMISSIONS & SCANNING ====================
    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    private fun checkPermissionsAndScan() {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            notifyJsError("Thiết bị không có Bluetooth!")
            return
        }
        if (!hasAllPermissions()) {
            ActivityCompat.requestPermissions(this, requiredPermissions(), REQ_PERMISSIONS)
            return
        }
        if (!adapter.isEnabled) {
            try {
                startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT)
            } catch (e: Exception) {
                notifyJsError("Hãy bật Bluetooth trên điện thoại trước!")
            }
            return
        }
        startBleScanDialog()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                checkPermissionsAndScan()
            } else {
                notifyJsError("Cần cấp quyền Bluetooth để kết nối xe ESP32!")
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_ENABLE_BT && bluetoothAdapter?.isEnabled == true) {
            startBleScanDialog()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScanDialog() {
        stopScan()
        discoveredDevices.clear()

        val labels = ArrayList<String>()
        val addresses = ArrayList<String>()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        deviceListAdapter = adapter

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("📡 Chọn xe SKUN BLE (ESP32)")
            .setAdapter(adapter) { _, which ->
                if (which in addresses.indices) {
                    val dev = discoveredDevices[addresses[which]]
                    stopScan()
                    if (dev != null) connectToDevice(dev)
                }
            }
            .setNegativeButton("Đóng") { _, _ -> stopScan() }
            .setOnCancelListener { stopScan() }
            .create()

        scanDialog = dialog
        dialog.show()

        bleScanner = bluetoothAdapter?.bluetoothLeScanner
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val addr = dev.address ?: return
                val name = result.scanRecord?.deviceName ?: dev.name
                val hasNus = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true

                if (name.isNullOrBlank() && !hasNus) return
                if (discoveredDevices.containsKey(addr)) return

                discoveredDevices[addr] = dev
                val displayName = name ?: "Skun_BalanceBot"
                val tag = if (displayName.contains("Skun", ignoreCase = true) || hasNus) "⚡ " else ""
                val entry = "$tag$displayName\n$addr (${result.rssi} dBm)"

                mainHandler.post {
                    // Put Skun / NUS devices at the top of the picker
                    if (tag.isNotEmpty()) {
                        addresses.add(0, addr)
                        labels.add(0, entry)
                    } else {
                        addresses.add(addr)
                        labels.add(entry)
                    }
                    adapter.notifyDataSetChanged()
                }
            }

            override fun onScanFailed(errorCode: Int) {
                notifyJsError("Lỗi quét BLE (code $errorCode)")
            }
        }

        activeScanCallback = cb
        try {
            bleScanner?.startScan(null, settings, cb)
            isScanning = true
            mainHandler.postDelayed({ stopScan() }, 12000L)
        } catch (e: Exception) {
            notifyJsError("Không thể quét BLE: ${e.message}")
        }
    }

    private var activeScanCallback: ScanCallback? = null

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        if (isScanning && activeScanCallback != null) {
            try {
                bleScanner?.stopScan(activeScanCallback)
            } catch (_: Exception) {
            }
        }
        isScanning = false
        activeScanCallback = null
    }

    // ==================== GATT CLIENT & NUS TELEMETRY ====================
    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        closeGatt()
        scanDialog?.dismiss()
        bluetoothGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            device.connectGatt(this, false, gattCallback)
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        writeQueue.clear()
        writeInProgress = false
        rxChar = null
        txChar = null
        try {
            bluetoothGatt?.disconnect()
            bluetoothGatt?.close()
        } catch (_: Exception) {
        }
        bluetoothGatt = null
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gatt.requestMtu(247)
                mainHandler.postDelayed({ gatt.discoverServices() }, 250L)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                closeGatt()
                evalJs("window.__onAndroidBleDisconnected && window.__onAndroidBleDisconnected()")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                notifyJsError("Không đọc được dịch vụ BLE (status $status)")
                return
            }
            val service = gatt.getService(SERVICE_UUID)
            if (service == null) {
                notifyJsError("Thiết bị này không có Nordic UART Service!")
                closeGatt()
                return
            }
            rxChar = service.getCharacteristic(CHAR_RX_UUID)
            txChar = service.getCharacteristic(CHAR_TX_UUID)

            val tx = txChar
            if (tx != null) {
                gatt.setCharacteristicNotification(tx, true)
                val cccd = tx.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                }
            }

            val devName = gatt.device?.name ?: "Skun_BalanceBot"
            evalJs("window.__onAndroidBleConnected && window.__onAndroidBleConnected(${JSONObject.quote(devName)})")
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
            writeInProgress = false
            mainHandler.post { drainWriteQueue() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun drainWriteQueue() {
        if (writeInProgress) return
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
        } else if (supportsNoResp) {
            // Safety unlock in case a device skips callback on WRITE_NO_RESPONSE
            mainHandler.postDelayed({
                if (writeInProgress) {
                    writeInProgress = false
                    drainWriteQueue()
                }
            }, 25L)
        }
    }
}
