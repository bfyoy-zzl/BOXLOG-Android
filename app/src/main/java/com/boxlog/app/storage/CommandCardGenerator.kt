package com.boxlog.app.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.os.Environment
import com.boxlog.app.model.CommandType
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.File
import java.io.FileOutputStream

/**
 * 可打印工位指令码卡片生成器。
 *
 * A4 / 300DPI，7 张卡片，二维码 H 级容错、边长 >= 4cm、留白 >= 4mm。
 */
class CommandCardGenerator(private val context: Context) {

    private val cardMeta = listOf(
        CardMeta(CommandType.STOP, "停止保存", Color.parseColor("#E53935")),
        CardMeta(CommandType.FLAG_ABNORMAL, "标记异常", Color.parseColor("#FFB300")),
        CardMeta(CommandType.FLAG_MISSING, "标记少件", Color.parseColor("#FFB300")),
        CardMeta(CommandType.FLAG_DAMAGED, "标记破损", Color.parseColor("#FFB300")),
        CardMeta(CommandType.FLAG_WRONG, "标记错发", Color.parseColor("#FFB300")),
        CardMeta(CommandType.APPEND, "续录上一单", Color.parseColor("#1E6FFF")),
        CardMeta(CommandType.CANCEL, "作废重扫", Color.parseColor("#9E9E9E"))
    )

    private data class CardMeta(val type: CommandType, val title: String, val accent: Int)

    fun generatePng(destination: File? = null): File {
        val bitmap = renderSheet()
        val file = destination ?: defaultFile("png")
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bitmap.recycle()
        return file
    }

    fun generatePdf(destination: File? = null): File {
        val sheet = renderSheet()
        val file = destination ?: defaultFile("pdf")
        file.parentFile?.mkdirs()
        val document = PdfDocument()
        val pageInfo = PdfDocument.PageInfo.Builder(A4_WIDTH_PT, A4_HEIGHT_PT, 1).create()
        val page = document.startPage(pageInfo)
        page.canvas.drawBitmap(
            sheet,
            null,
            RectF(0f, 0f, A4_WIDTH_PT.toFloat(), A4_HEIGHT_PT.toFloat()),
            Paint(Paint.FILTER_BITMAP_FLAG)
        )
        document.finishPage(page)
        FileOutputStream(file).use { document.writeTo(it) }
        document.close()
        sheet.recycle()
        return file
    }

    private fun defaultFile(extension: String): File {
        val dir = File(
            context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir,
            "BoxLogCards"
        )
        return File(dir, "BOXLOG_工位指令码_A4.$extension")
    }

    /** 渲染 A4 整页（2480 x 3508） */
    private fun renderSheet(): Bitmap {
        val bitmap = Bitmap.createBitmap(PAGE_WIDTH_PX, PAGE_HEIGHT_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#111418")
            textSize = 84f
            isFakeBoldText = true
        }
        canvas.drawText("开箱录 BOXLOG · 工位指令码", MARGIN_PX.toFloat(), 160f, titlePaint)

        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#5A6472")
            textSize = 42f
        }
        canvas.drawText(
            "打印后贴在工位镜头前，扫码即可打标 / 停止 / 续录。二维码请保持 4cm 以上边长。",
            MARGIN_PX.toFloat(), 240f, subPaint
        )

        val columns = 2
        val rows = 4
        val gap = 40f
        val top = 320f
        val cardWidth = (PAGE_WIDTH_PX - 2 * MARGIN_PX - gap * (columns - 1)) / columns
        val cardHeight = (PAGE_HEIGHT_PX - top - MARGIN_PX - gap * (rows - 1)) / rows

        cardMeta.forEachIndexed { index, meta ->
            val column = index % columns
            val row = index / columns
            val left = MARGIN_PX + column * (cardWidth + gap)
            val cardTop = top + row * (cardHeight + gap)
            drawCard(canvas, meta, left, cardTop, cardWidth, cardHeight)
        }
        return bitmap
    }

    private fun drawCard(
        canvas: Canvas,
        meta: CardMeta,
        left: Float,
        top: Float,
        width: Float,
        height: Float
    ) {
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = meta.accent
        }
        val cardRect = RectF(left, top, left + width, top + height)
        canvas.drawRoundRect(cardRect, 24f, 24f, borderPaint)

        val qrSize = minOf(width * 0.52f, height - 120f)
        val qrBitmap = renderQr(meta.type.code, qrSize.toInt())
        val qrLeft = left + 40f
        val qrTop = top + (height - qrSize) / 2f
        canvas.drawBitmap(qrBitmap, qrLeft, qrTop, null)
        qrBitmap.recycle()

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = meta.accent
            textSize = 76f
            isFakeBoldText = true
        }
        val textLeft = qrLeft + qrSize + 40f
        canvas.drawText(meta.title, textLeft, top + height / 2f - 10f, titlePaint)

        val codePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#3C4654")
            textSize = 30f
        }
        canvas.drawText(meta.type.code, textLeft, top + height / 2f + 50f, codePaint)
    }

    private fun renderQr(content: String, sizePx: Int): Bitmap {
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.H,
            EncodeHintType.MARGIN to 4,
            EncodeHintType.CHARACTER_SET to "UTF-8"
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val pixels = IntArray(sizePx * sizePx)
        for (y in 0 until sizePx) {
            for (x in 0 until sizePx) {
                pixels[y * sizePx + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
    }

    companion object {
        const val PAGE_WIDTH_PX = 2480
        const val PAGE_HEIGHT_PX = 3508
        private const val MARGIN_PX = 120f
        private const val A4_WIDTH_PT = 595
        private const val A4_HEIGHT_PT = 842
    }
}
