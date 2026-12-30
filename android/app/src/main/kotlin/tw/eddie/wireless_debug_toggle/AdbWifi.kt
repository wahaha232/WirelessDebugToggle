package tw.eddie.wireless_debug_toggle

import android.Manifest
import android.app.AppOpsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** 讀寫開發者模式／無線偵錯的系統設定 */
object AdbWifi {
    const val KEY = "adb_wifi_enabled"
    const val DEV_KEY = Settings.Global.DEVELOPMENT_SETTINGS_ENABLED
    const val USB_KEY = Settings.Global.ADB_ENABLED
    const val AUTH_TIMEOUT_KEY = "adb_allowed_connection_time"
    private const val DEFAULT_AUTH_TIMEOUT_MS = 604_800_000L
    private const val PREFS = "settings"
    private const val PREF_NOTIFY = "notify_enabled"
    private const val PREF_AUTO_WIFI = "auto_enable_ssids"
    private const val PREF_BOOT_HANDLED = "auto_enable_boot"

    fun isEnabled(ctx: Context): Boolean? = read(ctx, KEY)
    fun isDevEnabled(ctx: Context): Boolean? = read(ctx, DEV_KEY)
    fun isUsbEnabled(ctx: Context): Boolean? = read(ctx, USB_KEY)

    /** 0 表示停用逾時（憑證永不過期），預設 604800000 ms（7 天） */
    fun isAuthTimeoutDisabled(ctx: Context): Boolean? = try {
        Settings.Global.getLong(ctx.contentResolver, AUTH_TIMEOUT_KEY, DEFAULT_AUTH_TIMEOUT_MS) == 0L
    } catch (_: Exception) {
        null
    }

    @Throws(SecurityException::class)
    fun setAuthTimeoutDisabled(ctx: Context, disabled: Boolean) {
        Settings.Global.putLong(
            ctx.contentResolver,
            AUTH_TIMEOUT_KEY,
            if (disabled) 0L else DEFAULT_AUTH_TIMEOUT_MS,
        )
    }

    private fun read(ctx: Context, key: String): Boolean? = try {
        Settings.Global.getInt(ctx.contentResolver, key) == 1
    } catch (e: Exception) {
        null
    }

