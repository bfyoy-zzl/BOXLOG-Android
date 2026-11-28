package com.boxlog.app.update

import java.io.File

/**
 * `cache/updates/` 的落盘规则（纯文件操作，可单测）。
 *
 * 约定：先写 `xxx.apk.part`，校验通过再原子改成 `xxx.apk`。
 * 中途被杀进程最多留一个 `.part`，下次下载前统一清掉。
 */
object UpdateCache {

    fun dir(cacheDir: File): File = File(cacheDir, UpdateConfig.APK_DIR)

    fun apkFile(cacheDir: File, version: String): File =
        File(dir(cacheDir), UpdateConfig.apkFileName(version))

    fun partFile(apk: File): File = File(apk.parentFile, apk.name + ".part")

    /**
     * 清理目录里除 [keepName] 之外的旧包与残包。
     *
     * @return 删除的文件数（失败的不计入，静默跳过）
     */
    fun cleanOthers(dir: File, keepName: String): Int {
        val files = dir.listFiles() ?: return 0
        var removed = 0
        files.forEach { file ->
            if (!file.isFile) return@forEach
            if (file.name == keepName) return@forEach
            val isApk = file.name.endsWith(".apk", ignoreCase = true) ||
                file.name.endsWith(".apk.part", ignoreCase = true)
            if (!isApk) return@forEach
            if (runCatching { file.delete() }.getOrDefault(false)) removed++
        }
        return removed
    }

    /** 目录里已下载完成的、大小正确的包，没有则返回 null */
    fun existing(cacheDir: File, version: String, expectedSize: Long): File? {
        val apk = apkFile(cacheDir, version)
        if (!apk.isFile) return null
        if (expectedSize > 0L && apk.length() != expectedSize) return null
        if (apk.length() <= 0L) return null
        return apk
    }
}
