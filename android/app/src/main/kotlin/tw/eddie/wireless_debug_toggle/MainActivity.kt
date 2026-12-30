package tw.eddie.wireless_debug_toggle

import android.Manifest
import android.app.NotificationManager
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {

    companion object {
        private const val CHANNEL = "tw.eddie/adbwifi"
        private const val EVENT_CHANNEL = "tw.eddie/adbwifi_events"
        private const val REQ_LOCATION = 1
        private const val REQ_NOTIFY = 2
    }

    private var eventSink: EventChannel.EventSink? = null
    private val listener: () -> Unit = { pushStatus() }

    // 更新下載進度（0..100），null 表示沒有在下載
    @Volatile private var updateProgress: Int? = null
    private var pendingUpdate: UpdateInfo? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        EventChannel(flutterEngine.dartExecutor.binaryMessenger, EVENT_CHANNEL)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    eventSink = events
                    pushStatus()
                }

                override fun onCancel(arguments: Any?) {
                    eventSink = null
                }
            })

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getStatus" -> result.success(status())
                    "setEnabled", "setDevEnabled", "setUsbEnabled", "setAuthTimeoutDisabled" -> {
                        val on = call.argument<Boolean>("on") == true
                        try {
                            when (call.method) {
                                "setEnabled" -> AdbWifi.setEnabled(this, on)
                                "setDevEnabled" -> AdbWifi.setDevEnabled(this, on)
                                "setUsbEnabled" -> AdbWifi.setUsbEnabled(this, on)
                                else -> AdbWifi.setAuthTimeoutDisabled(this, on)
                            }
                            result.success(true)
                        } catch (e: SecurityException) {
                            result.error("NO_PERMISSION", e.message, null)
                        }
                    }
                    "setAutoEnable" -> {
                        val ssid = AdbWifiMonitor.ssid
                        if (ssid == null) {
                            result.error("NO_SSID", "讀不到目前的 Wi-Fi 名稱", null)
                        } else {
                            AdbWifi.setAutoWifi(this, ssid, call.argument<Boolean>("on") == true)
                            result.success(true)
                        }
                    }
                    "setNotify" -> {
                        val on = call.argument<Boolean>("on") == true
                        AdbWifi.setNotifyOn(this, on)
                        if (on) {
                            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY)
                            }
                            StatusService.start(this)
                        } else {
                            StatusService.stop(this)
                        }
                        result.success(null)
                    }
                    "addTile" -> requestAddTile(result)
                    "requestLocation" -> {
                        requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOCATION)
                        result.success(null)
                    }
                    "checkUpdate" -> Thread {
                        val r: Any? = try {
                            UpdateManager.checkLatest(this)?.also { pendingUpdate = it }?.let {
                                mapOf("version" to it.version, "notes" to it.notes)
                            }
                        } catch (e: Exception) {
                            mapOf("error" to (e.message ?: e.javaClass.simpleName))
                        }
                        runOnUiThread { result.success(r) }
                    }.start()
                    "startUpdate" -> startUpdate(result)
                    "openWifiPanel" -> {
                        try {
                            startActivity(AdbWifi.wifiPanelIntent())
                        } catch (e: android.content.ActivityNotFoundException) {
                            startActivity(AdbWifi.wifiSettingsIntent())
                        }
                        result.success(null)
                    }
                    "openWirelessDebugSettings" -> {
                        val openedDirect = try {
                            startActivity(AdbWifi.wirelessDebugSettingsIntent())
                            true
                        } catch (_: Exception) {
                            try {
                                startActivity(AdbWifi.devSettingsIntent())
                            } catch (_: Exception) { }
                            false
                        }
                        result.success(openedDirect)
                    }
                    "restartScan" -> {
                        AdbWifiMonitor.restartDiscovery()
                        result.success(null)
                    }
                    "openAppSettings" -> {
                        openAppSettings()
                        result.success(null)
                    }
                    "openAutostartSettings" -> {
                        runCatching { startActivity(AdbWifi.autostartSettingsIntent()) }.onFailure { openAppSettings() }
                        result.success(null)
                    }
                    else -> result.notImplemented()
                }
            }
    }

    private fun openAppSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    override fun onResume() {
        super.onResume()
        AdbWifiMonitor.acquire(this, listener)
        // 開機時在背景註冊會讀不到 Wi-Fi 名稱，回到前景要重新註冊才拿得到
        if (AdbWifiMonitor.ssid == null) AdbWifiMonitor.reregisterNetwork()
        // 服務可能被系統清掉，回到 App 時補啟動
        if (AdbWifi.isNotifyOn(this)) StatusService.start(this)
        pushStatus()
    }

    override fun onPause() {
        AdbWifiMonitor.release(listener)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION) AdbWifiMonitor.reregisterNetwork()
        pushStatus()
    }

    private fun pushStatus() {
        val sink = eventSink ?: return
        runOnUiThread { eventSink?.let { if (it === sink) it.success(status()) } }
    }

    private fun status(): Map<String, Any?> {
        val lm = getSystemService(LocationManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        return mapOf(
            "enabled" to AdbWifi.isEnabled(this),
            "devEnabled" to AdbWifi.isDevEnabled(this),
            "usbEnabled" to AdbWifi.isUsbEnabled(this),
            "authTimeoutDisabled" to AdbWifi.isAuthTimeoutDisabled(this),
            "wifiOn" to AdbWifi.isWifiOn(this),
            "ssid" to AdbWifiMonitor.ssid,
            "ip" to AdbWifiMonitor.ip,
            "port" to AdbWifiMonitor.port,
            "connectPort" to AdbWifiMonitor.connectPort,
            "pairingPort" to AdbWifiMonitor.pairingPort,
            "canWrite" to AdbWifi.canWrite(this),
            "hasLocation" to (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED),
            "hasBackgroundLocation" to (checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED),
            "locationOn" to lm.isLocationEnabled,
            "notifyOn" to AdbWifi.isNotifyOn(this),
            "autoWifi" to AdbWifi.autoWifi(this).sorted(),
            "autostartBlocked" to AdbWifi.isAutostartBlocked(this),
            "notifyAllowed" to nm.areNotificationsEnabled(),
            "version" to UpdateManager.currentVersion(this),
            "updateProgress" to updateProgress,
        )
    }

    /** 下載、驗證、交給系統安裝器；結果字串給 Dart 顯示 */
    private fun startUpdate(result: MethodChannel.Result) {
        val info = pendingUpdate ?: return result.success("no_update")
        if (updateProgress != null) return result.success("busy")
        if (!UpdateManager.canInstall(this)) {
            UpdateManager.openInstallPermissionSettings(this)
            return result.success("need_permission")
        }
        updateProgress = 0
        pushStatus()
        result.success("started")
        Thread {
            try {
                val apk = UpdateManager.download(this, info) {
                    if (it != updateProgress) {
                        updateProgress = it
                        pushStatus()
                    }
                }
                runOnUiThread { UpdateManager.install(this, apk) }
            } catch (e: Exception) {
                runOnUiThread {
                    android.widget.Toast.makeText(this, "更新失敗：${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            } finally {
                updateProgress = null
                pushStatus()
            }
        }.start()
    }

    /** Android 13+ 可直接跳出「加入控制中心」對話框 */
    private fun requestAddTile(result: MethodChannel.Result) {
        if (Build.VERSION.SDK_INT < 33) {
            result.success("unsupported")
            return
        }
        val sbm = getSystemService(StatusBarManager::class.java)
        sbm.requestAddTileService(
            ComponentName(this, AdbWifiTileService::class.java),
            "無線偵錯",
            Icon.createWithResource(this, R.drawable.ic_stat_on),
            mainExecutor,
        ) { code ->
            result.success(
                when (code) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "added"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "already"
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> "declined"
                    else -> "error:$code"
                }
            )
        }
    }
}
