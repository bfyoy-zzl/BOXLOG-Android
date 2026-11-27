package com.boxlog.app.model

/** 4 个主状态 */
enum class AppState {
    /** 未进入工作模式（预览暂停或未开启扫码监听） */
    IDLE_STOPPED,

    /** 已点击“开始工作”，摄像头常开监听面单与指令码 */
    WAITING_WAYBILL,

    /** 正在录制某运单 */
    RECORDING,

    /** 剩余空间 < 1GB 等致命硬件异常导致强制停录 */
    ERROR_HALTED
}

/** 当前录制上下文（内存态，不落盘） */
data class RecordingContext(
    val waybill: String,
    /** 同一单号第几段，1 = 首段（文件名无序号后缀），2 = `_02` */
    val sequence: Int,
    val startedAtElapsedMs: Long,
    val tags: List<String> = emptyList(),
    val bookmarks: List<Bookmark> = emptyList()
)

/** 保存录像时交给录制器 / 仓储层的快照 */
data class RecordingSnapshot(
    val waybill: String,
    val sequence: Int,
    val startedAtElapsedMs: Long,
    val durationMs: Long,
    val tags: List<String>,
    val bookmarks: List<Bookmark>,
    /** true = 丢弃环形缓冲尾部 trimTailMs 后封包 */
    val trimTail: Boolean,
    /** true = 立即作废并删除临时文件 */
    val discard: Boolean = false
)
