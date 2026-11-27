package com.boxlog.app.clock

import android.os.SystemClock
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * 轻量 SNTP 校准。
 *
 * 水印时间 = 开机单调时钟 + 校准后的基准时间，用户修改系统时间不会影响取证时间。
 * 校准失败时回退系统时间，并在水印末尾加 `*` 标识。
 */
class NtpClock {

    @Volatile
    private var baseEpochMs: Long = 0L

    @Volatile
    private var baseElapsedMs: Long = 0L

    @Volatile
    var synced: Boolean = false
        private set

    @Volatile
    var lastSyncAtMs: Long = 0L
        private set

    /** 当前取证时间 */
    fun nowEpochMs(): Long {
        if (!synced) return System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        return baseEpochMs + (elapsed - baseElapsedMs)
    }

    fun sync() {
        Thread({
            for (host in SERVERS) {
                val serverTime = runCatching { query(host) }.getOrNull()
                if (serverTime != null) {
                    baseEpochMs = serverTime
                    baseElapsedMs = SystemClock.elapsedRealtime()
                    synced = true
                    lastSyncAtMs = System.currentTimeMillis()
                    return@Thread
                }
            }
            // UDP 123 常被仓库网络拦截，退回 HTTP 响应头的 Date（走 80/443，通常能通）
            for (url in HTTP_TIME_URLS) {
                val serverTime = runCatching { queryHttpDate(url) }.getOrNull()
                if (serverTime != null) {
                    baseEpochMs = serverTime
                    baseElapsedMs = SystemClock.elapsedRealtime()
                    synced = true
                    lastSyncAtMs = System.currentTimeMillis()
                    return@Thread
                }
            }
            synced = false
        }, "BoxLogNtp").apply { isDaemon = true }.start()
    }

    /** 用 HTTP 响应头里的 Date 作为授时源 */
    private fun queryHttpDate(url: String): Long? {
        val connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
        }
        return try {
            connection.connect()
            val sentAt = System.currentTimeMillis()
            val header = connection.getHeaderField("Date") ?: return null
            val receivedAt = System.currentTimeMillis()
            val format = java.text.SimpleDateFormat(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                java.util.Locale.US
            ).apply { timeZone = java.util.TimeZone.getTimeZone("GMT") }
            val serverMs = format.parse(header)?.time ?: return null
            serverMs + (receivedAt - sentAt) / 2
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /** 标准 48 字节 SNTP 请求，返回服务器时间（毫秒） */
    private fun query(host: String): Long? {
        DatagramSocket().use { socket ->
            socket.soTimeout = TIMEOUT_MS
            val address = InetAddress.getByName(host)
            val buffer = ByteArray(48)
            buffer[0] = 0b00100011 // LI = 0, VN = 4, Mode = 3 (client)
            val request = DatagramPacket(buffer, buffer.size, address, NTP_PORT)
            val sentAt = System.currentTimeMillis()
            socket.send(request)

            val response = DatagramPacket(buffer, buffer.size)
            socket.receive(response)
            val receivedAt = System.currentTimeMillis()

            val seconds = readU32(buffer, 40)
            val fraction = readU32(buffer, 44)
            val serverEpochMs = (seconds - NTP_EPOCH_DELTA) * 1000L +
                (fraction.toLong() * 1000L / 0x100000000L)
            // 用往返时间的一半作为单程延迟补偿
            val roundTrip = receivedAt - sentAt
            return serverEpochMs + roundTrip / 2
        }
    }

    private fun readU32(buffer: ByteArray, offset: Int): Long =
        ((buffer[offset].toLong() and 0xFF) shl 24) or
            ((buffer[offset + 1].toLong() and 0xFF) shl 16) or
            ((buffer[offset + 2].toLong() and 0xFF) shl 8) or
            (buffer[offset + 3].toLong() and 0xFF)

    companion object {
        private const val NTP_PORT = 123
        private const val TIMEOUT_MS = 1500
        /** 1900-01-01 到 1970-01-01 的秒数 */
        private const val NTP_EPOCH_DELTA = 2_208_988_800L
        private val SERVERS = listOf("ntp.aliyun.com", "time.apple.com", "pool.ntp.org")
        /** HTTP 授时兜底：只取响应头 Date，不做正文下载 */
        private val HTTP_TIME_URLS = listOf(
            "https://www.baidu.com",
            "https://www.aliyun.com",
            "https://www.taobao.com"
        )
    }
}
