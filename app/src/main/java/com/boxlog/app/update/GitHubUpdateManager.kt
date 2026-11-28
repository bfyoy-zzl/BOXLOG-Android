package com.boxlog.app.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * GitHub Releases 在线更新：检查 → 下载 → 校验 → 拉起系统安装器，**全程在应用内完成，不跳浏览器**。
 *
 * 仓库公开，匿名访问即可；[UpdateConfig.ENABLED] 为 false 时所有方法立即返回，不产生网络请求。
 */
class GitHubUpdateManager(private val context: Context) {

    private val prefs = context.getSharedPreferences("boxlog_update", Context.MODE_PRIVATE)

    /** 「自动检查更新」开关（默认开启） */
    var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK, UpdateConfig.AUTO_CHECK_DEFAULT)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()

    var lastCheckAtMs: Long
        get() = prefs.getLong(KEY_LAST_CHECK, 0L)
        private set(value) = prefs.edit().putLong(KEY_LAST_CHECK, value).apply()

    // ------------------------------------------------------------ 检查

    /**
     * 检查是否有新版本。
     *
     * @param force 手动点击「检查更新」时为 true：跳过 24 小时冷却与开关判断，
     *              并且把 404 / 限流等“没有新版”的原因如实返回给界面。
     */
    suspend fun checkLatest(force: Boolean): Result<UpdateCheck> = withContext(Dispatchers.IO) {
        if (!UpdateConfig.ENABLED) return@withContext Result.success(UpdateCheck.Skipped)
        if (!force) {
            if (!autoCheckEnabled) return@withContext Result.success(UpdateCheck.Skipped)
            if (System.currentTimeMillis() - lastCheckAtMs < UpdateConfig.CHECK_COOLDOWN_MS) {
                return@withContext Result.success(UpdateCheck.Skipped)
            }
        }
        runCatching {
            val response = httpGet(UpdateConfig.apiLatestRelease)
            when {
                // 还没发过 release：这是仓库状态，不是错误
                response.code == 404 -> {
                    lastCheckAtMs = System.currentTimeMillis()
                    UpdateCheck.NoRelease
                }

                response.code == 403 || response.code == 429 ->
                    error("GitHub 接口访问受限，请稍后再试")

                response.code !in 200..299 ->
                    error("检查失败（HTTP ${response.code}）")

                else -> {
                    lastCheckAtMs = System.currentTimeMillis()
                    ReleaseJsonParser.parse(response.body, UpdateConfig.currentVersion)
                }
            }
        }
    }

    // ------------------------------------------------------------ 下载

    /**
     * 下载 APK 到 `cache/updates/`。
     *
     * 落盘顺序：`boxlog-<version>.apk.part` → 校验 → 原子重命名成 `.apk`。
     * 取消（协程被 cancel）或任何异常都会删掉 `.part`，不会留下半截包。
     *
     * @param onProgress `(已下载字节, 总字节, 百分比)`；总字节未知时第二个参数为 0
     * @throws kotlinx.coroutines.CancellationException 调用方取消
     */
    suspend fun downloadApk(
        info: UpdateInfo,
        onProgress: (downloaded: Long, total: Long, percent: Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = UpdateCache.dir(context.cacheDir).apply { mkdirs() }
        val target = UpdateCache.apkFile(context.cacheDir, info.version)

        // 之前已经下完且大小对得上，直接复用，不用重新拉几十 MB
        UpdateCache.existing(context.cacheDir, info.version, info.sizeBytes)?.let { ready ->
            onProgress(ready.length(), ready.length(), 100)
            return@withContext ready
        }

        // 每次下载前清掉其它版本的包和上次残留的 .part
        UpdateCache.cleanOthers(dir, target.name)

        val part = UpdateCache.partFile(target)
        runCatching { part.delete() }

        try {
            val connection = openConnection(URL(info.apkUrl), readTimeoutMs = DOWNLOAD_READ_TIMEOUT_MS)
            // 取消时立刻 disconnect：否则 read() 会一直阻塞到下一块数据或 60 秒超时，
            // 用户点了「取消下载」却发现进度条还卡着、.part 也还在。
            val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { connection.disconnect() }
            }
            try {
                val code = connection.responseCode
                if (code !in 200..299) error("下载失败（HTTP $code）")
                val total = connection.contentLengthLong.takeIf { it > 0L } ?: info.sizeBytes
                var downloaded = 0L
                var lastPercent = -1
                onProgress(0L, total, 0)
                connection.inputStream.use { input ->
                    FileOutputStream(part).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            // 每读一块都检查一次协程状态：取消能在 64KB 内生效
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val percent = if (total > 0L) {
                                (downloaded * 100L / total).toInt().coerceIn(0, 100)
                            } else {
                                0
                            }
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(downloaded, total, percent)
                            }
                        }
                        output.flush()
                        // 落盘后再改名，避免“文件在、内容还在一半”被当成完整包
                        runCatching { output.fd.sync() }
                    }
                }
            } finally {
                runCatching { cancelHook?.dispose() }
                runCatching { connection.disconnect() }
            }

            if (!part.isFile || part.length() <= 0L) error("下载到的文件为空，请重试")
            if (info.sizeBytes > 0L && part.length() != info.sizeBytes) {
                error("下载不完整（${part.length()} / ${info.sizeBytes} 字节），请重试")
            }
            if (target.exists()) runCatching { target.delete() }
            if (!part.renameTo(target)) error("无法写入更新包，请检查存储空间")
            onProgress(target.length(), target.length(), 100)
            target
        } catch (t: Throwable) {
            // 取消与失败一视同仁：半截包必须删掉，否则下次会被误当成完整包
            runCatching { part.delete() }
            if (t is CancellationException) throw t
            // 被 disconnect 打断的阻塞读会以 IOException 冒出来，统一翻译成"取消"，
            // 否则界面会把用户主动取消显示成"下载失败"
            if (!currentCoroutineContext().isActive) throw CancellationException("已取消下载")
            throw t
        }
    }

    /** 已经在缓存里的完整安装包（重装 / 重启应用后无需重新下载） */
    fun downloadedApk(version: String, expectedSize: Long): File? =
        UpdateCache.existing(context.cacheDir, version, expectedSize)

    /**
     * 缓存里「已下载但还没装」的包：直接读 APK 的 versionName。
     *
     * 进程被杀或用户从安装权限页返回后重启应用时，靠它把 [UpdateUiState.readyApk] 接回来，
     * 用户不用再下一遍几十 MB。
     *
     * @return `版本号 to 文件`，没有则 null
     */
    fun pendingApk(): Pair<String, File>? {
        val files = UpdateCache.dir(context.cacheDir)
            .listFiles()
            ?.filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
            ?: return null
        val flags = packageFlags()
        val pm = context.packageManager
        files.forEach { file ->
            val archive = runCatching { pm.getPackageArchiveInfo(file.absolutePath, flags) }
                .getOrNull() ?: return@forEach
            if (archive.packageName != context.packageName) return@forEach
            if (versionCodeOf(archive) <= UpdateConfig.currentVersionCode) return@forEach
            val version = archive.versionName ?: return@forEach
            return version to file
        }
        return null
    }

    /**
     * 安装前自检：包名、版本号、签名三项都过才允许拉起安装器。
     *
     * @return 通过返回 null，否则返回面向用户的错误文案
     */
    fun verifyApk(apk: File): String? {
        val pm = context.packageManager
        val flags = packageFlags()
        val archive = runCatching { pm.getPackageArchiveInfo(apk.absolutePath, flags) }.getOrNull()
            ?: return "更新包已损坏，请重新下载"
        if (archive.packageName != context.packageName) {
            return "更新包不属于本应用（${archive.packageName}）"
        }
        if (versionCodeOf(archive) < UpdateConfig.currentVersionCode) {
            return "更新包版本比当前更旧，已丢弃"
        }
        val installed = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()
        if (installed != null) {
            val downloadedSigner = signerDigest(archive)
            val installedSigner = signerDigest(installed)
            if (downloadedSigner != null && installedSigner != null &&
                downloadedSigner != installedSigner
            ) {
                // 最常见原因：手机上装的是 debug 包，release 包签名不同，覆盖安装必然失败
                return "更新包签名与当前安装包不一致，无法覆盖安装（调试包与正式包不能互相升级）"
            }
        }
        return null
    }

    /** APK 安装 Intent（走 FileProvider，authority = `${applicationId}.fileprovider`） */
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

    // ------------------------------------------------------------ 网络

    private data class HttpResponse(val code: Int, val body: String)

    private fun httpGet(url: String): HttpResponse {
        val connection = openConnection(URL(url))
        return try {
            val code = connection.responseCode
            val body = if (code in 200..299) {
                connection.inputStream.bufferedReader().use { it.readText() }
            } else {
                ""
            }
            HttpResponse(code, body)
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /**
     * 手写 302 跟随，并按 host 决定要不要带 GitHub 专有请求头。
     *
     * Release 附件的 `browser_download_url` 会 302 到
     * `objects.githubusercontent.com` / `release-assets.githubusercontent.com`（S3）。
     * 这些 CDN 不认识 `Authorization`，带上会被判成签名冲突直接 400，
     * 所以跳转到非 GitHub 主机后必须把 `Accept` 与 `Authorization` 全部剥掉。
     */
    private fun openConnection(url: URL, readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS): HttpURLConnection {
        var current = url
        var redirects = 0
        while (true) {
            val connection = current.openConnection() as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = readTimeoutMs
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "BOXLOG-Android/${UpdateConfig.currentVersion}")
            if (GitHubHostPolicy.shouldAttachGitHubHeaders(current.host)) {
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                val token = UpdateConfig.effectiveToken
                if (token.isNotBlank()) {
                    connection.setRequestProperty("Authorization", "Bearer $token")
                }
            }
            val code = runCatching { connection.responseCode }.getOrNull() ?: return connection
            if (code in 300..399 && redirects < MAX_REDIRECTS) {
                val location = connection.getHeaderField("Location")
                runCatching { connection.disconnect() }
                if (location.isNullOrBlank()) return connection
                // 相对跳转（Location 不带 scheme）按当前 URL 解析
                current = runCatching {
                    val next = URL(current, location)
                    require(next.protocol == "http" || next.protocol == "https")
                    next
                }.getOrElse { return connection }
                redirects++
                continue
            }
            return connection
        }
    }

    // ------------------------------------------------------------ 包信息

    @Suppress("DEPRECATION")
    private fun packageFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            0
        }

    @Suppress("DEPRECATION")
    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }

    /** 全部签名证书的 SHA-256；取不到返回 null（此时跳过签名比对，不阻断安装） */
    @Suppress("DEPRECATION")
    private fun signerDigest(info: PackageInfo): String? {
        val certs: List<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.toList()
        } else {
            info.signatures?.toList()
        }
        if (certs.isNullOrEmpty()) return null
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            certs.map { it.toByteArray() }.sortedBy { it.size }.forEach { digest.update(it) }
            digest.digest().joinToString("") { byte -> "%02x".format(byte) }
        }.getOrNull()
    }

    companion object {
        private const val KEY_AUTO_CHECK = "auto_check"
        private const val KEY_LAST_CHECK = "last_check_at"

        private const val CONNECT_TIMEOUT_MS = 20_000

        /** 普通 API 请求 */
        private const val DEFAULT_READ_TIMEOUT_MS = 20_000

        /** APK 流式下载：几十 MB 的包在弱网下 20 秒会误判超时，给到 60 秒 */
        private const val DOWNLOAD_READ_TIMEOUT_MS = 60_000

        private const val MAX_REDIRECTS = 6
    }
}
