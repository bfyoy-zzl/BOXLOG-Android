package com.boxlog.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** GitHub Release 里解析出的更新信息 */
data class UpdateInfo(
    val version: String,
    val notes: String,
    val apkUrl: String,
    val sizeBytes: Long
)

/**
 * GitHub Releases 自动检查更新（**仅在 [UpdateConfig.ENABLED] 为 true 时工作**）。
 *
 * 流程：`/releases/latest` → 语义化版本比较 → 下载 `.apk` 到应用缓存 → FileProvider 调起安装器。
 * 关闭时所有方法立即返回，不产生任何网络请求。
 */
class GitHubUpdateManager(private val context: Context) {

    private val prefs = context.getSharedPreferences("boxlog_update", Context.MODE_PRIVATE)

    /** 「自动检查更新」开关（默认开启；只有总开关打开后才会露出/生效） */
    var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()

    var lastCheckAtMs: Long
        get() = prefs.getLong(KEY_LAST_CHECK, 0L)
        private set(value) = prefs.edit().putLong(KEY_LAST_CHECK, value).apply()

    /**
     * 检查是否有新版本。
     *
     * @param force 手动点击「立即检查更新」时为 true，跳过 24 小时冷却与开关判断
     * @return 有更新时返回 [UpdateInfo]，已是最新 / 冷却中 / 功能关闭时返回 null
     */
    suspend fun checkLatest(force: Boolean): Result<UpdateInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            if (!UpdateConfig.ENABLED) return@runCatching null
            if (!force && !autoCheckEnabled) return@runCatching null
            val now = System.currentTimeMillis()
            if (!force && now - lastCheckAtMs < UpdateConfig.CHECK_COOLDOWN_MS) {
                return@runCatching null
            }
            val body = httpGet(UpdateConfig.apiLatestRelease) ?: return@runCatching null
            lastCheckAtMs = now
            parseRelease(body)
        }
    }

    /** 下载 APK 到缓存目录，返回本地文件；进度回调 0..100 */
    suspend fun downloadApk(
        info: UpdateInfo,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val target = File(dir, "boxlog-${info.version.replace('/', '_')}.apk")
            if (target.exists() && target.length() == info.sizeBytes && info.sizeBytes > 0L) {
                onProgress(100)
                return@runCatching target
            }
            val connection = openConnection(URL(info.apkUrl))
            try {
                val total = connection.contentLengthLong.takeIf { it > 0L } ?: info.sizeBytes
                connection.inputStream.use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var copied = 0L
                        var lastPercent = -1
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            copied += read
                            if (total > 0L) {
                                val percent = (copied * 100L / total).toInt().coerceIn(0, 100)
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    onProgress(percent)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            } finally {
                runCatching { connection.disconnect() }
            }
            onProgress(100)
            target
        }
    }

    /** APK 安装 Intent（走已有的 FileProvider，authority = `${applicationId}.fileprovider`） */
    fun installIntent(apk: File): Intent {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apk
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /** Android 8.0+ 需要在系统设置里允许本应用安装未知来源应用 */
    fun canInstallPackages(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }

    fun unknownSourcesSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            .setData(Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ------------------------------------------------------------ 网络与解析

    private fun parseRelease(body: String): UpdateInfo? {
        val json = JSONObject(body)
        val tag = json.optString("tag_name").ifBlank { json.optString("name") }
        if (tag.isBlank()) return null
        val assets = json.optJSONArray("assets")
        var apkUrl = ""
        var apkSize = 0L
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = asset.optString("browser_download_url")
                    apkSize = asset.optLong("size", 0L)
                    break
                }
            }
        }
        if (apkUrl.isBlank()) return null
        if (!VersionComparator.isNewer(tag, UpdateConfig.currentVersion)) return null
        return UpdateInfo(
            version = tag,
            notes = json.optString("body").ifBlank { "新版本已发布。" },
            apkUrl = apkUrl,
            sizeBytes = apkSize
        )
    }

    private fun httpGet(url: String): String? {
        val connection = openConnection(URL(url))
        return try {
            if (connection.responseCode !in 200..299) {
                null
            } else {
                connection.inputStream.bufferedReader().use { it.readText() }
            }
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private fun openConnection(url: URL): HttpURLConnection {
        var current = url
        var redirects = 0
        while (true) {
            val connection = current.openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/vnd.github+json")
            connection.setRequestProperty("User-Agent", "BOXLOG-Android/${UpdateConfig.currentVersion}")
            val token = UpdateConfig.effectiveToken
            if (token.isNotBlank()) {
                connection.setRequestProperty("Authorization", "Bearer $token")
            }
            val code = runCatching { connection.responseCode }.getOrNull() ?: return connection
            if (code in 300..399 && redirects < 5) {
                val location = connection.getHeaderField("Location")
                runCatching { connection.disconnect() }
                if (location.isNullOrBlank()) return connection
                current = URL(location)
                redirects++
                continue
            }
            return connection
        }
    }

    companion object {
        private const val KEY_AUTO_CHECK = "auto_check"
        private const val KEY_LAST_CHECK = "last_check_at"
    }
}
