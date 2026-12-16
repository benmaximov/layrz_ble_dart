 @file:Suppress("DEPRECATION", "SpellCheckingInspection", "MissingPermission")

package com.layrz.layrz_ble


import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.os.ParcelUuid
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.BroadcastReceiver
import android.content.Context
import android.bluetooth.BluetoothStatusCodes

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ActivityCompat
import androidx.core.app.ActivityCompat.startActivityForResult
import androidx.core.util.keyIterator
import io.flutter.Log
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import io.flutter.plugin.common.PluginRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

class LayrzBlePlugin : FlutterPlugin, MethodCallHandler, ActivityAware,
    PluginRegistry.ActivityResultListener {

    private lateinit var channel: MethodChannel

    private lateinit var context: android.content.Context
    private var bluetooth: BluetoothManager? = null

    private var activity: Activity? = null

    private var startScanResult: Result? = null
    private var stopScanResult: Result? = null
    private var connectResult: Result? = null
    private var bondResult: Result? = null
    private var discoverServicesResult: Result? = null
    private var setMtuResult: Result? = null
    private var writeCharacteristicResult: Result? = null
    private var readCharacteristicResult: Result? = null
    private var startNotifyResult: Result? = null
    private var stopNotifyResult: Result? = null

    private var coroutine: Job? = null

    private var writeTimeoutJob: Job? = null

    // GATT operation queue – serializes read/write/mtu/descriptor operations
    private val gattQueue = GattQueue(TAG)
    private var gattCompletion: GattQueue.GattCompletion? = null

    // Bluetooth device connection
    private var filteredMacAddress: String? = null
    private val devices: HashMap<String, android.bluetooth.BluetoothDevice> = HashMap()
    private var searchingMacAddress: String? = null
    private var gatt: BluetoothGatt? = null
    private var connectedDevice: android.bluetooth.BluetoothDevice? = null

    private var isScanning = false

    /** ScanSettings scan mode requested by the app (default BALANCED). */
    private var scanMode = ScanSettings.SCAN_MODE_BALANCED

    /** Hardware scan filters requested by the app (OR-ed); empty = none. */
    private var scanFilters: List<ScanFilter> = emptyList()

    // Android demotes unfiltered scans that run too long to "opportunistic"
    // (results only when another app scans): 30 min on older versions,
    // ~10 min on newer ones (seen on Android 15: "Moving unfiltered scan
    // client to opportunistic scan" after 10 min). Restarting resets the
    // timer; the gap is a few ms.
    private val scanRestartMs = 5L * 60 * 1000
    private val scanHandler = Handler(Looper.getMainLooper())
    private val scanRestart: Runnable = object : Runnable {
        override fun run() {
            if (!isScanning) return
            Log.d(TAG, "Restarting scan (Android scan time limit)")
            try {
                bluetooth?.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
            } catch (e: Exception) {
                Log.d(TAG, "stopScan before restart failed: $e")
            }
            startLeScan()
        }
    }

    /**
     * Starts the scan with [scanMode] (BALANCED by default; LOW_LATENCY =
     * continuous listening), every advertisement reported immediately (ALL_MATCHES, no
     * batching, aggressive matching) and, on Android 8+, extended
     * advertisements on all supported PHYs (incl. Coded PHY / long range).
     */
    @SuppressLint("MissingPermission")
    private fun startLeScan() {
        val adapter = bluetooth!!.adapter
        val builder = ScanSettings.Builder()
            .setScanMode(scanMode)
            .setReportDelay(0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            builder.setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            adapter.isLeExtendedAdvertisingSupported
        ) {
            builder.setLegacy(false)
                .setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
        }
        Log.d(
            TAG,
            "startLeScan: mode=$scanMode, filters=${scanFilters.size}" +
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ", extAdv=${adapter.isLeExtendedAdvertisingSupported}" +
                        ", codedPhy=${adapter.isLeCodedPhySupported}"
                else ""
        )
        // Filters run in the controller: unrelated advertisements never
        // reach the (main-thread) callback.
        adapter.bluetoothLeScanner.startScan(
            scanFilters.ifEmpty { null },
            builder.build(),
            scanCallback
        )
        isScanning = true
        lastOperation = LastOperation.SCAN
        scanHandler.removeCallbacks(scanRestart)
        scanHandler.postDelayed(scanRestart, scanRestartMs)
    }

    private fun stopLeScan() {
        scanHandler.removeCallbacks(scanRestart)
        isScanning = false
        try {
            bluetooth?.adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (e: Exception) {
            Log.d(TAG, "stopScan failed: $e")
        }
    }
    private var lastOperation: LastOperation? = null
    private var currentNotifications: MutableList<String> = mutableListOf()
    private var servicesAndCharacteristics: MutableMap<String, BleService> = mutableMapOf()

    private val scanCallback: ScanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            super.onScanResult(callbackType, result)
            val scanRecord = result?.scanRecord
            if (result == null) {
                Log.d(TAG, "No result")
                return
            }

            val device = result.device
            val macAddress = device.address.uppercase()

            if (filteredMacAddress != null && macAddress != filteredMacAddress) {
//                Log.d(TAG, "Filter applied and mac address does not match - $macAddress - $filteredMacAddress")
                return
            }

            val name = scanRecord?.deviceName ?: device.name ?: "Unknown"
            val rssi = result.rssi
            val rec = result.scanRecord

            val rawManufacturerData = rec?.manufacturerSpecificData
            val manufacturerData = mutableListOf<Map<String, Any>>()

            if (rawManufacturerData != null) {
                for (key in rawManufacturerData.keyIterator()) {
                    val data = rawManufacturerData.get(key)
                    if (data != null) {
                        manufacturerData.add(
                            mapOf<String, Any>(
                                "companyId" to key,
                                "data" to data
                            )
                        )
                    }
                }
            }

            val serviceData = mutableListOf<Map<String, Any>>()
            for ((uuid, data) in rec?.serviceData ?: emptyMap()) {
                if (uuid == null) continue
                serviceData.add(
                    mapOf(
                        "uuid" to castServiceUuid(uuid.uuid),
                        "data" to data
                    )
                )
            }

            var txPower: Int? = scanRecord?.txPowerLevel
            if (txPower == Int.MIN_VALUE) {
                txPower = null
            }

            var isBonded = device.getBondState() == BluetoothDevice.BOND_BONDED

            channel.invokeMethod(
                "onScan",
                mapOf(
                    "name" to name,
                    "macAddress" to macAddress,
                    "rssi" to rssi,
                    "manufacturerData" to manufacturerData,
                    "serviceData" to serviceData,
                    "txPower" to txPower,
                    "isBonded" to isBonded
                )
            )

            devices[macAddress] = device
        }

        override fun onScanFailed(errorCode: Int) {
            super.onScanFailed(errorCode)
            // e.g. 2 = registration failed (too many starts in 30 s)
            Log.e(TAG, "onScanFailed: $errorCode")
            isScanning = false
            scanHandler.removeCallbacks(scanRestart)
            Handler(Looper.getMainLooper()).post {
                channel.invokeMethod("onEvent", "SCAN_STOPPED")
            }
        }
    }

    private val gattCallback = object : android.bluetooth.BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(
            gatt: BluetoothGatt?,
            status: Int,
            newState: Int
        ) {
            super.onConnectionStateChange(gatt, status, newState)

            Log.d(TAG, "onConnectionStateChange: status=$status newState=$newState lastOp=$lastOperation cbGatt=${gatt.hashCode()} curGatt=${this@LayrzBlePlugin.gatt.hashCode()} dev=${connectedDevice?.address} connectPending=${connectResult != null}")

            if (connectedDevice == null) {
                Log.d(TAG, "onConnectionStateChange: ignored (no connectedDevice)")
                return
            }
            if (gatt == null) return

            // Ignore callbacks from a previous, stale BluetoothGatt instance.
            // connect() creates a NEW BluetoothGatt each attempt; late callbacks
            // from the old one must not tear down or fail the current session.
            if (gatt !== this@LayrzBlePlugin.gatt) {
                Log.d(TAG, "onConnectionStateChange: STALE gatt callback ignored (cb=${gatt.hashCode()} current=${this@LayrzBlePlugin.gatt.hashCode()})")
                try { gatt.close() } catch (e: Exception) { Log.d(TAG, "stale gatt close error: ${e.message}") }
                return
            }

            when (newState) {
                android.bluetooth.BluetoothProfile.STATE_CONNECTED -> {
                    connectedDevice = gatt.device
                    servicesAndCharacteristics.clear()
                    Log.d(TAG, "Connected to ${connectedDevice!!.address}, discovering services")
                    val discoverStarted = gatt.discoverServices()
                    Log.d(TAG, "discoverServices() returned $discoverStarted")
                }
                android.bluetooth.BluetoothProfile.STATE_CONNECTING -> {
                    // Transient state during connection establishment — no action.
                    Log.d(TAG, "onConnectionStateChange: CONNECTING (transient)")
                }
                else -> {
                    // STATE_DISCONNECTED / STATE_DISCONNECTING / connect failure.
                    // ALWAYS tear down and notify Dart — regardless of
                    // lastOperation. Previously a disconnect arriving while
                    // lastOperation == CONNECT (right after connect, before the
                    // first read) was silently swallowed: no cleanup, no event,
                    // and every subsequent read ran against a dead gatt.
                    Log.d(TAG, "GATT link down: newState=$newState status=$status connectPending=${connectResult != null}")
                    teardownGatt("link down")
                }
            }

            coroutine?.cancel()
            coroutine = null
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            super.onServicesDiscovered(gatt, status)
            Log.d(TAG, "onServicesDiscovered: status=$status lastOp=$lastOperation cbGatt=${gatt.hashCode()} curGatt=${this@LayrzBlePlugin.gatt.hashCode()} connectPending=${connectResult != null}")
            if (connectedDevice == null) {
                Log.d(TAG, "onServicesDiscovered: ignored (no connectedDevice)")
                return
            }
            if (gatt == null) return
            if (gatt !== this@LayrzBlePlugin.gatt) {
                Log.d(TAG, "onServicesDiscovered: STALE gatt callback ignored")
                return
            }
            if (lastOperation != LastOperation.CONNECT) {
                Log.d(TAG, "onServicesDiscovered: ignored (lastOp=$lastOperation)")
                return
            }

            if (status == BluetoothGatt.GATT_SUCCESS) {


                for (service in gatt.services) {

                    Log.d(TAG, "Service ${service.uuid}")

                    val characteristics = mutableListOf<BleCharacteristic>()
                    for (characteristic in service.characteristics) {
                        val properties = characteristic.properties
                        val propertyList: MutableList<String> = mutableListOf()

                        if (properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) {
                            propertyList.add("READ")
                        }
                        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
                            propertyList.add("WRITE")
                        }
                        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
                            propertyList.add("WRITE_WO_RSP")
                        }
                        if (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
                            propertyList.add("NOTIFY")
                        }
                        if (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
                            propertyList.add("INDICATE")
                        }
                        if (properties and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE != 0) {
                            propertyList.add("AUTH_SIGN_WRITES")
                        }
                        if (properties and BluetoothGattCharacteristic.PROPERTY_BROADCAST != 0) {
                            propertyList.add("BROADCAST")
                        }
                        if (properties and BluetoothGattCharacteristic.PROPERTY_EXTENDED_PROPS != 0) {
                            propertyList.add("EXTENDED_PROP")
                        }

                        characteristics.add(
                            BleCharacteristic(
                                characteristic = characteristic,
                                uuid = standarizeUuid(characteristic.uuid),
                                properties = propertyList
                            )
                        )
                    }

                    servicesAndCharacteristics[standarizeUuid(service.uuid)] = BleService(
                        service = service,
                        uuid = standarizeUuid(service.uuid),
                        characteristics = characteristics
                    )
                }

                Log.d(TAG, "Services discovered")
                connectResult?.success(true)
                connectResult = null
            } else {
                Log.d(TAG, "Discover services failed")
                connectResult?.success(false)
                connectResult = null
            }
            coroutine?.cancel()
            coroutine = null
        }

        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            super.onMtuChanged(gatt, mtu, status)

            Handler(Looper.getMainLooper()).post {
                if (gatt !== this@LayrzBlePlugin.gatt) {
                    Log.d(TAG, "onMtuChanged: STALE gatt callback ignored")
                    return@post
                }
                if (lastOperation != LastOperation.SET_MTU) return@post

                if (status == BluetoothGatt.GATT_SUCCESS) {
                    setMtuResult?.success(mtu)
                } else {
                    Log.d(TAG, "MTU change failed")
                    setMtuResult?.success(null)
                }

                setMtuResult = null
                coroutine?.cancel()
                gattCompletion?.done()
                gattCompletion = null
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt?,
            characteristic: BluetoothGattCharacteristic?,
            status: Int
        ) {
            super.onCharacteristicWrite(gatt, characteristic, status)

            Handler(Looper.getMainLooper()).post {
                if (gatt !== this@LayrzBlePlugin.gatt) {
                    Log.d(TAG, "onCharacteristicWrite: STALE gatt callback ignored")
                    return@post
                }
                if (lastOperation != LastOperation.WRITE_CHARACTERISTIC) return@post
                
                writeTimeoutJob?.cancel()
                writeTimeoutJob = null

                if (status == BluetoothGatt.GATT_SUCCESS) {
                    Log.d(TAG, "Write successful")
                    writeCharacteristicResult?.success(0)
                } else {
                    Log.d(TAG, "Characteristic write failed ${status}")
                    writeCharacteristicResult?.success(status)                
                }

                writeCharacteristicResult = null
                gattCompletion?.done()
                gattCompletion = null
            }          
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            super.onDescriptorWrite(gatt, descriptor, status)
            Handler(Looper.getMainLooper()).post {
                if (gatt !== this@LayrzBlePlugin.gatt) {
                    Log.d(TAG, "onDescriptorWrite: STALE gatt callback ignored")
                    return@post
                }
                Log.d(TAG, "onDescriptorWrite: descriptor=${descriptor.uuid} char=${descriptor.characteristic.uuid} status=$status")
                // Signal the queue that the descriptor write (from startNotify) is done
                gattCompletion?.done()
                gattCompletion = null
            }
        }

        // API 33+ callback — value is passed directly (preferred)
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            Handler(Looper.getMainLooper()).post {
                Log.d(TAG, "onCharacteristicRead(API33): uuid=${characteristic.uuid} status=$status lastOp=$lastOperation")

                if (gatt !== this@LayrzBlePlugin.gatt) {
                    Log.d(TAG, "onCharacteristicRead(API33): STALE gatt callback ignored")
                    return@post
                }

                if (lastOperation != LastOperation.READ_CHARACTERISTIC) {
                    Log.d(TAG, "onCharacteristicRead(API33): IGNORED - lastOperation is $lastOperation")
                    return@post
                }

                if (readCharacteristicResult == null) {
                    Log.d(TAG, "onCharacteristicRead(API33): result already consumed (timeout?)")
                    return@post
                }

                if (status == BluetoothGatt.GATT_SUCCESS) {
                    Log.d(TAG, "onCharacteristicRead(API33): SUCCESS - ${value.size} bytes")
                    readCharacteristicResult?.success(value)
                } else {
                    Log.d(TAG, "onCharacteristicRead(API33): FAILED - GATT status=$status")
                    readCharacteristicResult?.success(null)
                }

                readCharacteristicResult = null
                coroutine?.cancel()
                coroutine = null
                gattCompletion?.done()
                gattCompletion = null
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            super.onCharacteristicRead(gatt, characteristic, status)

            Handler(Looper.getMainLooper()).post {
                Log.d(TAG, "onCharacteristicRead(legacy): uuid=${characteristic.uuid} status=$status lastOp=$lastOperation")

                if (gatt !== this@LayrzBlePlugin.gatt) {
                    Log.d(TAG, "onCharacteristicRead(legacy): STALE gatt callback ignored")
                    return@post
                }

                if (lastOperation != LastOperation.READ_CHARACTERISTIC) {
                    Log.d(TAG, "onCharacteristicRead(legacy): IGNORED - lastOperation is $lastOperation")
                    return@post
                }

                if (readCharacteristicResult == null) {
                    Log.d(TAG, "onCharacteristicRead(legacy): result already consumed (timeout?)")
                    return@post
                }

                if (status == BluetoothGatt.GATT_SUCCESS) {
                    val value = characteristic.value
                    Log.d(TAG, "onCharacteristicRead(legacy): SUCCESS - ${value?.size ?: 0} bytes")
                    readCharacteristicResult?.success(value)
                } else {
                    Log.d(TAG, "onCharacteristicRead(legacy): FAILED - GATT status=$status")
                    readCharacteristicResult?.success(null)
                }

                readCharacteristicResult = null
                coroutine?.cancel()
                coroutine = null
                gattCompletion?.done()
                gattCompletion = null
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            super.onCharacteristicChanged(gatt, characteristic)
            Log.d(
                TAG,
                "onCharacteristicChanged ${characteristic.uuid} - ${characteristic.value.size}"
            )

            Handler(Looper.getMainLooper()).post {
                if (gatt !== this@LayrzBlePlugin.gatt) {
                    Log.d(TAG, "onCharacteristicChanged: STALE gatt callback ignored")
                    return@post
                }
                channel.invokeMethod(
                    "onNotify",
                    mapOf(
                        "serviceUuid" to characteristic.service.uuid.toString().uppercase().trim(),
                        "characteristicUuid" to characteristic.uuid.toString().uppercase().trim(),
                        "value" to characteristic.value
                    )
                )
            }
        }
    }

    override fun onDetachedFromActivity() {
        Log.d(TAG, "onDetachedFromActivity")
        activity = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        Log.d(TAG, "onAttachedToActivity")
        activity = binding.activity

    }

    override fun onDetachedFromActivityForConfigChanges() {
        Log.d(TAG, "onDetachedFromActivityForConfigChanges")
        activity = null
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        Log.d(TAG, "onReattachedToActivityForConfigChanges")
        activity = binding.activity
    }


    companion object {
        private const val TAG = "LayrzBlePlugin/Android"
        private const val REQUEST_ENABLE_BT = 20040831
        /* How long a write the stack rejects as busy is retried. */
        private const val WRITE_BUSY_RETRY_MS = 2000L
        /* writeCharacteristic result when there is no link or it is lost
         * mid-write (bleWriteDisconnected on the Dart side). */
        private const val WRITE_DISCONNECTED = -3
        val CCD_CHARACTERISTIC: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    override fun onAttachedToEngine(flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {

        channel = MethodChannel(flutterPluginBinding.binaryMessenger, "com.layrz.ble")
        channel.setMethodCallHandler(this)

        context = flutterPluginBinding.applicationContext

        Log.d(TAG, "Creating intent filter")
        val filterAdapter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        context.registerReceiver(mBondStateReceiver, filterAdapter)
        Log.d(TAG, "Intent filter registered")
    }

    private val mBondStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {

            if (lastOperation != LastOperation.BONDING
                && lastOperation != LastOperation.UNBONDING) return

            val device = intent?.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            val bondState = intent?.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)

            Log.d(TAG, "bond state changed ${device} ${bondState}")

            if (bondResult == null)
                return

            if (lastOperation == LastOperation.BONDING)
            {
                if (bondState == BluetoothDevice.BOND_BONDED)
                {
                    bondResult?.success(true)
                    bondResult = null
                }
                else if (bondState != BluetoothDevice.BOND_BONDING)
                {
                    bondResult?.success(false)
                    bondResult = null
                }
            }
            else 
            {
                if (bondState == BluetoothDevice.BOND_NONE)
                {
                    bondResult?.success(true)
                    bondResult = null
                }
                else {
                    bondResult?.success(false)
                    bondResult = null
                }
            }

        }
    }


    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {

        channel.setMethodCallHandler(null)

        context.unregisterReceiver(mBondStateReceiver)

    }

    override fun onMethodCall(call: MethodCall, result: Result) {
        Log.d(TAG, "Method call: ${call.method}")

        when (call.method) {
            "checkCapabilities" -> checkCapabilities(result = result)
            "startScan" -> startScan(call = call, result = result)
            "stopScan" -> stopScan(result = result)
            "connect" -> connect(call = call, result = result)
            "isBonded" -> isBonded(call = call, result = result)
            "pair" -> pair(call = call, result = result)
            "unpair" -> unpair(call = call, result = result)
            "disconnect" -> disconnect(result = result)
            "discoverServices" -> discoverServices(result = result)
            "setMtu" -> setMtu(call = call, result = result)
            "requestConnectionPriority" -> requestConnectionPriority(call = call, result = result)
            "writeCharacteristic" -> writeCharacteristic(call = call, result = result)
            "readCharacteristic" -> readCharacteristic(call = call, result = result)
            "startNotify" -> startNotify(call = call, result = result)
            "stopNotify" -> stopNotify(call = call, result = result)
            else -> result.notImplemented()
        }
    }

    /* Validates the capabilities of the BLE */
    private fun checkCapabilities(result: Result) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val location = ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            val bluetooth = ActivityCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH
            ) == PackageManager.PERMISSION_GRANTED

            val bluetoothAdminOrScan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_SCAN
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_ADMIN
                ) == PackageManager.PERMISSION_GRANTED
            }

            val bluetoothConnect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }

            result.success(
                mapOf(
                    "locationPermission" to location,
                    "bluetoothPermission" to bluetooth,
                    "bluetoothAdminOrScanPermission" to bluetoothAdminOrScan,
                    "bluetoothConnectPermission" to bluetoothConnect
                )
            )
        } else {
            result.success(null)
        }
    }

    /* Starts the scanning */
    private fun startScan(call: MethodCall, result: Result) {
        @SuppressLint("MissingPermission")
        if (isScanning) stopLeScan()

        scanMode = when (call.argument<Int>("scanMode")) {
            0 -> ScanSettings.SCAN_MODE_LOW_POWER
            2 -> ScanSettings.SCAN_MODE_LOW_LATENCY
            else -> ScanSettings.SCAN_MODE_BALANCED
        }

        val filters = mutableListOf<ScanFilter>()
        for (uuid16 in call.argument<List<Int>>("serviceDataUuids") ?: emptyList()) {
            val uuid = ParcelUuid.fromString(
                String.format("0000%04x-0000-1000-8000-00805f9b34fb", uuid16 and 0xFFFF)
            )
            filters.add(ScanFilter.Builder().setServiceData(uuid, ByteArray(0)).build())
        }
        for (id in call.argument<List<Int>>("manufacturerIds") ?: emptyList()) {
            filters.add(ScanFilter.Builder().setManufacturerData(id, ByteArray(0)).build())
        }
        scanFilters = filters

        filteredMacAddress = call.argument<String>("macAddress")
        if (filteredMacAddress != null) {
            Log.d(TAG, "Filtering by macAddress: $filteredMacAddress")
            filteredMacAddress = filteredMacAddress!!.uppercase()
        }

        val ok =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val scanOk = ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                    PackageManager.PERMISSION_GRANTED
                val connectOk = ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
                scanOk && connectOk
            } else {
                // Android 6–11: scanning requires location runtime permission
                ActivityCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
            }

        if (!ok) {
            Log.d(TAG, "Missing required BLE permissions for this Android version")
            result.success(false)
            return
        }

        if (bluetooth == null) {
            Log.d(TAG, "Bluetooth is null, initializing")
            bluetooth = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                context.getSystemService(BluetoothManager::class.java)
            } else {
                context.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as BluetoothManager
            }
        }

        val adapter = bluetooth!!.adapter

        if (!adapter.isEnabled) {
            Log.d(TAG, "Bluetooth is not enabled, requesting to enable")
            val btEnableIntent = Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
            startActivityForResult(activity!!, btEnableIntent, REQUEST_ENABLE_BT, null)
            startScanResult = result
        } else {
            Log.d(TAG, "Bluetooth is enabled, starting scan")
            startLeScan()
            result.success(true)
            startScanResult = null
        }
    }

    /* Stops the scanning */
    private fun stopScan(result: Result) {
        if (!isScanning) {
            Log.d(TAG, "Not scanning")
            result.success(true)
            stopScanResult = null
            return
        }

        // Stopping needs no extra permission check: we only get here after a
        // successful start (the old check used permissions that are
        // maxSdkVersion 30 and so always failed on Android 12+).

        if (bluetooth == null) {
            Log.d(TAG, "Bluetooth is null, initializing")
            bluetooth =
                context.getSystemService(android.content.Context.BLUETOOTH_SERVICE) as BluetoothManager
        }

        Log.d(TAG, "Stopping scan")
        stopLeScan()
        result.success(true)
        stopScanResult = null
        filteredMacAddress = null
    }


    /* Read-only query: must not touch the connect state. It runs from the
     * scan listener at any time, also while a connect is pending, and clearing
     * connectResult there left that connect future unanswered for good. */
    private fun isBonded(call: MethodCall, result: Result) {
        val mac = call.arguments as String?
        if (mac == null) {
            Log.d(TAG, "isBonded: no macAddress provided")
            result.success(false)
            return
        }

        val dev = devices[mac]
        if (dev == null) {
            Log.d(TAG, "isBonded: device not found")
            result.success(false)
            return
        }

        result.success(dev.getBondState() == BluetoothDevice.BOND_BONDED)
    }

    /* Connects to a BLE device */
    @SuppressLint("MissingPermission")
    private fun connect(call: MethodCall, result: Result) {
        searchingMacAddress = call.arguments as String?

        if (searchingMacAddress == null) {
            Log.d(TAG, "No macAddress provided")
            result.success(false)
            connectResult = null
            return
        }

        if (!devices.containsKey(searchingMacAddress!!)) {
            Log.d(TAG, "Device not found")
            result.success(false)
            connectResult = null
            return
        }

        /*if (isScanning) {
            isScanning = false
            eventsChannel.invokeMethod("onEvent", "SCAN_STOPPED")
            bluetooth!!.adapter.bluetoothLeScanner.stopScan(scanCallback)
        }*/

        connectedDevice = devices[searchingMacAddress!!]!!
        Log.d(TAG, "connect: connecting to $searchingMacAddress (isScanning=$isScanning)")
        connectResult = result
        lastOperation = LastOperation.CONNECT
        gatt = connectedDevice!!.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        Log.d(TAG, "connect: created gatt=${gatt.hashCode()} transport=LE autoConnect=false")
    }

    /* Disconnects from a BLE device */
    @SuppressLint("MissingPermission")
    private fun disconnect(result: Result) {
        if (gatt == null) {
            Log.d(TAG, "disconnect: no device connected (gatt is null)")
            result.success(false)
            return
        }

        // close() unregisters the callback, so onConnectionStateChange never
        // runs its teardown for a manual disconnect; do it here.
        teardownGatt("manual disconnect")
        result.success(true)
    }

    /* Full teardown of the current connection, for both a lost link and a
     * manual disconnect. Fails every pending operation so the Dart futures
     * complete at once instead of at their timeout, and reports DISCONNECTED. */
    @SuppressLint("MissingPermission")
    private fun teardownGatt(reason: String) {
        val g = gatt ?: return
        Log.d(TAG, "teardown ($reason): gatt=${g.hashCode()}")

        // Clearing gatt first stops the busy-write retry loop and any use of
        // the closed instance.
        gatt = null
        connectedDevice = null
        gattQueue.clear()
        // Release the in-flight operation, so its queue slot does not linger
        // until the 60 s safety timeout and then run alongside a new one.
        gattCompletion?.done()
        gattCompletion = null
        currentNotifications.clear()
        servicesAndCharacteristics.clear()
        writeTimeoutJob?.cancel()
        writeTimeoutJob = null
        coroutine?.cancel()
        coroutine = null
        try { g.disconnect() } catch (_: Exception) {}
        try { g.close() } catch (_: Exception) {}

        Handler(Looper.getMainLooper()).post {
            connectResult?.success(false)
            connectResult = null
            if (readCharacteristicResult != null) {
                Log.d(TAG, "teardown: failing pending read")
                readCharacteristicResult?.success(null)
                readCharacteristicResult = null
            }
            if (writeCharacteristicResult != null) {
                Log.d(TAG, "teardown: failing pending write")
                writeCharacteristicResult?.success(WRITE_DISCONNECTED)
                writeCharacteristicResult = null
            }
            setMtuResult?.success(null)
            setMtuResult = null
            channel.invokeMethod("onEvent", "DISCONNECTED")
        }
    }

    @SuppressLint("MissingPermission")
    private fun pair(call: MethodCall, result: Result) {
        searchingMacAddress = call.arguments as String?

        if (searchingMacAddress == null) {
            Log.d(TAG, "No macAddress provided")
            result.success(false)
            return
        }

        if (!devices.containsKey(searchingMacAddress!!)) {
            Log.d(TAG, "Device not found")
            result.success(false)
            return
        }

        connectedDevice = devices[searchingMacAddress!!]!!
        bondResult = result
        lastOperation = LastOperation.BONDING

        val bondState = connectedDevice!!.bondState
        if (bondState == BluetoothDevice.BOND_NONE) {
            Log.d(TAG, "Initiating bonding process")
            connectedDevice!!.createBond()
            //result.success(true)
        } else {
            Log.d(TAG, "Device already bonded")
            bondResult = null
            result.success(true)
        }
    }

    @SuppressLint("MissingPermission")
    private fun unpair(call: MethodCall, result: Result) {
        searchingMacAddress = call.arguments as String?

    if (searchingMacAddress == null) {
        Log.d(TAG, "No macAddress provided")
        result.success(false)
        return
    }

    if (!devices.containsKey(searchingMacAddress!!)) {
        Log.d(TAG, "Device not found")
        result.success(false)
        return
    }

    connectedDevice = devices[searchingMacAddress!!]!!
    bondResult = result
    lastOperation = LastOperation.UNBONDING

    val bondState = connectedDevice!!.bondState
    if (bondState == BluetoothDevice.BOND_BONDED) {
        Log.d(TAG, "Initiating unbonding process")
        try {
            //removeBond is hidden method, so use getMethod
            val method = connectedDevice!!::class.java.getMethod("removeBond")
            method.invoke(connectedDevice)
            //result.success(true)
        } catch (e: Exception) {
            Log.e(TAG, "Unbonding failed", e)
            //bondResult = null
            result.success(false)
        }
    } else {
        Log.d(TAG, "Device not bonded")
        //bondResult = null
        result.success(true)
    }
}


    /* Discovers the services of a BLE device */
    @SuppressLint("MissingPermission")
    private fun discoverServices(result: Result) {
        if (gatt == null) {
            Log.d(TAG, "No device connected")
            result.success(null)
            discoverServicesResult = null
            return
        }

        val output: MutableList<Map<String, Any>> = mutableListOf()
        // Iterate over the servicesAndCharacteristics
        for ((serviceUuid, service) in servicesAndCharacteristics) {
            val characteristics = service.characteristics.map { characteristic ->
                mapOf(
                    "uuid" to characteristic.uuid,
                    "properties" to characteristic.properties
                )
            }
            output.add(
                mapOf(
                    "uuid" to serviceUuid,
                    "characteristics" to characteristics
                )
            )
        }
        result.success(output)
        discoverServicesResult = null
        return
    }

    /* Sets the MTU of a BLE device */
    @SuppressLint("MissingPermission")
    private fun setMtu(call: MethodCall, result: Result) {
        val newMtu = call.arguments as Int?
        if (newMtu == null) {
            Log.d(TAG, "No mtu provided")
            result.success(null)
            return
        }

        if (gatt == null) {
            Log.d(TAG, "No device connected")
            result.success(null)
            return
        }

        gattQueue.enqueue("setMtu($newMtu)") { completion ->
            setMtuResult = result
            gattCompletion = completion
            lastOperation = LastOperation.SET_MTU
            gatt!!.requestMtu(newMtu)

            spawnTimeout(
                operation = LastOperation.SET_MTU,
                timeoutSeconds = 10,
            )
        }
    }

    /* Requests a connection priority (0 = balanced, 1 = high, 2 = low power).
     * High priority shortens the connection interval (~7.5-15 ms), which is
     * what makes bulk transfers such as OTA fast. Android reports no callback,
     * so the operation completes as soon as the request is submitted. */
    @SuppressLint("MissingPermission")
    private fun requestConnectionPriority(call: MethodCall, result: Result) {
        val priority = when (call.arguments as Int?) {
            1 -> BluetoothGatt.CONNECTION_PRIORITY_HIGH
            2 -> BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
            else -> BluetoothGatt.CONNECTION_PRIORITY_BALANCED
        }

        if (gatt == null) {
            Log.d(TAG, "No device connected")
            result.success(false)
            return
        }

        gattQueue.enqueue("requestConnectionPriority($priority)") { completion ->
            val ok = try {
                gatt?.requestConnectionPriority(priority) ?: false
            } catch (e: Exception) {
                Log.d(TAG, "requestConnectionPriority failed: ${e.message}")
                false
            }
            result.success(ok)
            completion.done()
        }
    }

    /* Sends a payload to a BLE device */
    @SuppressLint("MissingPermission")
    private fun writeCharacteristic(call: MethodCall, result: Result) {

        val serviceUuid = call.argument<String>("serviceUuid")
        if (serviceUuid == null) {
            Log.d(TAG, "No serviceUuid provided")
            result.success(null)
            return
        }

        val characteristicUuid = call.argument<String>("characteristicUuid")
        if (characteristicUuid == null) {
            Log.d(TAG, "No characteristicUuid provided")
            result.success(null)
            return
        }

        val payload = call.argument<ByteArray>("payload")
        if (payload == null) {
            Log.d(TAG, "No payload provided")
            result.success(null)
            return
        }

        var timeoutSeconds: Int = call.argument<Int>("timeout") ?: 30
        if (timeoutSeconds < 1) {
            timeoutSeconds = 1
        }

        val writeType = call.argument<Boolean>("withResponse") ?: true
        
        if (gatt == null) {
            Log.d(TAG, "No device connected")
            result.success(WRITE_DISCONNECTED)
            return
        }

        val service = servicesAndCharacteristics[serviceUuid]
        if (service == null) {
            Log.d(TAG, "Service not found")
            result.success(null)
            return
        }

        val characteristic = service.characteristics.find { it.uuid == characteristicUuid }
        if (characteristic == null) {
            Log.d(TAG, "Characteristic not found")
            result.success(null)
            return
        }        

        if (!characteristic.properties.contains("WRITE")) {
            Log.d(TAG, "Characteristic does not support write")
            result.success(null)
            return
        }

        val finalTimeoutSeconds = timeoutSeconds
        gattQueue.enqueue("writeCharacteristic($characteristicUuid)") { completion ->
            writeCharacteristicResult = result
            gattCompletion = completion
            lastOperation = LastOperation.WRITE_CHARACTERISTIC

            val type = if (writeType) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT            
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }

            fun submit(): Boolean {
                val g = gatt ?: return false
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(characteristic.characteristic, payload, type) == BluetoothStatusCodes.SUCCESS
                } else {
                    characteristic.characteristic.value = payload
                    characteristic.characteristic.writeType = type
                    g.writeCharacteristic(characteristic.characteristic)
                }
            }

            fun startTimeout() {
                writeTimeoutJob = CoroutineScope(Dispatchers.Main).launch {
                    delay(finalTimeoutSeconds * 1000L)
                    Log.d(TAG, "WRITE_CHARACTERISTIC timed out")
                    Handler(Looper.getMainLooper()).post {
                        writeCharacteristicResult?.success(-2)
                        writeCharacteristicResult = null
                        channel.invokeMethod("onEvent", "TIMEOUT")
                        gattCompletion?.done()
                        gattCompletion = null
                    }
                }
            }

            if (submit()) {
                startTimeout()
                return@enqueue
            }

            // The stack rejects a write while its buffers are full (pre-33:
            // false, 33+: ERROR_GATT_WRITE_REQUEST_BUSY). That is flow
            // control, not an error, so retry for a while, as SI Connect does.
            // The job is held in writeTimeoutJob so a disconnect cancels it.
            writeTimeoutJob = CoroutineScope(Dispatchers.Main).launch {
                val deadline = SystemClock.elapsedRealtime() + WRITE_BUSY_RETRY_MS
                while (SystemClock.elapsedRealtime() < deadline) {
                    delay(2)
                    if (gatt == null || writeCharacteristicResult !== result) {
                        completion.done()
                        return@launch
                    }
                    if (submit()) {
                        startTimeout()
                        return@launch
                    }
                }
                Log.d(TAG, "writeCharacteristic() rejected for ${WRITE_BUSY_RETRY_MS} ms (GATT busy)")
                writeTimeoutJob = null
                writeCharacteristicResult?.success(-1)
                writeCharacteristicResult = null
                gattCompletion = null
                completion.done()
            }
        }
    }

    /* Reads a payload from a BLE device */
    @SuppressLint("MissingPermission")
    private fun readCharacteristic(call: MethodCall, result: Result) {
        val serviceUuid = call.argument<String>("serviceUuid")
        if (serviceUuid == null) {
            Log.d(TAG, "readCharacteristic: No serviceUuid provided")
            result.success(null)
            return
        }

        val characteristicUuid = call.argument<String>("characteristicUuid")
        if (characteristicUuid == null) {
            Log.d(TAG, "readCharacteristic: No characteristicUuid provided (serviceUuid=$serviceUuid)")
            result.success(null)
            return
        }

        Log.d(TAG, "readCharacteristic: serviceUuid=$serviceUuid characteristicUuid=$characteristicUuid gatt=${gatt.hashCode()} dev=${connectedDevice?.address}")

        var timeoutSeconds: Int = call.argument<Int>("timeout") ?: 30
        if (timeoutSeconds < 1) {
            timeoutSeconds = 1
        }

        if (gatt == null) {
            Log.d(TAG, "readCharacteristic: No device connected (gatt is null)")
            result.success(null)
            return
        }

        val service = gatt!!.getService(UUID.fromString(serviceUuid))
        if (service == null) {
            Log.d(TAG, "readCharacteristic: Service not found: $serviceUuid")
            result.success(null)
            return
        }

        val characteristic =
            service.getCharacteristic(UUID.fromString(characteristicUuid))
        if (characteristic == null) {
            Log.d(TAG, "readCharacteristic: Characteristic not found: $characteristicUuid in service $serviceUuid")
            result.success(null)
            return
        }

        val props = characteristic.properties
        if (props and BluetoothGattCharacteristic.PROPERTY_READ == 0) {
            Log.d(TAG, "readCharacteristic: Characteristic $characteristicUuid does not support read")
            result.success(null)
            return
        }

        val finalTimeoutSeconds = timeoutSeconds
        gattQueue.enqueue("readCharacteristic($characteristicUuid)") { completion ->
            readCharacteristicResult = result
            gattCompletion = completion
            lastOperation = LastOperation.READ_CHARACTERISTIC

            val ok = gatt!!.readCharacteristic(characteristic)
            Log.d(TAG, "readCharacteristic: gatt.readCharacteristic() returned $ok")

            if (!ok) {
                Log.d(TAG, "readCharacteristic: GATT rejected read (should not happen with queue)")
                readCharacteristicResult?.success(null)
                readCharacteristicResult = null
                gattCompletion = null
                completion.done()
                return@enqueue
            }

            // Timeout
            spawnTimeout(
                operation = LastOperation.READ_CHARACTERISTIC,
                timeoutSeconds = finalTimeoutSeconds,
            )
        }
    }

    /* Subscribe to a characteristic */
    @SuppressLint("MissingPermission")
    private fun startNotify(call: MethodCall, result: Result) {
        val rawServiceUuid = call.argument<String>("serviceUuid")
        if (rawServiceUuid == null) {
            Log.d(TAG, "No serviceUuid provided")
            result.success(false)
            return
        }

        val serviceUuid: UUID?
        try {
            serviceUuid = UUID.fromString(rawServiceUuid)
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "Invalid serviceUuid provided - $rawServiceUuid")
            result.success(false)
            return
        }

        val rawCharacteristicUuid = call.argument<String>("characteristicUuid")
        if (rawCharacteristicUuid == null) {
            Log.d(TAG, "No characteristicUuid provided")
            result.success(false)
            return
        }
        val characteristicUuid: UUID?
        try {
            characteristicUuid = UUID.fromString(rawCharacteristicUuid)
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "Invalid characteristicUuid provided - $rawCharacteristicUuid")
            result.success(false)
            return
        }

        if (currentNotifications.contains(standarizeUuid(characteristicUuid))) {
            Log.d(TAG, "Already subscribed")
            result.success(true)
            return
        }

        if (gatt == null) {
            Log.d(TAG, "No device connected")
            result.success(false)
            return
        }

        val service = servicesAndCharacteristics[standarizeUuid(serviceUuid)]
        if (service == null) {
            Log.d(TAG, "Service not found")
            result.success(false)
            return
        }

        val characteristic = service.characteristics.find { it.uuid == standarizeUuid(characteristicUuid) }
        if (characteristic == null) {
            Log.d(TAG, "Characteristic not found")
            result.success(false)
            return
        }

        if (!characteristic.properties.contains("NOTIFY")) {
            Log.d(TAG, "Characteristic does not support notify")
            result.success(false)
            return
        }

        // setCharacteristicNotification is local-only (no GATT traffic)
        val notificationResult = gatt!!.setCharacteristicNotification(
            characteristic.characteristic,
            true
        )
        Log.d(TAG, "Notification subscription result: $notificationResult")
        if (!notificationResult) {
            Log.d(TAG, "Notification failed")
            result.success(false)
            return
        }

        val descriptor = characteristic.characteristic.getDescriptor(CCD_CHARACTERISTIC)

        if (descriptor == null) {
            Log.d(TAG, "Descriptor not found")
            result.success(false)
            return
        }

        // writeDescriptor is a GATT operation — enqueue it
        gattQueue.enqueue("startNotify(${standarizeUuid(characteristicUuid)})") { completion ->
            gattCompletion = completion
            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            val ok = gatt!!.writeDescriptor(descriptor)
            Log.d(TAG, "startNotify: writeDescriptor returned $ok")

            if (!ok) {
                Log.d(TAG, "startNotify: writeDescriptor rejected by GATT")
                gattCompletion = null
                completion.done()
            }
        }

        currentNotifications.add(characteristic.uuid.uppercase().trim())
        result.success(true)
    }

    /* Unsubscribe from a characteristic */
    @SuppressLint("MissingPermission")
    private fun stopNotify(call: MethodCall, result: Result) {
        val rawServiceUuid = call.argument<String>("serviceUuid")
        if (rawServiceUuid == null) {
            Log.d(TAG, "No serviceUuid provided")
            result.success(false)
            return
        }

        val serviceUuid: UUID?
        try {
            serviceUuid = UUID.fromString(rawServiceUuid)
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "Invalid serviceUuid provided - $rawServiceUuid")
            result.success(false)
            return
        }

        val rawCharacteristicUuid = call.argument<String>("characteristicUuid")
        if (rawCharacteristicUuid == null) {
            Log.d(TAG, "No characteristicUuid provided")
            result.success(false)
            return
        }

        val characteristicUuid: UUID?
        try {
            characteristicUuid = UUID.fromString(rawCharacteristicUuid)
        } catch (e: IllegalArgumentException) {
            Log.d(TAG, "Invalid characteristicUuid provided - $rawCharacteristicUuid")
            result.success(false)
            return
        }

        if (!currentNotifications.contains(characteristicUuid.toString().uppercase().trim())) {
            Log.d(TAG, "Not subscribed")
            result.success(true)
            return
        }

        if (gatt == null) {
            Log.d(TAG, "No device connected")
            result.success(false)
            return
        }

        val service = servicesAndCharacteristics[standarizeUuid(serviceUuid)]
        if (service == null) {
            Log.d(TAG, "Service not found")
            result.success(false)
            return
        }

        val characteristic = service.characteristics.find { it.uuid == standarizeUuid(characteristicUuid) }
        if (characteristic == null) {
            Log.d(TAG, "Characteristic not found")
            result.success(false)
            return
        }

        if (!characteristic.properties.contains("NOTIFY")) {
            Log.d(TAG, "Characteristic does not support notify")
            result.success(false)
            return
        }

        gatt!!.setCharacteristicNotification(characteristic.characteristic, false)
        currentNotifications.remove(characteristic.uuid.uppercase().trim())
        result.success(true)
    }

    private fun spawnTimeout(operation: LastOperation, timeoutSeconds: Int) {
        coroutine = CoroutineScope(Dispatchers.IO + Job()).launch {
            delay(timeoutSeconds * 1000L)
            // All Result.success() calls must happen on the main thread
            Handler(Looper.getMainLooper()).post {
                if (lastOperation != operation) return@post
                Log.d(TAG, "$operation timed out")
                when (operation) {
                    LastOperation.WRITE_CHARACTERISTIC -> {
                        writeCharacteristicResult?.success(-1)
                        writeCharacteristicResult = null
                        channel.invokeMethod("onEvent", "TIMEOUT")
                        gattCompletion?.done()
                        gattCompletion = null
                    }
                    LastOperation.READ_CHARACTERISTIC -> {
                        Log.d(TAG, "readCharacteristic: TIMEOUT - no response from GATT callback")
                        readCharacteristicResult?.success(null)
                        readCharacteristicResult = null
                        gattCompletion?.done()
                        gattCompletion = null
                    }
                    LastOperation.SCAN -> {
                        stopLeScan()
                        channel.invokeMethod("onEvent", "SCAN_STOPPED")
                        startScanResult?.success(false)
                        startScanResult = null
                    }
                    LastOperation.CONNECT -> {
                        gatt?.disconnect()
                        gatt?.close()
                        connectResult?.success(false)
                        connectResult = null
                    }
                    LastOperation.BONDING -> {
                        gatt?.disconnect()
                        gatt?.close()
                        bondResult?.success(false)
                        bondResult = null
                    }     
                    LastOperation.UNBONDING -> {
                        gatt?.disconnect()
                        gatt?.close()
                        bondResult?.success(false)
                        bondResult = null
                    }                  
                    LastOperation.SET_MTU -> {
                        setMtuResult?.success(null)
                        setMtuResult = null
                        gattCompletion?.done()
                        gattCompletion = null
                    }
                }
            }
        }
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ): Boolean {
        Log.d(TAG, "onActivityResult $requestCode $resultCode $data")
        if (requestCode == REQUEST_ENABLE_BT) {
            if (resultCode == Activity.RESULT_OK) {
                Log.d(TAG, "Bluetooth enabled, starting scan")
                // BLUETOOTH_SCAN only exists (as runtime permission) on 12+.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    ActivityCompat.checkSelfPermission(
                        context,
                        Manifest.permission.BLUETOOTH_SCAN
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    startLeScan()
                    startScanResult?.success(true)
                    startScanResult = null
                } else {
                    Log.d(TAG, "No BLUETOOTH_SCAN permission")
                    startScanResult?.success(false)
                    startScanResult = null
                }
            } else {
                Log.d(TAG, "Bluetooth not enabled")
                startScanResult?.success(false)
                startScanResult = null
            }

            coroutine?.cancel()
            coroutine = null
            return true
        }

        coroutine?.cancel()
        coroutine = null
        return false
    }
}
