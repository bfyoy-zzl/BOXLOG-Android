package com.boxlog.app.update

import com.boxlog.app.BuildConfig

/**
 * GitHub 自动检查更新的**唯一开关与配置入口**。
 *
 * 当前 [ENABLED] = false：整个更新模块不联网、不显示「检查更新」按钮，
 * 对现有工作流零影响。后续要启用只需把 [ENABLED] 改成 true（其余代码已就绪）。
 *
 * 私有库需要一个只读的 fine-grained token：
 * 优先读 `local.properties` 里的 `github.token`（构建时注入 BuildConfig，不进版本库），
 * 不建议把明文写进 [GITHUB_TOKEN] 再提交。
 */
object UpdateConfig {

    /** 总开关：改为 true 即启用启动静默检查 + 设置页更新入口 */
    const val ENABLED: Boolean = false

    const val REPO_OWNER = "bfyoy-zzl"
    const val REPO_NAME = "BOXLOG-Android"

    /** 公开库留空即可；私有库请走 local.properties 注入，避免明文入库 */
    const val GITHUB_TOKEN: String = ""

    /** 启动静默检查的冷却时间：24 小时 */
    const val CHECK_COOLDOWN_MS: Long = 24L * 60L * 60L * 1000L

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

    /** 当前安装版本（供设置页与更新比较使用） */
    val currentVersion: String
        get() = runCatching { BuildConfig.VERSION_NAME }.getOrDefault("1.0.0")
}
