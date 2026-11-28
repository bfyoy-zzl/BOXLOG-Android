package com.boxlog.app.update

import com.boxlog.app.storage.MiniJson

/**
 * GitHub Releases JSON 的纯逻辑解析器。
 *
 * 刻意不碰 `org.json`：本地单测里 `org.json` 是桩实现（`returnDefaultValues = true`），
 * 解析会静默拿到 null/0，等于没测。这里走项目自带的 [MiniJson]，JVM 与真机行为完全一致。
 */
object ReleaseJsonParser {

    /**
     * @param body `/releases/latest` 的响应体
     * @param currentVersion 当前安装的 versionName
     * @throws IllegalArgumentException JSON 不合法或缺少 tag
     */
    fun parse(body: String, currentVersion: String): UpdateCheck {
        val root = (MiniJson.parse(body) as? Map<*, *>)
            ?: throw IllegalArgumentException("Release JSON 不是对象")

        val tag = (root["tag_name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (root["name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Release 缺少 tag_name")

        // 版本没变就到此为止：有没有 APK 附件都不影响「已最新」的结论
        if (!VersionComparator.isNewer(tag, currentVersion)) return UpdateCheck.UpToDate

        val asset = pickApk(root["assets"] as? List<*>)
        if (asset == null) {
            // 附件还没传完（先发 release 后传包）时给用户一个可理解的文案，而不是「已最新」
            return UpdateCheck.NoApk
        }

        val notes = (root["body"] as? String)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "新版本已发布，具体改动见发布页。"

        return UpdateCheck.Found(
            UpdateInfo(
                version = tag,
                notes = notes,
                apkUrl = asset.url,
                sizeBytes = asset.size,
                publishedAt = (root["published_at"] as? String).orEmpty()
            )
        )
    }

    internal data class ApkAsset(val name: String, val url: String, val size: Long)

    /**
     * 从附件里挑一个安装包。
     *
     * 规则：只认 `.apk`；同时挂 debug 与 release 包时**优先正式包**，
     * 免得把调试签名包装到正式设备上（签名不同必然安装失败）。
     */
    internal fun pickApk(assets: List<*>?): ApkAsset? {
        if (assets == null) return null
        var best: ApkAsset? = null
        var bestScore = Int.MAX_VALUE
        assets.forEach { raw ->
            val asset = raw as? Map<*, *> ?: return@forEach
            val name = (asset["name"] as? String)?.trim().orEmpty()
            val url = (asset["browser_download_url"] as? String)?.trim().orEmpty()
            if (!name.endsWith(".apk", ignoreCase = true) || url.isEmpty()) return@forEach
            val score = apkScore(name)
            if (score < bestScore) {
                bestScore = score
                best = ApkAsset(name, url, number(asset["size"]))
            }
        }
        return best
    }

    /** 越小越优先：正式包 0、普通命名 1、debug 包 2 */
    private fun apkScore(name: String): Int {
        val lower = name.lowercase()
        return when {
            lower.contains("debug") -> 2
            lower.contains("release") || lower.contains("unsigned") -> 0
            else -> 1
        }
    }

    private fun number(value: Any?): Long = when (value) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: 0L
        else -> 0L
    }
}
