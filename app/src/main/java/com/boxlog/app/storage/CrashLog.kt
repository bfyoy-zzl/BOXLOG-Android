package com.boxlog.app.storage

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 极简崩溃 / 异常落盘。
 *
 * 现场设备不便连 adb，异常栈写进应用私有目录，下次启动时由界面读出来，
 * 直接截图就能定位问题。keepLast 只保留最近一份，不会撑爆存储。
 */
object CrashLog {

    private const val DIR = "crash"
    private const val LAST = "last_crash.txt"

    fun record(context: Context, tag: String, t: Throwable) {
        runCatching {
            val dir = File(context.filesDir, DIR).apply { mkdirs() }
            val sw = StringWriter()
            PrintWriter(sw).use { writer ->
                writer.println("time: ${stamp()}")
                writer.println("tag: $tag")
                writer.println("thread: ${Thread.currentThread().name}")
                t.printStackTrace(writer)
            }
            // 只在较大时才做调用栈去重，正常情况直接覆盖
            File(dir, LAST).writeText(sw.toString())
        }
    }

    fun record(context: Context, tag: String, message: String?) {
        runCatching {
            val dir = File(context.filesDir, DIR).apply { mkdirs() }
            File(dir, LAST).writeText("time: ${stamp()}\ntag: $tag\nmessage: $message\n")
        }
    }

    /** 读取最近一次异常，没有则返回 null */
    fun readLast(context: Context): String? = runCatching {
        val file = File(File(context.filesDir, DIR), LAST)
        if (file.exists()) file.readText().ifBlank { null } else null
    }.getOrNull()

    fun clear(context: Context) {
        runCatching { File(File(context.filesDir, DIR), LAST).delete() }
    }

    /** 首行摘要，用于界面一行展示 */
    fun summary(text: String): String {
        val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
        val tag = lines.firstOrNull { it.startsWith("tag: ") }?.removePrefix("tag: ")
        val thread = lines.firstOrNull { it.startsWith("thread: ") }?.removePrefix("thread: ")
        val cause = lines.firstOrNull { it.contains("Exception") || it.contains("Error") }
            ?: lines.getOrNull(lines.size - 1)
        return listOfNotNull(tag, thread, cause).joinToString(" · ")
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
}
