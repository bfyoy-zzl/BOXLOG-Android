package com.boxlog.app.update

import com.boxlog.app.BuildConfig

/**
 * GitHub 在线更新的**唯一开关与配置入口**。
 *
 * 仓库是公开的：`bfyoy-zzl/BOXLOG-Android` → [GITHUB_TOKEN] 留空走匿名访问（每小时 60 次配额，
 * 配合 [CHECK_COOLDOWN_MS] 24 小时冷却远远够用）。私有库才需要注入只读 token。
 */
object UpdateConfig {

    /** 总开关：启动静默检查 + 设置页更新入口都由它控制 */
    const val ENABLED: Boolean = true

    const val REPO_OWNER = "bfyoy-zzl"
    const val REPO_NAME = "BOXLOG-Android"

    /** 公开库留空即可；私有库请走 local.properties 注入，避免明文入库 */
    const val GITHUB_TOKEN: String = ""

    /** 静默检查的冷却时间：24 小时 */
    const val CHECK_COOLDOWN_MS: Long = 24L * 60L * 60L * 1000L

    /** APK 下载目录（相对 cacheDir），必须与 file_paths.xml 里的 `<cache-path name="updates">` 对齐 */
    const val APK_DIR = "updates"

    /** 首次使用时的「自动检查更新」默认值 */
    const val AUTO_CHECK_DEFAULT = true

    val apiLatestRelease: String
        get() = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

    val releasesPage: String
        get() = "https://github.com/$REPO_OWNER/$REPO_NAME/releases"

    /**
     * 实际使用的 token：常量优先，其次构建注入（local.properties → BuildConfig）。
     * 空字符串表示匿名访问（公开库）。
     */
    val effectiveToken: String
        get() = GITHUB_TOKEN.ifBlank {
            runCatching { BuildConfig.GITHUB_TOKEN }.getOrDefault("")
        }

    /** 当前安装版本名（供设置页与更新比较使用） */
    val currentVersion: String
        get() = runCatching { BuildConfig.VERSION_NAME }.getOrDefault("1.0.0")

    /** 当前安装 versionCode（校验下载包不会"倒退安装"） */
    val currentVersionCode: Long
        get() = runCatching { BuildConfig.VERSION_CODE.toLong() }.getOrDefault(1L)

    /**
     * 缓存里的 APK 文件名。
     *
     * tag 里可能带 `/`、空格等非法字符（分支式 tag），统一压成 `-`，
     * 否则会写到别的目录或者 createNewFile 直接失败。
     */
    fun apkFileName(version: String): String {
        val safe = version.trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "-")
            .trim('-')
            .ifBlank { "unknown" }
        return "boxlog-$safe.apk"
    }
}
