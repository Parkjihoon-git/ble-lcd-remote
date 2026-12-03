package com.blelcd.remote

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
import android.content.DialogInterface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.widget.Toast
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.util.UUID

/**
 * BLE 검색 · 연결 · 수신 · 송신.
 * 모든 블루투스 작업은 메인 스레드에서 한 번에 하나씩 순서대로 처리한다 (안드로이드 BLE는 동시 작업에 약함).
 *
 * 웹 화면으로 보내는 알림:
 *   window.bleOnState(state, name, msg)  state = scanning | connecting | reconnecting | connected | disconnected | cancelled | error
 *   window.bleOnReady(hasNotify, hasWrite)
 *   window.bleOnData(hex)
 */
@SuppressLint("MissingPermission")
class BleManager(
    private val activity: AppCompatActivity,
    private val js: (String) -> Unit
) {
    companion object {
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val GENERIC_ATTRIBUTE: UUID = UUID.fromString("00001801-0000-1000-8000-00805f9b34fb")
        /** 키를 보낼 때 우선 쓰는 특성: HM-10/JDY 계열(FFE1), Nordic UART RX */
        private val PREFERRED_WRITE: Set<UUID> = setOf(
            UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        )
        private const val CHUNK = 20
        private const val SCAN_MS = 20_000L
        /** 우리 장치 이름 앞부분 — 검색 목록 맨 위에 ★로 표시 (대소문자 무시) */
        val OUR_PREFIXES = listOf("YMB")
        fun isOurDevice(name: String?): Boolean =
            name != null && OUR_PREFIXES.any { name.trim().startsWith(it, ignoreCase = true) }
        /** 시리얼(UART) BLE 모듈이 광고하는 서비스: HM-10/JDY(FFE0), FFF0, Nordic UART — 이름이 안 오는 장치도 보여주기 위함 */
        private val UART_SERVICES: Set<ParcelUuid> = setOf(
            ParcelUuid.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"),
            ParcelUuid.fromString("0000fff0-0000-1000-8000-00805f9b34fb"),
            ParcelUuid.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        )
        private const val SAVED_SCAN_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 12_000L
        private const val MAX_RECONNECT = 6
    }

    private val main = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter?
        get() = (activity.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    @Volatile var autoReconnect = true
    @Volatile var isConnected = false
        private set
    @Volatile private var writeChar: BluetoothGattCharacteristic? = null

    private var gatt: BluetoothGatt? = null
    private var device: BluetoothDevice? = null
    private var manualDisconnect = false
    private var reconnectAttempt = 0

    // =============== 마지막으로 연결한 장치 기억 ===============
    private val prefs = activity.getSharedPreferences("ble", Context.MODE_PRIVATE)
    /** 저장된 장치 이름. 저장된 장치가 없으면 빈 문자열 (이름을 모르면 "BLE 장치") */
    val savedName: String
        get() {
            if (prefs.getString("address", null) == null) return ""
            return prefs.getString("name", null)?.takeIf { it.isNotBlank() } ?: "BLE 장치"
        }
    private var pendingName: String? = null   // 목록에서 고른 장치의 이름 (검색 신호에서 읽은 이름)
    private val savedAddress: String? get() = prefs.getString("address", null)
    private var tryingSaved = false       // 저장된 장치로 바로 연결 시도 중
    private var everConnected = false     // 이번 연결 시도에서 한 번이라도 연결됐는지

    /** 저장된 장치로 바로 연결 실패 시 장치 선택 창을 띄워 달라고 화면에 요청 */
    var requestPicker: (() -> Unit)? = null

    /** 저장된 장치가 있으면 선택 창 없이 바로 연결. 저장된 장치가 없으면 false */
    fun connectSaved(): Boolean {
        val addr = savedAddress ?: return false
        val a = adapter ?: return false
        if (!BluetoothAdapter.checkBluetoothAddress(addr)) {
            forgetDevice()
            return false
        }
        savedRetries = 0
        if (needsScanForSaved) return startSavedScan(addr)
        val d = try { a.getRemoteDevice(addr) } catch (e: Exception) { return false }
        connectTo(d, fromSaved = true)
        return true
    }

    /**
     * Android 7 이하(갤럭시 노트5 등)는 주소만으로 바로 연결하면 실패(오류 133)하는 경우가 많아서
     * 저장된 장치를 먼저 검색으로 찾은 뒤 연결함. 이 방식은 위치(GPS)가 켜져 있어야 함.
     */
    val needsScanForSaved: Boolean get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.O

    private var savedScanning = false
    private var savedRetries = 0

    private val savedScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            main.post { onSavedScanResult(result) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            main.post { results.forEach { onSavedScanResult(it) } }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                stopSavedScan()
                savedFailed("저장된 장치를 찾지 못했어요 (검색 오류 $errorCode)")
            }
        }
    }

    private val savedScanTimeout = Runnable {
        if (savedScanning) {
            stopSavedScan()
            savedFailed("저장된 장치${if (savedName.isNotBlank()) "($savedName)" else ""}를 찾지 못했어요. 장치 전원을 확인하거나 장치를 선택하세요")
        }
    }

    private fun startSavedScan(addr: String): Boolean {
        val scanner = adapter?.bluetoothLeScanner ?: return false
        stopScan()
        stopSavedScan()
        main.removeCallbacks(reconnectRunnable)
        closeGatt()
        device = null
        manualDisconnect = false
        emitState("connecting", savedName, "")
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        return try {
            scanner.startScan(null, settings, savedScanCallback)
            savedScanning = true
            main.postDelayed(savedScanTimeout, SAVED_SCAN_MS)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun onSavedScanResult(r: ScanResult) {
        if (!savedScanning || r.device.address != savedAddress) return
        stopSavedScan()
        connectTo(r.device, fromSaved = true)     // 검색으로 찾은 장치 객체로 연결
    }

    private fun stopSavedScan() {
        main.removeCallbacks(savedScanTimeout)
        if (savedScanning) {
            try { adapter?.bluetoothLeScanner?.stopScan(savedScanCallback) } catch (e: Exception) { }
            savedScanning = false
        }
    }

    /** 저장된 장치에 연결 못 함 → 안내 후 장치 선택 창 */
    private fun savedFailed(msg: String) {
        tryingSaved = false
        device = null
        emitState("error", "", msg)
        requestPicker?.invoke()
    }

    fun forgetDevice() {
        prefs.edit().clear().apply()
        emitSaved()
    }

    private fun saveDevice(d: BluetoothDevice) {
        val sameAsSaved = d.address == savedAddress
        val name = (try { d.name } catch (e: SecurityException) { null })?.takeIf { it.isNotBlank() }
            ?: pendingName?.takeIf { it.isNotBlank() }
            ?: (if (sameAsSaved) prefs.getString("name", null)?.takeIf { it.isNotBlank() } else null)
            ?: "BLE 장치"
        prefs.edit().putString("address", d.address).putString("name", name).apply()
        emitSaved()
    }

    fun emitSaved() {
        js("window.bleOnSaved && window.bleOnSaved(${q(savedName)})")
    }

    // =============== 알림 ===============
    fun emitState(state: String, name: String, msg: String) {
        js("window.bleOnState && window.bleOnState(${q(state)},${q(name)},${q(msg)})")
    }

    private fun q(s: String): String = JSONObject.quote(s)
    private fun deviceName(): String {
        val n = try { device?.name } catch (e: SecurityException) { null }
        if (!n.isNullOrBlank()) return n
        // 바로 연결한 장치는 이름을 아직 모를 수 있어서 저장된 이름을 씀
        return if (device != null && device?.address == savedAddress) savedName else (pendingName ?: "")
    }

    // =============== 검색 + 장치 선택 창 ===============
    private var scanning = false
    private var dialog: AlertDialog? = null
    private var listAdapter: ArrayAdapter<String>? = null

    private class Found(val device: BluetoothDevice, var name: String?, var rssi: Int, val connected: Boolean) {
        var uart = false     // 시리얼 BLE 모듈 서비스를 광고함
    }
    private var showAll = false   // true: 모든 장치 / false: YMB 장치(+이름 모르는 시리얼 모듈)만
    private val found = LinkedHashMap<String, Found>()     // 주소 -> 장치
    private var shown: List<Found> = emptyList()           // 화면 목록 순서 (누른 항목 찾기용)

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            main.post { addResult(result) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            main.post { results.forEach { addResult(it) } }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                stopScan()
                dialog?.dismiss()
                emitState("error", "", "장치 검색에 실패했어요 (코드 $errorCode)")
            }
        }
    }

    private val scanTimeout = Runnable {
        stopScan()
        dialog?.setTitle(if (shown.isEmpty()) "YMB 장치를 찾지 못했어요" else "장치 선택")
        if (shown.isEmpty() && !showAll) explainNotFound()
    }

    /** YMB 장치가 안 보일 때 이유 안내: 휴대폰에 '일반 블루투스'로 등록된 YMB 장치가 있으면 BLE가 아니라서 못 찾음 */
    private fun explainNotFound() {
        val classic = try {
            adapter?.bondedDevices.orEmpty().filter {
                isOurDevice(try { it.name } catch (e: SecurityException) { null }) &&
                    it.type == BluetoothDevice.DEVICE_TYPE_CLASSIC
            }
        } catch (e: Exception) { emptyList() }
        val msg = if (classic.isNotEmpty()) {
            "${classic.joinToString { it.name ?: it.address }} 은(는) 일반 블루투스(SPP) 장치로 등록돼 있어요. " +
                "이 앱은 BLE 장치만 연결할 수 있어요. 장치의 BLE 기능을 켜거나 BLE 이름을 확인해 주세요."
        } else {
            "YMB 장치가 BLE 신호를 보내지 않거나 이름을 알려주지 않고 있어요. '모두 보기'를 눌러 목록에서 찾아보세요."
        }
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
    }

    fun startScanAndPick() {
        stopSavedScan()
        if (adapter?.bluetoothLeScanner == null) {
            emitState("error", "", "블루투스를 켜주세요")
            return
        }
        stopScan()
        found.clear()
        shown = emptyList()
        val list = ArrayAdapter(activity, android.R.layout.simple_list_item_1, ArrayList<String>())
        listAdapter = list

        dialog?.dismiss()
        val dlg = AlertDialog.Builder(activity)
            .setTitle("YMB 장치 찾는 중…")
            .setAdapter(list) { _, which ->
                val entry = shown.getOrNull(which) ?: return@setAdapter
                stopScan()
                pendingName = entry.name
                connectTo(entry.device, fromSaved = false)
            }
            .setNegativeButton("취소") { _, _ ->
                stopScan()
                emitState("cancelled", "", "")
            }
            .setNeutralButton("다시 찾기", null)
            .setPositiveButton(if (showAll) "YMB만 보기" else "모두 보기", null)
            .setOnCancelListener {
                stopScan()
                emitState("cancelled", "", "")
            }
            .create()
        // "다시 찾기"는 창을 닫지 않고 목록을 비운 뒤 다시 검색
        dlg.setOnShowListener {
            dlg.getButton(DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener { restartScan() }
            // "모두 보기" ↔ "YMB만 보기": 창을 닫지 않고 목록만 바꿈
            dlg.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener { b ->
                showAll = !showAll
                (b as? android.widget.Button)?.text = if (showAll) "YMB만 보기" else "모두 보기"
                refreshList()
            }
        }
        dialog = dlg
        dlg.show()
        restartScan()
    }

    private fun restartScan() {
        val scanner = adapter?.bluetoothLeScanner ?: return
        stopScan()
        found.clear()
        // 휴대폰이 이미 연결하고 있는 장치는 광고를 멈춰서 검색에 안 나옴 → 따로 목록에 넣음
        try {
            val bm = activity.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            for (d in bm.getConnectedDevices(BluetoothProfile.GATT)) {
                val n = try { d.name } catch (e: SecurityException) { null }
                found[d.address] = Found(d, n, 0, connected = true)
            }
        } catch (e: Exception) { }
        refreshList()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, scanCallback)
            scanning = true
            dialog?.setTitle("YMB 장치 찾는 중…")
            emitState("scanning", "", "")
            main.postDelayed(scanTimeout, SCAN_MS)
        } catch (e: Exception) {
            dialog?.dismiss()
            emitState("error", "", "장치 검색을 시작하지 못했어요: ${e.message}")
        }
    }

    private fun addResult(r: ScanResult) {
        val d = r.device
        val name = r.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
            ?: (try { d.name } catch (e: SecurityException) { null })?.takeIf { it.isNotBlank() }
        val f = found[d.address]
        val uart = r.scanRecord?.serviceUuids?.any { it in UART_SERVICES } == true
        if (f == null) {
            found[d.address] = Found(d, name, r.rssi, connected = false).also { it.uart = uart }
        } else {
            if (uart) f.uart = true
            if (name != null) f.name = name           // 이름은 나중 패킷(스캔 응답)에 올 때가 많음
            f.rssi = r.rssi
        }
        refreshList()
        if (scanning && shown.isNotEmpty()) dialog?.setTitle("장치 선택 (찾는 중…)")
    }

    /** 기본: 이름이 YMB 로 시작하는 장치 + 이름을 아직 모르는 시리얼 BLE 모듈만 보여줌 ('모두 보기'면 전부)
     *  순서: 이미 연결됨 → 저장된 장치 → YMB → 신호 센 순 */
    private fun refreshList() {
        val list = listAdapter ?: return
        val saved = savedAddress
        shown = found.values.filter { showAll || isOurDevice(it.name) || (it.name == null && it.uart) }.sortedWith(
            compareByDescending<Found> { it.connected }
                .thenByDescending { it.device.address == saved }
                .thenByDescending { isOurDevice(it.name) }
                .thenByDescending { it.name != null }
                .thenByDescending { it.rssi }
        )
        list.clear()
        list.addAll(shown.map { f ->
            val title = f.name ?: if (f.uart) "(이름 없음 · 시리얼 BLE 모듈)" else "(이름 없음)"
            val tag = when {
                f.connected -> "   · 이미 연결됨"
                f.device.address == saved -> "   · 저장된 장치"
                else -> ""
            }
            val signal = if (f.connected) "" else "   ${f.rssi} dBm"
            "$title$tag\n${f.device.address}$signal"
        })
        list.notifyDataSetChanged()
    }

    private fun stopScan() {
        main.removeCallbacks(scanTimeout)
        if (scanning) {
            try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (e: Exception) { }
            scanning = false
        }
    }

    // =============== 연결 ===============
    private fun connectTo(d: BluetoothDevice, fromSaved: Boolean) {
        main.removeCallbacks(reconnectRunnable)
        main.removeCallbacks(connectTimeout)
        closeGatt()
        // 이전 연결 상태 정리 (다른 장치로 바꿀 때)
        isConnected = false
        writeChar = null
        queue.clear()
        busy = false
        main.removeCallbacks(opTimeout)
        device = d
        tryingSaved = fromSaved
        everConnected = false
        manualDisconnect = false
        reconnectAttempt = 0
        emitState("connecting", deviceName(), "")
        openGatt()
    }

    private fun openGatt() {
        val d = device ?: return
        closeGatt()
        gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            d.connectGatt(activity, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } else {
            d.connectGatt(activity, false, gattCallback)
        }
        main.removeCallbacks(connectTimeout)
        main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
    }

    private val connectTimeout = Runnable {
        if (!isConnected) {
            closeGatt()
            handleDisconnect("연결 시간이 초과됐어요")
        }
    }

    private val reconnectRunnable = Runnable {
        if (!manualDisconnect && device != null) {
            emitState("reconnecting", deviceName(), "다시 연결 중… ($reconnectAttempt)")
            openGatt()
        }
    }

    fun disconnect() {
        stopSavedScan()
        manualDisconnect = true
        main.removeCallbacks(reconnectRunnable)
        main.removeCallbacks(connectTimeout)
        closeGatt()
        handleDisconnect("연결 안 됨")
    }

    fun close() {
        stopSavedScan()
        manualDisconnect = true
        main.removeCallbacks(reconnectRunnable)
        main.removeCallbacks(connectTimeout)
        stopScan()
        dialog?.dismiss()
        dialog = null
        closeGatt()
        isConnected = false
    }

    private fun closeGatt() {
        val g = gatt ?: return
        gatt = null
        try { g.disconnect() } catch (e: Exception) { }
        try { g.close() } catch (e: Exception) { }
    }

    private fun handleDisconnect(msg: String) {
        isConnected = false
        writeChar = null
        queue.clear()
        busy = false
        main.removeCallbacks(opTimeout)

        // 저장된 장치로 바로 연결했는데 한 번도 연결되지 않음 → 장치 선택 창으로
        if (tryingSaved && !everConnected && !manualDisconnect) {
            // 구형 폰은 첫 연결이 오류(133)로 실패하는 일이 잦아서 한 번 더 시도
            if (savedRetries < 2 && device != null) {
                savedRetries++
                emitState("connecting", deviceName(), "")
                main.postDelayed({ if (tryingSaved && !manualDisconnect) openGatt() }, 800)
                return
            }
            val name = savedName
            savedFailed("저장된 장치${if (name.isNotBlank()) "($name)" else ""}에 연결하지 못했어요. 장치를 선택하세요")
            return
        }

        if (!manualDisconnect && autoReconnect && device != null && reconnectAttempt < MAX_RECONNECT) {
            reconnectAttempt++
            val delay = minOf(1000L shl (reconnectAttempt - 1), 8000L)
            emitState("reconnecting", deviceName(), "다시 연결 중… ($reconnectAttempt)")
            main.removeCallbacks(reconnectRunnable)
            main.postDelayed(reconnectRunnable, delay)
        } else {
            val text = when {
                manualDisconnect -> "연결 안 됨"
                reconnectAttempt >= MAX_RECONNECT -> "다시 연결하지 못했어요"
                else -> msg
            }
            emitState("disconnected", deviceName(), text)
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g != gatt) {             // 이미 닫은 이전 연결
                    try { g.close() } catch (e: Exception) { }
                    return@post
                }
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    main.removeCallbacks(connectTimeout)
                    // 연결 직후 바로 서비스 검색하면 실패하는 기기가 있어 잠깐 기다림
                    main.postDelayed({
                        if (g == gatt && !g.discoverServices()) {
                            closeGatt()
                            handleDisconnect("서비스 검색을 시작하지 못했어요")
                        }
                    }, 300)
                } else {
                    main.removeCallbacks(connectTimeout)
                    closeGatt()
                    handleDisconnect(
                        if (status == BluetoothGatt.GATT_SUCCESS) "연결이 끊어졌어요"
                        else "연결이 끊어졌어요 (코드 $status)"
                    )
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g != gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    closeGatt()
                    handleDisconnect("서비스를 읽지 못했어요 (코드 $status)")
                    return@post
                }
                setupCharacteristics(g)
            }
        }

        // Android 13 이상
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            onReceive(value)
        }

        // Android 12 이하
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                val v = characteristic.value
                if (v != null) onReceive(v.copyOf())
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            main.post { if (g == gatt) opDone() }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            main.post { if (g == gatt) opDone() }
        }
    }

    private fun setupCharacteristics(g: BluetoothGatt) {
        var preferred: BluetoothGattCharacteristic? = null
        var firstWritable: BluetoothGattCharacteristic? = null
        var notifyCount = 0

        for (service in g.services) {
            if (service.uuid == GENERIC_ATTRIBUTE) continue
            for (c in service.characteristics) {
                val p = c.properties
                val canWrite = (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                if (canWrite) {
                    if (firstWritable == null) firstWritable = c
                    if (c.uuid in PREFERRED_WRITE) preferred = c
                }
                val canNotify = (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                val canIndicate = (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                if (canNotify || canIndicate) {
                    g.setCharacteristicNotification(c, true)
                    val cccd = c.getDescriptor(CCCD)
                    if (cccd != null) {
                        val v = if (canNotify) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        enqueue(Op.Descriptor(cccd, v))
                    }
                    notifyCount++
                }
            }
        }

        writeChar = preferred ?: firstWritable
        isConnected = true
        reconnectAttempt = 0
        everConnected = true
        tryingSaved = false
        saveDevice(g.device)        // 다음에는 선택 없이 바로 연결
        emitState("connected", deviceName(), "")
        val hasNotify = notifyCount > 0
        val hasWrite = writeChar != null
        // 알림 설정이 모두 끝난 뒤 웹 화면에 준비 완료를 알림
        enqueue(Op.Callback { js("window.bleOnReady && window.bleOnReady($hasNotify,$hasWrite)") })
    }

    // =============== 수신 ===============
    private fun onReceive(value: ByteArray) {
        if (value.isEmpty()) return
        val sb = StringBuilder(value.size * 2)
        for (b in value) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        js("window.bleOnData && window.bleOnData('$sb')")
    }

    private val HEX = "0123456789ABCDEF".toCharArray()

    // =============== 송신 (순서대로 하나씩) ===============
    fun write(data: ByteArray): Boolean {
        if (!isConnected || writeChar == null || data.isEmpty()) return false
        main.post {
            var i = 0
            while (i < data.size) {
                enqueue(Op.Write(data.copyOfRange(i, minOf(i + CHUNK, data.size))))
                i += CHUNK
            }
        }
        return true
    }

    private sealed class Op {
        class Write(val data: ByteArray) : Op()
        class Descriptor(val descriptor: BluetoothGattDescriptor, val value: ByteArray) : Op()
        class Callback(val fn: () -> Unit) : Op()
    }

    private val queue = ArrayDeque<Op>()
    private var busy = false
    private val opTimeout = Runnable { opDone() }    // 응답이 안 오면 다음 작업으로 넘어감

    private fun enqueue(op: Op) {
        queue.addLast(op)
        if (!busy) next()
    }

    private fun opDone() {
        main.removeCallbacks(opTimeout)
        busy = false
        next()
    }

    private fun next() {
        if (busy) return
        while (true) {
            val op = queue.removeFirstOrNull() ?: return
            val g = gatt
            when (op) {
                is Op.Callback -> op.fn()
                is Op.Descriptor -> {
                    if (g != null && writeDescriptor(g, op.descriptor, op.value)) {
                        busy = true
                        main.postDelayed(opTimeout, 1500)
                        return
                    }
                }
                is Op.Write -> {
                    val c = writeChar
                    if (g != null && c != null && writeCharacteristic(g, c, op.data)) {
                        busy = true
                        main.postDelayed(opTimeout, 1000)
                        return
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun writeCharacteristic(g: BluetoothGatt, c: BluetoothGattCharacteristic, data: ByteArray): Boolean {
        val p = c.properties
        val type = if ((p and BluetoothGattCharacteristic.PROPERTY_WRITE) == 0 &&
            (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        ) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, data, type) == BluetoothStatusCodes.SUCCESS
        } else {
            c.writeType = type
            c.value = data
            g.writeCharacteristic(c)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        } else {
            d.value = value
            g.writeDescriptor(d)
        }
    }
}
