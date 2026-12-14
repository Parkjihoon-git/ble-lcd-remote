package com.blelcd.remote

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.location.LocationManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import android.widget.FrameLayout
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader

/**
 * 화면은 assets/index.html(웹 화면)을 그대로 쓰고,
 * 블루투스는 BleManager(안드로이드 기본 BLE)로 처리한다.
 * 웹 화면과는 "AndroidBle" 이름의 자바스크립트 브리지로 연결된다.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var ble: BleManager

    /** true: 저장된 장치가 있어도 장치 선택 창을 띄움 ("다른 장치 선택") */
    private var forcePicker = false

    /** 부팅 때 자동으로 열렸으면, 블루투스가 켜질 때까지 잠깐 기다렸다가 연결 */
    private var launchedAt = 0L
    private var fromBoot = false
    private var btWaitTries = 0

    private val notiPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { notifyAutoStart() }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result.values.all { it }) ensureReadyThenScan()
            else ble.emitState("error", "", "블루투스(근처 기기) 권한을 허용해야 장치를 찾을 수 있어요")
        }

    /** 화면의 <input type="file"> (파일 전송)을 눌렀을 때 휴대폰의 파일 선택 화면을 열고, 고른 파일을 WebView에 넘겨줌 */
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
            val uris: Array<Uri>? = if (r.resultCode == RESULT_OK) {
                r.data?.data?.let { arrayOf(it) }
                    ?: r.data?.clipData?.let { c -> Array(c.itemCount) { c.getItemAt(it).uri } }
            } else null
            fileCallback?.onReceiveValue(uris)       // 취소하면 null → 다음에 다시 누를 수 있음
            fileCallback = null
        }

    private val enableBtLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (bluetoothAdapter()?.isEnabled == true) ensureReadyThenScan()
            else ble.emitState("error", "", "블루투스를 켜야 연결할 수 있어요")
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Android 15 이상(API 35+)은 화면이 상태바·내비게이션바 뒤까지 꽉 차게 그려짐(edge-to-edge).
        // 그래서 상태바·내비게이션바·키보드 높이만큼 안쪽 여백을 줘서 화면이 가려지지 않게 함.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        val bg = Color.parseColor(if (night) "#0F1115" else "#F2F3F5")   // 웹 화면 배경색과 같게

        webView = WebView(this)
        webView.setBackgroundColor(bg)
        val root = FrameLayout(this)
        root.setBackgroundColor(bg)
        root.addView(webView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        launchedAt = System.currentTimeMillis()
        fromBoot = intent?.getBooleanExtra(AutoStart.EXTRA_FROM_BOOT, false) == true
        AutoStart.cancelNotification(this)

        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars = !night       // 밝은 배경이면 상태바 아이콘을 어둡게
            isAppearanceLightNavigationBars = !night
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }

        ble = BleManager(this) { script ->
            runOnUiThread { if (!isDestroyed) webView.evaluateJavascript(script, null) }
        }
        // 저장된 장치로 바로 연결이 안 되면 장치 선택 창을 띄움
        ble.requestPicker = {
            forcePicker = true
            ensureReadyThenScan()
        }

        // assets 폴더를 https 주소로 제공 (localStorage·폰트가 안정적으로 동작)
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?, callback: ValueCallback<Array<Uri>>?, params: FileChooserParams?
            ): Boolean {
                fileCallback?.onReceiveValue(null)       // 이전 요청이 남아 있으면 정리
                fileCallback = callback
                val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"                          // 모든 파일 (펌웨어 .bin 등)
                }
                return try {
                    fileChooserLauncher.launch(Intent.createChooser(pick, "보낼 파일 선택"))
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    callback?.onReceiveValue(null)
                    ble.emitState("error", "", "파일 선택 화면을 열 수 없어요")
                    false
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }
        webView.isVerticalScrollBarEnabled = false
        webView.addJavascriptInterface(Bridge(), "AndroidBle")
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    override fun onResume() {
        super.onResume()
        // "다른 앱 위에 표시" 설정 화면에서 돌아왔을 때 상태를 다시 알려줌
        if (::webView.isInitialized) notifyAutoStart()
    }

    private fun notifyAutoStart() {
        val st = AutoStart.status(this)
        webView.evaluateJavascript("window.bleOnAutoStart && window.bleOnAutoStart('$st')", null)
    }

    /** 자동 실행 켜기: 필요한 권한을 차례로 안내 */
    private fun enableAutoStart(on: Boolean) {
        AutoStart.setEnabled(this, on)
        if (on && !AutoStart.canLaunchDirectly(this)) {
            AlertDialog.Builder(this)
                .setTitle("다른 앱 위에 표시 허용")
                .setMessage("Android 10 이상에서는 휴대폰이 켜질 때 앱을 바로 열려면 " +
                    "'다른 앱 위에 표시' 권한이 필요해요.\n\n" +
                    "다음 화면에서 'YmPAD1'을 찾아 허용해 주세요.\n\n" +
                    "허용하지 않으면 켜질 때 '탭해서 열기' 알림만 떠요.")
                .setPositiveButton("허용하러 가기") { _, _ -> openOverlaySettings() }
                .setNegativeButton("알림으로 열기") { _, _ -> askNotificationPermission() }
                .show()
        } else if (on) {
            askNotificationPermission()
        }
        notifyAutoStart()
    }

    private fun openOverlaySettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notiPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onDestroy() {
        ble.close()
        webView.removeJavascriptInterface("AndroidBle")
        webView.destroy()
        super.onDestroy()
    }

    // ---------------- 웹 화면에서 부르는 함수들 ----------------
    inner class Bridge {
        @JavascriptInterface
        fun connect() {
            runOnUiThread { startConnectFlow(choose = false) }
        }

        /** 저장된 장치를 무시하고 장치 선택 창을 띄움 */
        @JavascriptInterface
        fun chooseDevice() {
            runOnUiThread { startConnectFlow(choose = true) }
        }

        @JavascriptInterface
        fun forgetDevice() {
            runOnUiThread { ble.forgetDevice() }
        }

        /** 저장된 장치 이름 (없으면 빈 문자열) */
        @JavascriptInterface
        fun getSavedDevice(): String = ble.savedName

        /** 화면 제목 옆에 보여줄 앱 버전 (build.gradle의 versionName) */
        @JavascriptInterface
        fun getVersion(): String = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (e: Exception) { "" }

        /** 휴대폰이 켜지면 자동 실행: off / ok / need_overlay */
        @JavascriptInterface
        fun getAutoStart(): String = AutoStart.status(this@MainActivity)

        @JavascriptInterface
        fun setAutoStart(on: Boolean) {
            runOnUiThread { enableAutoStart(on) }
        }

        @JavascriptInterface
        fun openAutoStartPermission() {
            runOnUiThread { openOverlaySettings() }
        }

        @JavascriptInterface
        fun disconnect() {
            runOnUiThread { ble.disconnect() }
        }

        /** hex 문자열(예: "130201300703")을 장치로 보냄. 연결돼 있지 않으면 false */
        @JavascriptInterface
        fun write(hex: String): Boolean {
            val bytes = hexToBytes(hex) ?: return false
            return ble.write(bytes)
        }

        @JavascriptInterface
        fun setAutoReconnect(on: Boolean) {
            ble.autoReconnect = on
        }

        @JavascriptInterface
        fun setKeepScreenOn(on: Boolean) {
            runOnUiThread {
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        @JavascriptInterface
        fun vibrate(ms: Int) {
            vibrateOnce(ms.coerceIn(1, 200).toLong())
        }

        @JavascriptInterface
        fun isConnected(): Boolean = ble.isConnected
    }

    // ---------------- 권한 · 블루투스 켜기 ----------------
    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun startConnectFlow(choose: Boolean) {
        forcePicker = choose
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
        else ensureReadyThenScan()
    }

    private fun bluetoothAdapter(): BluetoothAdapter? =
        (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    @SuppressLint("MissingPermission")
    private fun ensureReadyThenScan() {
        val adapter = bluetoothAdapter()
        if (adapter == null) {
            ble.emitState("error", "", "이 휴대폰은 블루투스를 지원하지 않아요")
            return
        }
        if (!adapter.isEnabled) {
            // 부팅 직후에는 블루투스가 아직 켜지는 중일 수 있음 → 최대 20초 기다렸다가 다시 시도
            if (fromBoot && btWaitTries < 10 && System.currentTimeMillis() - launchedAt < 60_000) {
                btWaitTries++
                ble.emitState("connecting", ble.savedName, "")
                webView.postDelayed({ ensureReadyThenScan() }, 2000)
                return
            }
            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        // Android 11 이하는 위치(GPS)가 꺼져 있으면 BLE 검색 결과가 나오지 않음
        val locationOk = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ||
            LocationManagerCompat.isLocationEnabled(getSystemService(Context.LOCATION_SERVICE) as LocationManager)

        // 마지막으로 연결한 장치가 있으면 선택 창 없이 바로 연결
        // (Android 8 이상은 검색 없이 바로, Android 7 이하는 저장된 장치만 짧게 검색해서 연결)
        if (!forcePicker && ble.savedName.isNotEmpty() && (!ble.needsScanForSaved || locationOk)) {
            if (ble.connectSaved()) return
        }
        forcePicker = false
        if (!locationOk) {
            ble.emitState("error", "", "위치(GPS)를 켜야 장치를 찾고 연결할 수 있어요 (Android 11 이하)")
            return
        }
        ble.startScanAndPick()
    }

    // ---------------- 진동 ----------------
    @Suppress("DEPRECATION")
    private fun vibrateOnce(ms: Long) {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator != null && vibrator.hasVibrator()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                vibrator.vibrate(ms)   // Android 7 이하
            }
        }
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.filter { !it.isWhitespace() }
        if (clean.length % 2 != 0) return null
        return try {
            ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (e: NumberFormatException) {
            null
        }
    }
}
