package tw.eddie.wireless_debug_toggle

import android.content.Context
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * 固定 Port 轉接：adbd 的無線偵錯 Port 每次重開機都會變，沒有 root 無法固定，
 * 所以由 App 監聽 5555（adb connect 的預設 Port），原封不動轉給 adbd 當下的 Port。
 * 配對驗證與 TLS 加密仍由 adbd 負責，未配對的電腦一樣連不上。
 */
object AdbRelay {
    const val PORT = 5555
    private const val MAX_CONNECTIONS = 8

    @Volatile var running = false
        private set
    private var server: ServerSocket? = null
    private val conns = ArrayDeque<Pair<Socket, Socket>>()

    @Synchronized
    fun start(ctx: Context) {
        if (server != null) return
        val app = ctx.applicationContext
        val s = ServerSocket()
        server = s
        thread(name = "adb-relay", isDaemon = true) {
            try {
                s.reuseAddress = true
                s.bind(InetSocketAddress(PORT))
                setRunning(s, true)
                while (true) {
                    val client = s.accept()
                    thread(name = "adb-relay-conn", isDaemon = true) { relay(app, client) }
                }
            } catch (_: IOException) {
                // Port 被占用或服務停止
            } finally {
                setRunning(s, false)
            }
        }
    }

    @Synchronized
    fun stop() {
        server?.close()
        server = null
        conns.forEach { (a, b) -> close(a, b) }
        conns.clear()
    }

    private fun setRunning(s: ServerSocket, on: Boolean) {
        synchronized(this) {
            if (server !== s) return // 已被 stop() 或新的一輪取代
            running = on
            if (!on) {
                s.close()
                server = null
            }
        }
        AdbWifiMonitor.notifyChanged()
    }

    private fun relay(app: Context, client: Socket) {
        val upstream = Socket()
        try {
            val port = AdbWifiMonitor.port
            // 只接受從 Wi-Fi 介面進來的連線，不對行動網路開放
            if (port == null || AdbWifi.isEnabled(app) != true ||
                client.localAddress.hostAddress != AdbWifiMonitor.ip
            ) return
            upstream.connect(InetSocketAddress("127.0.0.1", port), 2000)
            client.tcpNoDelay = true
            upstream.tcpNoDelay = true
            synchronized(this) {
                if (server == null) return
                // 電腦睡眠或斷網時收不到結束訊號，滿了就淘汰最舊的
                if (conns.size >= MAX_CONNECTIONS) conns.removeFirst().let { (a, b) -> close(a, b) }
                conns.addLast(client to upstream)
            }
            thread(name = "adb-relay-up", isDaemon = true) { pump(client, upstream) }
            pump(upstream, client)
        } catch (_: IOException) {
        } finally {
            close(client, upstream)
            synchronized(this) { conns.removeAll { it.first === client } }
        }
    }

    private fun pump(from: Socket, to: Socket) {
        try {
            from.getInputStream().copyTo(to.getOutputStream(), 64 * 1024)
        } catch (_: IOException) {
        } finally {
            close(from, to)
        }
    }

    private fun close(a: Socket, b: Socket) {
        runCatching { a.close() }
        runCatching { b.close() }
    }
}
