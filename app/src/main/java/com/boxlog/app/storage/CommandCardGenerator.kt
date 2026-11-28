package com.boxlog.app.storage

import android.content.Context
import java.io.File
import java.io.FileOutputStream

/**
 * 指令卡 PDF 取件器。
 *
 * 只做一件事：把 assets 里的成品 PDF 复制到应用缓存，交给预览 / 下载 / 分享使用。
 * 这里**不再排版**——版式由设计定稿的 PDF 决定，用户要别的样张请用内置的排版设计器自己生成。
 */
class CommandCardGenerator(private val context: Context) {

    /** 复制到缓存目录（覆盖旧文件），返回可直接预览的文件 */
    fun prepare(preset: CardPreset): File {
        val target = File(cacheDir(), preset.fileName)
        target.parentFile?.mkdirs()
        context.assets.open(CommandCardSpec.assetPath(preset)).use { input ->
            FileOutputStream(target).use { output -> input.copyTo(output) }
        }
        return target
    }

    fun cacheDir(): File = File(context.cacheDir, "BoxLogCards")
}
