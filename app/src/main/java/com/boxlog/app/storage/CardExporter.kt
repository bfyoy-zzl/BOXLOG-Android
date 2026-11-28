package com.boxlog.app.storage

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream

/**
 * 指令卡 PDF 的落盘与分享。
 *
 * 之前只写在应用私有目录，用户在系统「文件」里根本找不到；
 * 这里统一落到系统公共 `Download/BoxLog/`，并把真实路径回传给界面提示。
 */
object CardExporter {

    const val MIME_PDF = "application/pdf"
    const val MIME_PNG = "image/png"
    private const val FOLDER = "BoxLog"

    /**
     * 保存到系统下载目录。
     *
     * Android 10+ 走 MediaStore（不需要存储权限，卸载应用也不删）；
     * 9 及以下直接写公共目录，权限不足时退到应用专属目录，仍可分享出去。
     *
     * @return 面向用户的展示路径，如 `下载/BoxLog/BOXLOG_黑白省墨版_A4七合一.pdf`
     */
    fun saveToDownloads(context: Context, source: File): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStore(context, source)
        } else {
            saveLegacy(context, source)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveViaMediaStore(context: Context, source: File): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, source.name)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME_PDF)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + File.separator + FOLDER
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("系统未允许创建下载条目")
        try {
            resolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input -> input.copyTo(output) }
            } ?: error("无法写入下载目录")
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return "下载/$FOLDER/${source.name}"
    }

    private fun saveLegacy(context: Context, source: File): String {
        val publicDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            FOLDER
        )
        val publicResult = runCatching {
            publicDir.mkdirs()
            val target = File(publicDir, source.name)
            source.inputStream().use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output) }
            }
            "下载/$FOLDER/${source.name}"
        }
        if (publicResult.isSuccess) return publicResult.getOrThrow()

        // 没有 WRITE_EXTERNAL_STORAGE 时退到应用专属目录，路径照样能分享
        val fallbackDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            FOLDER
        ).apply { mkdirs() }
        val target = File(fallbackDir, source.name)
        source.inputStream().use { input ->
            FileOutputStream(target).use { output -> input.copyTo(output) }
        }
        return target.absolutePath
    }

    /** 系统分享面板：可直接发微信 / QQ / 电脑，或选「打印」 */
    fun shareIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val send = Intent(Intent.ACTION_SEND).apply {
            type = MIME_PDF
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "分享 / 打印指令卡")
    }

    // ------------------------------------------------------------------ PNG

    /**
     * 设计器导出的 PNG：先落一份到缓存（分享要用 FileProvider），
     * 再写一份到系统公共 `Download/BoxLog/` 让用户在「文件」里找得到。
     *
     * @return 落盘结果，`cache` 为分享用临时文件，`displayPath` 为给用户看的路径
     */
    fun savePng(
        context: Context,
        fileName: String,
        bytes: ByteArray
    ): PngSaveResult {
        val safeName = safePngName(fileName)
        val cache = runCatching { writeCachePng(context, safeName, bytes) }.getOrNull()
        val display = runCatching { writePublicPng(context, safeName, bytes) }.getOrNull()
        return PngSaveResult(cache, display, safeName)
    }

    data class PngSaveResult(val cache: File?, val displayPath: String?, val fileName: String) {
        val ok: Boolean get() = cache != null || displayPath != null
    }

    /** 文件名兜底：去掉路径分隔符与奇怪字符，补 .png 后缀，避免写盘时报错 */
    fun safePngName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[\\\\:*?\"<>|\\u0000-\\u001F]"), "_").trim()
        val name = if (cleaned.isEmpty()) "BOXLOG-command-cards" else cleaned
        return when {
            name.length > 96 -> name.take(92) + ".png"
            name.endsWith(".png", ignoreCase = true) -> name
            else -> "$name.png"
        }
    }

    private fun writeCachePng(context: Context, name: String, bytes: ByteArray): File {
        val dir = File(context.cacheDir, FOLDER).apply { mkdirs() }
        val target = File(dir, name)
        FileOutputStream(target).use { it.write(bytes) }
        return target
    }

    private fun writePublicPng(context: Context, name: String, bytes: ByteArray): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            savePngViaMediaStore(context, name, bytes)
        } else {
            savePngLegacy(context, name, bytes)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun savePngViaMediaStore(context: Context, name: String, bytes: ByteArray): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME_PNG)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + File.separator + FOLDER
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("系统未允许创建下载条目")
        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("无法写入下载目录")
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return "下载/$FOLDER/$name"
    }

    private fun savePngLegacy(context: Context, name: String, bytes: ByteArray): String {
        val publicDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            FOLDER
        )
        val publicResult = runCatching {
            publicDir.mkdirs()
            FileOutputStream(File(publicDir, name)).use { it.write(bytes) }
            "下载/$FOLDER/$name"
        }
        if (publicResult.isSuccess) return publicResult.getOrThrow()

        // 没有 WRITE_EXTERNAL_STORAGE 时退到应用专属目录，分享链路照样能走
        val fallbackDir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            FOLDER
        ).apply { mkdirs() }
        val target = File(fallbackDir, name)
        FileOutputStream(target).use { it.write(bytes) }
        return target.absolutePath
    }

    /** 系统分享面板：保存完直接拉起，用户可发微信 / 传电脑 / 存相册 */
    fun sharePngIntent(context: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val send = Intent(Intent.ACTION_SEND).apply {
            type = MIME_PNG
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // 从 WebView 回调里发起，保险起见加 NEW_TASK
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return Intent.createChooser(send, "分享 / 打印指令卡").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
