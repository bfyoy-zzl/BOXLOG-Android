package com.boxlog.app.storage

/**
 * 预制指令卡 PDF。
 *
 * 三份版式是设计定稿，直接打进 assets：应用只负责**预览与下载**，
 * 不在这里重新排版或拆分纸张。
 */
data class CardPreset(
    /** 稳定标识，界面选中状态用它 */
    val id: String,
    /** 选择器上的名字 */
    val title: String,
    /** 副标题：页数 + 纸张尺寸 */
    val subtitle: String,
    /** assets 下的文件名 */
    val assetName: String,
    /** 导出到下载目录时的文件名 */
    val fileName: String
)

object CommandCardSpec {

    const val ASSET_DIR = "command_cards"

    /** 手机端排版设计器（纯离线，数据、二维码都在网页里本地生成） */
    const val DESIGNER_ASSET_DIR = "editor"
    const val DESIGNER_ASSET = "$DESIGNER_ASSET_DIR/boxlog_editor_mobile.html"

    /** 设计器的 file:// 地址，WebView 直接 loadUrl 用 */
    const val DESIGNER_URL = "file:///android_asset/$DESIGNER_ASSET"

    val presets: List<CardPreset> = listOf(
        CardPreset(
            id = "bw_thermal",
            title = "黑白省墨-热敏",
            subtitle = "7 页 · 130×76mm",
            assetName = "bw_thermal_130x76.pdf",
            fileName = "BOXLOG_黑白省墨版_热敏纸130x76.pdf"
        ),
        CardPreset(
            id = "industrial_a4",
            title = "工业高反差-A4",
            subtitle = "1 页 · 210×297mm",
            assetName = "industrial_a4_7in1.pdf",
            fileName = "BOXLOG_工业高反差_A4七合一.pdf"
        ),
        CardPreset(
            id = "fullcolor_a4",
            title = "全彩卡片-A4",
            subtitle = "1 页 · 210×297mm",
            assetName = "fullcolor_a4_7in1.pdf",
            fileName = "BOXLOG_全彩卡片_A4七合一.pdf"
        )
    )

    fun byId(id: String): CardPreset? = presets.firstOrNull { it.id == id }

    /** assets 内的路径，如 `command_cards/bw_thermal_130x76.pdf` */
    fun assetPath(preset: CardPreset): String = "$ASSET_DIR/${preset.assetName}"
}
