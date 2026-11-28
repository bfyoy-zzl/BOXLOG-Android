package com.boxlog.app.recorder

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 画面水印叠加层：左上单号 + 工位，左下时间戳，右上异常标签胶囊。
 *
 * 每秒钟重绘一次位图，由 GL 管线作为半透明贴图叠加，烧录进成片。
 */
class WatermarkOverlay(width: Int = 1080, height: Int = 1440) {

    var width: Int = width
        private set
    var height: Int = height
        private set

    private var bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private var canvas = Canvas(bitmap)

    private val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFB300")
        isFakeBoldText = true
        setShadowLayer(6f, 2f, 2f, Color.BLACK)
    }
    private val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        isFakeBoldText = true
        setShadowLayer(8f, 3f, 3f, Color.BLACK)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E6FFFFFF")
        setShadowLayer(6f, 2f, 2f, Color.BLACK)
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B3FFB300")
    }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF1A1A1A")
        isFakeBoldText = true
    }

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)

    @Volatile
    private var cachedSignature: String = ""

    init {
        applyTextSizes()
    }

    /**
     * 画布尺寸变了（例如从 9:16 换成 3:4）必须同步水印位图，
     * 否则这张图会被 GL 拉伸到画布上，字号与留白都会变形。
     */
    fun setCanvasSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (this.width == width && this.height == height) return
        this.width = width
        this.height = height
        if (!bitmap.isRecycled) bitmap.recycle()
        bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        canvas = Canvas(bitmap)
        cachedSignature = ""
        applyTextSizes()
    }

    private fun applyTextSizes() {
        tagPaint.textSize = height * 0.030f
        mainPaint.textSize = height * 0.034f
        subPaint.textSize = height * 0.027f
        pillTextPaint.textSize = height * 0.028f
    }

    /**
     * 重绘水印；内容未变化时跳过，避免每帧上传纹理。
     *
     * 工位 / 单号 / 时间三个开关互相独立：关掉哪项就少画哪项，
     * 余下内容自动上移，**不留空行占位**。异常标签角标不受开关影响。
     *
     * @return true 表示位图已更新
     */
    fun render(
        waybill: String?,
        stationId: String,
        tags: List<String>,
        epochMs: Long,
        timeTrusted: Boolean,
        showStation: Boolean = true,
        showWaybill: Boolean = true,
        showTime: Boolean = true
    ): Boolean {
        val timeText = timeFormat.format(Date(epochMs)) + if (timeTrusted) "" else " *"
        val plan = WatermarkLayout.plan(
            waybill = waybill,
            stationId = stationId,
            showWaybill = showWaybill,
            showStation = showStation,
            showTime = showTime
        )
        val signature = plan.signature(tags, timeText)
        if (signature == cachedSignature) return false
        cachedSignature = signature

        // 必须用 CLEAR 模式清空：drawColor(TRANSPARENT) 在 SRC_OVER 下是空操作，
        // 会导致上一秒的单号/时间残留在位图上，成片出现"重影占位"。
        canvas.drawColor(0, PorterDuff.Mode.CLEAR)
        val margin = width * 0.028f
        val lineGap = height * 0.050f

        // 左上：按规划结果逐行画，关掉的项不会占位
        plan.lines.forEachIndexed { index, line ->
            canvas.drawText(
                line.text,
                margin,
                margin + lineGap * (index + 1),
                if (line.primary) mainPaint else subPaint
            )
        }

        // 左下：精确到秒的时间戳
        if (plan.showTime) {
            canvas.drawText(timeText, margin, height - margin, subPaint)
        }

        // 右上：异常标签胶囊
        if (tags.isNotEmpty()) {
            var right = width - margin
            for (tag in tags.reversed()) {
                val textWidth = pillTextPaint.measureText(tag)
                val padH = height * 0.014f
                val padV = height * 0.010f
                val pillWidth = textWidth + padH * 2
                val pillHeight = pillTextPaint.textSize + padV * 2
                val rect = RectF(
                    right - pillWidth,
                    margin,
                    right,
                    margin + pillHeight
                )
                canvas.drawRoundRect(rect, pillHeight / 2, pillHeight / 2, pillPaint)
                canvas.drawText(
                    tag,
                    rect.left + padH,
                    rect.top + padV + pillTextPaint.textSize * 0.85f,
                    pillTextPaint
                )
                right -= pillWidth + height * 0.012f
            }
        }
        return true
    }

    fun bitmap(): Bitmap = bitmap

    fun release() {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}