    fun canWrite(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** 無線偵錯依附在開發者模式之下，開啟時一併打開開發者模式 */
    @Throws(SecurityException::class)
    fun setEnabled(ctx: Context, on: Boolean) {
        if (on) Settings.Global.putInt(ctx.contentResolver, DEV_KEY, 1)
        Settings.Global.putInt(ctx.contentResolver, KEY, if (on) 1 else 0)
    }

    /** USB 偵錯同樣依附在開發者模式之下 */
    @Throws(SecurityException::class)
    fun setUsbEnabled(ctx: Context, on: Boolean) {
        if (on) Settings.Global.putInt(ctx.contentResolver, DEV_KEY, 1)
        Settings.Global.putInt(ctx.contentResolver, USB_KEY, if (on) 1 else 0)
    }

    /** 關閉開發者模式時一併關閉無線偵錯 */
    @Throws(SecurityException::class)
    fun setDevEnabled(ctx: Context, on: Boolean) {
        if (!on) Settings.Global.putInt(ctx.contentResolver, KEY, 0)
        Settings.Global.putInt(ctx.contentResolver, DEV_KEY, if (on) 1 else 0)
    }

    fun isWifiOn(ctx: Context): Boolean =
        ctx.getSystemService(WifiManager::class.java).isWifiEnabled

    /**
     * Android 10 起一般 App 不能直接開關 Wi-Fi／切換網路，
     * 改叫出系統的 Wi-Fi 面板（開關＋網路清單）。minSdk 30 一定有這個面板。
     */
    fun wifiPanelIntent(): Intent =
        Intent(Settings.Panel.ACTION_WIFI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** ROM 若拿掉面板時的備案：Wi-Fi 設定頁 */
    fun wifiSettingsIntent(): Intent =
        Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** 直接開啟系統「無線偵錯」原始頁面（繞過開發人員選項） */
    fun wirelessDebugSettingsIntent(): Intent =
        Intent(Intent.ACTION_MAIN).apply {
            setClassName("com.android.settings", "com.android.settings.SubSettings")
            putExtra(":settings:show_fragment", "com.android.settings.development.WirelessDebuggingFragment")
            putExtra(":settings:show_fragment_title", "無線偵錯")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /** ROM 不允許直接開 SubSettings 時的備案：開發人員選項 */
    fun devSettingsIntent(): Intent =
        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /**
     * 小米／HyperOS 的「自啟動」是否被關閉。系統沒有公開 API，只能讀 MIUI 自訂的 AppOp 10008；
     * 其他廠牌或讀不到時一律回傳 false，寧可不提醒也不誤報。
     */
    fun isAutostartBlocked(ctx: Context): Boolean = Build.MANUFACTURER.equals("Xiaomi", true) && try {
        AppOpsManager::class.java
            .getMethod("checkOpNoThrow", Int::class.java, Int::class.java, String::class.java)
            .invoke(ctx.getSystemService(AppOpsManager::class.java), 10008, android.os.Process.myUid(), ctx.packageName) ==
            AppOpsManager.MODE_IGNORED
    } catch (_: Exception) {
        false
    }

    fun autostartSettingsIntent(): Intent =
        Intent("miui.intent.action.OP_AUTO_START").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---------- 重開機後自動開啟（只限使用者指定的 Wi-Fi，預設沒有任何一個） ----------

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoWifi(ctx: Context): Set<String> = prefs(ctx).getStringSet(PREF_AUTO_WIFI, null).orEmpty()

    fun setAutoWifi(ctx: Context, ssid: String, on: Boolean) {
        val now = autoWifi(ctx)
        prefs(ctx).edit().putStringSet(PREF_AUTO_WIFI, if (on) now + ssid else now - ssid).apply()
        markBootHandled(ctx) // 從下次重開機才生效，不影響目前的開關
    }

    private fun bootCount(ctx: Context) = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)

    /** 每次開機只處理一次，之後使用者手動關閉就不會再被打開 */
    fun markBootHandled(ctx: Context) = prefs(ctx).edit().putInt(PREF_BOOT_HANDLED, bootCount(ctx)).apply()

    fun shouldAutoEnable(ctx: Context, ssid: String?): Boolean =
        ssid != null && ssid in autoWifi(ctx) && isDevEnabled(ctx) == true &&
            prefs(ctx).getInt(PREF_BOOT_HANDLED, -1) != bootCount(ctx)

    fun isNotifyOn(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_NOTIFY, false)

    fun setNotifyOn(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_NOTIFY, on).apply()
}

/**
 * 共用的即時狀態來源：Wi-Fi SSID / IP（NetworkCallback）、adbd 的 Port（mDNS）、
 * 以及兩個系統設定的變更（ContentObserver）。
 * 主畫面、快捷磚、常駐通知各自 acquire/release，最後一個釋放時才停止偵測。
 */
object AdbWifiMonitor {
    private const val SERVICE_TYPE = "_adb-tls-connect._tcp"
    private const val PAIRING_SERVICE_TYPE = "_adb-tls-pairing._tcp"

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private var refs = 0
    private val listeners = LinkedHashSet<() -> Unit>()

    @Volatile var ssid: String? = null
        private set
    @Volatile var ip: String? = null
        private set

    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var observer: ContentObserver? = null
    private var wifiReceiver: BroadcastReceiver? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var pairingDiscovery: NsdManager.DiscoveryListener? = null

    // mDNS 掃到的 adb 服務：服務名稱 -> (IP, Port, 更新時間)
    private data class ServiceEntry(val ip: String, val port: Int, val updatedAt: Long)

    private val services = HashMap<String, ServiceEntry>()
    private val pairingServices = HashMap<String, ServiceEntry>()
    private val resolveQueue = ArrayDeque<Pair<Boolean, NsdServiceInfo>>()
    private var resolving = false
    private var resolveTimeout: Runnable? = null
    // API 34+ 使用 ServiceInfoCallback，避免舊版 resolveService 網路切換時永久無回應卡死
    private val infoCallbacks = HashMap<String, NsdManager.ServiceInfoCallback>()
    private val pairingInfoCallbacks = HashMap<String, NsdManager.ServiceInfoCallback>()
    private val io = Executors.newSingleThreadExecutor()
    private var lastAdbEnabled: Boolean? = null
    // 用 generation 序號序列化 NSD 非同步回呼與 stopDiscovery()，避免殘留未反註冊的 callback
    private var discoveryGen = 0
    private var multicastReleaseRunnable: Runnable? = null

    // 看門狗：adbd 換 Port 時 mDNS 不一定會送出 lost/updated 事件（HyperOS 常見），
    // 所以定期探測目前顯示的 Port，關閉了就重新掃描；掃不到 Port 時也定期重掃。
    // 已取得有效 Port 時拉長探測間隔以降低背景喚醒耗電。
    private const val WATCHDOG_SEARCH_MS = 15_000L
    private const val WATCHDOG_SEARCH_MAX_MS = 240_000L
    private const val WATCHDOG_ALIVE_MS = 45_000L
    private const val MULTICAST_WINDOW_MS = 10_000L
    // 一直找不到 Port 時逐次加倍，避免 multicast lock 幾乎常駐
    private var searchDelay = WATCHDOG_SEARCH_MS
    // 只有曾經成功連上本機 adbd Port，才把「連不上」當成 Port 已失效（避免 SELinux 擋探測時誤判）
    @Volatile private var probeWorks = false
    private val watchdog = object : Runnable {
        override fun run() {
            if (refs == 0) return
            val enabled = AdbWifi.isEnabled(app) == true
            val hasIp = ip != null
            if (!enabled || !hasIp) {
                // 不再排下一次：重新開啟或取得 IP 時 startDiscovery() 會重新啟動看門狗
                stopDiscovery()
                return
            }
            val cur = port
            if (cur == null) {
                searchDelay = (searchDelay * 2).coerceAtMost(WATCHDOG_SEARCH_MAX_MS)
                rescan()
                return
            }
            searchDelay = WATCHDOG_SEARCH_MS
            main.postDelayed(this, WATCHDOG_ALIVE_MS)
            io.execute {
                val alive = isLocalPortOpen(cur)
                if (alive) {
                    probeWorks = true
                } else if (probeWorks) {
                    main.post {
                        // 舊 Port 已關閉：立刻丟掉，避免繼續顯示錯的 Port
                        synchronized(services) { services.values.removeAll { it.port == cur } }
                        restartDiscovery()
                    }
                }
            }
        }
    }

    /** 只取本機 IP 最新更新的服務，避免顯示到同網段其他手機或殘留舊 Port */
    val port: Int?
        get() {
            val myIp = ip ?: return null
            return synchronized(services) {
                services.values.filter { it.ip == myIp }.maxByOrNull { it.updatedAt }?.port
            }
        }

    /** 給電腦連線用的 Port：固定 Port 可用時優先，重開機後不會變 */
    val connectPort: Int?
        get() = port?.let { if (AdbRelay.running) AdbRelay.PORT else it }

    /** 只取本機 IP 最新更新的配對服務 Port（開啟「使用配對碼配對裝置」時出現） */
    val pairingPort: Int?
        get() {
            val myIp = ip ?: return null
            return synchronized(pairingServices) {
                pairingServices.values.filter { it.ip == myIp }.maxByOrNull { it.updatedAt }?.port
            }
        }

    fun acquire(ctx: Context, listener: () -> Unit) {
        main.post {
            app = ctx.applicationContext
            listeners += listener
            if (refs++ == 0) start()
            listener()
        }
    }

    fun release(listener: () -> Unit) {
        main.post {
            if (listeners.remove(listener) && --refs == 0) stop()
        }
    }

    /** 位置權限要在註冊時就具備，SSID 才不會被遮蔽，所以授權後重新註冊 */
    fun reregisterNetwork() = main.post {
        if (refs == 0) return@post
        unregisterNetwork()
        registerNetwork()
    }

    fun restartDiscovery() = main.post {
        searchDelay = WATCHDOG_SEARCH_MS
        clearServices()
        rescan()
    }

    /** 重新掃描但保留已知服務（port 只取本機 IP 的項目，不會顯示到別的網路） */
    private fun rescan() {
        if (refs == 0) return
        stopDiscovery()
        if (AdbWifi.isEnabled(app) == true && ip != null) startDiscovery()
        notifyChanged()
    }

    private fun clearServices() {
        synchronized(services) { services.clear() }
        synchronized(pairingServices) { pairingServices.clear() }
    }

    // 內容真的有變才通知，避免訊號強度、mDNS 更新等事件一直重畫通知與畫面
    private var lastShown: List<Any?>? = null

    fun notifyChanged() = main.post {
        if (refs == 0) return@post
        val now = listOf(
            ssid, ip, port, connectPort, pairingPort, AdbWifi.isWifiOn(app), AdbWifi.isEnabled(app),
            AdbWifi.isDevEnabled(app), AdbWifi.isUsbEnabled(app), AdbWifi.isAuthTimeoutDisabled(app),
        )
        if (now == lastShown) return@post
        lastShown = now
        listeners.toList().forEach { it() }
    }

    private fun start() {
        lastAdbEnabled = AdbWifi.isEnabled(app)
        searchDelay = WATCHDOG_SEARCH_MS
        lastShown = null // 停止時已清掉 IP，留著舊紀錄會把恢復後的第一次更新誤判成沒變
        registerNetwork() // 取得 IP 後才開始掃描
        val obs = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                val nowEnabled = AdbWifi.isEnabled(app)
                val changed = nowEnabled != lastAdbEnabled
                lastAdbEnabled = nowEnabled
                if (changed) {
                    if (nowEnabled == true) {
                        // 無線偵錯剛打開時，adbd 需要短暫時間啟動並廣播 mDNS
                        restartDiscovery()
                        main.postDelayed({
                            if (refs > 0 && AdbWifi.isEnabled(app) == true && port == null) {
                                restartDiscovery()
                            }
                        }, 1500)
                    } else {
                        stopDiscovery()
                        clearServices()
                    }
                }
                notifyChanged()
            }
        }
        app.contentResolver.registerContentObserver(Settings.Global.getUriFor(AdbWifi.KEY), false, obs)
        app.contentResolver.registerContentObserver(Settings.Global.getUriFor(AdbWifi.DEV_KEY), false, obs)
        app.contentResolver.registerContentObserver(Settings.Global.getUriFor(AdbWifi.USB_KEY), false, obs)
        app.contentResolver.registerContentObserver(Settings.Global.getUriFor(AdbWifi.AUTH_TIMEOUT_KEY), false, obs)
        observer = obs
        // Wi-Fi 開關狀態變更（系統廣播，不需要額外權限）
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                notifyChanged()
            }
        }
        app.registerReceiver(rcv, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION), Context.RECEIVER_NOT_EXPORTED)
        wifiReceiver = rcv
    }

    private fun stop() {
        observer?.let { app.contentResolver.unregisterContentObserver(it) }
        observer = null
        wifiReceiver?.let { runCatching { app.unregisterReceiver(it) } }
        wifiReceiver = null
        stopDiscovery()
        unregisterNetwork()
        // 停止期間收不到斷線事件，留著舊值下次會顯示錯的 IP
        wifiNetwork = null
        ssid = null
        ip = null
    }

    // ---------- Wi-Fi：SSID / IP ----------

    private var wifiNetwork: Network? = null

    // 系統開機時會因為還沒連上 Wi-Fi 而關掉無線偵錯；連上指定的 Wi-Fi 後重新打開
    private const val AUTO_ENABLE_DELAY_MS = 5_000L
    private const val AUTO_ENABLE_MAX_TRIES = 3
    private var autoTries = 0
    private val autoEnable = object : Runnable {
        override fun run() {
            if (refs == 0 || ip == null || !AdbWifi.shouldAutoEnable(app, ssid)) return
            if (AdbWifi.isEnabled(app) == true || autoTries >= AUTO_ENABLE_MAX_TRIES) {
                AdbWifi.markBootHandled(app)
                return
            }
            autoTries++
            runCatching { AdbWifi.setEnabled(app, true) }
            main.postDelayed(this, AUTO_ENABLE_DELAY_MS) // 確認沒有又被系統關掉
        }
    }

    private fun scheduleAutoEnable() {
        main.removeCallbacks(autoEnable)
        main.postDelayed(autoEnable, AUTO_ENABLE_DELAY_MS)
    }

    private fun registerNetwork() {
        if (netCallback != null) return
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val info = caps.transportInfo as? WifiInfo ?: return
                val newSsid = info.ssid?.trim('"')?.takeUnless { it.isBlank() || it == "<unknown ssid>" }
                if (newSsid == ssid) return // 訊號強度變化也會進來，名稱沒變就不用處理
                ssid = newSsid
                scheduleAutoEnable()
                notifyChanged()
            }

            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                val newIp = lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address }?.hostAddress
                wifiNetwork = network
                if (newIp == ip) return
                ip = newIp
                // 切換網路或重新取得 IP 時重啟 mDNS，避免舊網路的解析回呼卡死
                searchDelay = WATCHDOG_SEARCH_MS
                scheduleAutoEnable()
                rescan()
            }

            override fun onLost(network: Network) {
                // 切換 Wi-Fi 時舊網路可能比新網路晚斷，不能把新網路的 IP 清掉
                if (network != wifiNetwork) return
                wifiNetwork = null
                ssid = null
                ip = null
                stopDiscovery()
                clearServices()
                notifyChanged()
            }
        }
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        cm.registerNetworkCallback(req, cb, main)
        netCallback = cb
    }

    private fun unregisterNetwork() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        netCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        netCallback = null
    }

    // ---------- mDNS：找出 adbd 廣播的 Port ----------

    private fun acquireMulticastWindow() {
        releaseMulticastLock()
        multicastLock = app.getSystemService(WifiManager::class.java)
            .createMulticastLock("adbwifi").apply { setReferenceCounted(false); acquire() }
        val r = Runnable { releaseMulticastLock() }
        multicastReleaseRunnable = r
        main.postDelayed(r, MULTICAST_WINDOW_MS)
    }

    private fun releaseMulticastLock() {
        multicastReleaseRunnable?.let { main.removeCallbacks(it) }
        multicastReleaseRunnable = null
        multicastLock?.let { if (it.isHeld) runCatching { it.release() } }
        multicastLock = null
    }

    private fun startDiscovery() {
        if (discovery != null) return
        val gen = ++discoveryGen
        acquireMulticastWindow()
        main.postDelayed(watchdog, searchDelay)
        main.postDelayed(localScan, LOCAL_SCAN_DELAY_MS)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                main.post { if (gen == discoveryGen) discovery = null }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    if (gen != discoveryGen) return@post
                    if (Build.VERSION.SDK_INT >= 34) {
                        registerInfoCallback(info, isPairing = false, gen = gen)
                    } else {
                        synchronized(resolveQueue) { resolveQueue.addLast(false to info) }
                        resolveNext()
                    }
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                main.post {
                    if (gen != discoveryGen) return@post
                    val name = info.serviceName
                    val existing = synchronized(services) { services[name] }
                    if (existing != null && AdbWifi.isEnabled(app) == true) {
                        // mDNS TTL 到期常會誤觸 onServiceLost，先探測本機 Port 是否仍在監聽
                        io.execute {
                            val alive = isLocalPortOpen(existing.port)
                            if (alive) probeWorks = true
                            if (!alive) {
                                main.post {
                                    if (gen != discoveryGen) return@post
                                    synchronized(services) {
                                        if (services[name] == existing) services.remove(name)
                                    }
                                    unregisterInfoCallback(name, isPairing = false)
                                    notifyChanged()
                                }
                            }
                        }
                        return@post
                    }
                    synchronized(services) { services.remove(name) }
                    unregisterInfoCallback(name, isPairing = false)
                    notifyChanged()
                }
            }
        }
        discovery = listener
        val nsd = app.getSystemService(NsdManager::class.java)
        nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)

        // 同時監聽配對服務 _adb-tls-pairing._tcp，供配對碼卡片顯示配對埠
        val pListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                main.post { if (gen == discoveryGen) pairingDiscovery = null }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(info: NsdServiceInfo) {
                main.post {
                    if (gen != discoveryGen) return@post
                    if (Build.VERSION.SDK_INT >= 34) {
                        registerInfoCallback(info, isPairing = true, gen = gen)
                    } else {
                        synchronized(resolveQueue) { resolveQueue.addLast(true to info) }
                        resolveNext()
                    }
                }
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                main.post {
                    if (gen != discoveryGen) return@post
                    val name = info.serviceName
                    synchronized(pairingServices) { pairingServices.remove(name) }
                    unregisterInfoCallback(name, isPairing = true)
                    notifyChanged()
                }
            }
        }
        pairingDiscovery = pListener
        runCatching { nsd.discoverServices(PAIRING_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, pListener) }
    }

    // 備援：重開機後 mDNS 可能一直沒有回應（HyperOS 實測），改為直接掃描本機 Port
    private const val LOCAL_SCAN_DELAY_MS = 3_000L
    private const val LOCAL_SCAN_NAME = "local-scan"
    private val LOCAL_PORTS = 32768..60999 // 系統的動態 Port 範圍，adbd 的 Port 由此分配
    private var scanning = false
    private val localScan = Runnable {
        val myIp = ip
        if (scanning || refs == 0 || myIp == null || port != null) return@Runnable
        scanning = true
        val gen = discoveryGen
        thread(name = "adb-port-scan", isDaemon = true) {
            val found = LOCAL_PORTS.firstOrNull { isAdbTlsPort(it) }
            main.post {
                scanning = false
                if (found == null || gen != discoveryGen || port != null) return@post
                synchronized(services) {
                    services[LOCAL_SCAN_NAME] =
                        ServiceEntry(myIp, found, android.os.SystemClock.elapsedRealtime())
                }
                notifyChanged()
            }
        }
    }

    /** 送出 adb 的 CNXN 握手；無線偵錯的 Port 會回 STLS（要求 TLS），其他程式不會 */
    private fun isAdbTlsPort(port: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 200)
            s.soTimeout = 500
            val data = "host::\u0000".toByteArray()
            val cnxn = 0x4e584e43
            s.getOutputStream().write(
                ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(cnxn).putInt(0x01000001).putInt(0x100000)
                    .putInt(data.size).putInt(data.sumOf { it.toInt() }).putInt(cnxn.inv())
                    .put(data).array()
            )
            val reply = ByteArray(4)
            java.io.DataInputStream(s.getInputStream()).readFully(reply)
            String(reply, Charsets.US_ASCII) == "STLS"
        }
    } catch (_: Exception) {
        false
    }

    private fun isLocalPortOpen(port: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 350)
            true
        }
    } catch (_: Exception) {
        false
    }

    private fun registerInfoCallback(info: NsdServiceInfo, isPairing: Boolean, gen: Int) {
        if (Build.VERSION.SDK_INT < 34) return
        if (gen != discoveryGen) return
        val name = info.serviceName
        val nsd = app.getSystemService(NsdManager::class.java)
        val targetMap = if (isPairing) pairingServices else services
        val cbMap = if (isPairing) pairingInfoCallbacks else infoCallbacks
        unregisterInfoCallback(name, isPairing)
        val cb = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                main.post { unregisterInfoCallback(name, isPairing) }
            }

            override fun onServiceUpdated(updated: NsdServiceInfo) {
                val host = updated.hostAddresses.firstOrNull { it is Inet4Address }
                    ?: updated.hostAddresses.firstOrNull()
                host?.hostAddress?.let { addr ->
                    if (updated.port > 0) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        synchronized(targetMap) {
                            targetMap[updated.serviceName] = ServiceEntry(addr, updated.port, now)
                        }
                        notifyChanged()
                    }
                }
            }

            override fun onServiceLost() {
                if (isPairing) {
                    synchronized(pairingServices) { pairingServices.remove(name) }
                    notifyChanged()
                }
            }

            override fun onServiceInfoCallbackUnregistered() {}
        }
        synchronized(cbMap) { cbMap[name] = cb }
        runCatching { nsd.registerServiceInfoCallback(info, io, cb) }
            .onFailure { unregisterInfoCallback(name, isPairing) }
    }

    private fun unregisterInfoCallback(name: String, isPairing: Boolean) {
        if (Build.VERSION.SDK_INT < 34) return
        val cbMap = if (isPairing) pairingInfoCallbacks else infoCallbacks
        val cb = synchronized(cbMap) { cbMap.remove(name) } ?: return
        val nsd = app.getSystemService(NsdManager::class.java)
        runCatching { nsd.unregisterServiceInfoCallback(cb) }
    }

    private fun stopDiscovery() {
        discoveryGen++
        main.removeCallbacks(watchdog)
        main.removeCallbacks(localScan)
        val nsd = app.getSystemService(NsdManager::class.java)
        discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discovery = null
        pairingDiscovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        pairingDiscovery = null
        if (Build.VERSION.SDK_INT >= 34) {
            val cbs = synchronized(infoCallbacks) {
                infoCallbacks.values.toList().also { infoCallbacks.clear() }
            }
            cbs.forEach { runCatching { nsd.unregisterServiceInfoCallback(it) } }
            val pCbs = synchronized(pairingInfoCallbacks) {
                pairingInfoCallbacks.values.toList().also { pairingInfoCallbacks.clear() }
            }
            pCbs.forEach { runCatching { nsd.unregisterServiceInfoCallback(it) } }
        }
        resolveTimeout?.let { main.removeCallbacks(it) }
        resolveTimeout = null
        synchronized(resolveQueue) {
            resolveQueue.clear()
            resolving = false
        }
        releaseMulticastLock()
    }

    // NsdManager 舊版 API 同一時間只能解析一個服務，排隊並加上逾時保護避免永久卡死
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        val item = synchronized(resolveQueue) {
            if (resolving) return
            resolveQueue.removeFirstOrNull()?.also { resolving = true }
        } ?: return
        val (isPairing, next) = item
        val targetMap = if (isPairing) pairingServices else services

        var finished = false
        fun done() {
            synchronized(resolveQueue) {
                if (finished) return
                finished = true
                resolving = false
            }
            resolveTimeout?.let { main.removeCallbacks(it) }
            resolveTimeout = null
            resolveNext()
        }

        val timeout = Runnable { done() }
        resolveTimeout = timeout
        main.postDelayed(timeout, 6000)

        app.getSystemService(NsdManager::class.java).resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                done()
            }

            override fun onServiceResolved(info: NsdServiceInfo) {
                val host = info.host
                host?.hostAddress?.let { addr ->
                    val now = android.os.SystemClock.elapsedRealtime()
                    synchronized(targetMap) { targetMap[info.serviceName] = ServiceEntry(addr, info.port, now) }
                }
                notifyChanged()
                done()
            }
        })
    }
}
