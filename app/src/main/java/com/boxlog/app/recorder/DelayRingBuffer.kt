package com.boxlog.app.recorder

import java.util.ArrayDeque

/**
 * 延迟环形缓冲（Delay Ring Buffer）。
 *
 * 核心思想：编码器输出的帧先在内存里「滞留」trimTailMs，只有已滑出延迟窗口的帧才落盘。
 * 因此收到 STOP / 切单信号时，只需丢弃队列里剩下的最近 trimTailMs 帧并关闭写入器，
 * 保存动作是毫秒级的，完全不需要事后重编码裁剪。
 *
 * `trimTailUs == 0` 表示用户选择「不截尾」：帧不做任何滞留、随到随写，
 * 停止时队列必然为空，尾部画面一帧不丢。
 */
class DelayRingBuffer(
    private val trimTailUs: Long,
    private val writer: SegmentWriter,
    /** 短录像边界保护：落盘为 0 时保留最早 1 个 GOP，避免 0 字节空文件 */
    private val keepFirstGopWhenEmpty: Boolean = true
) {

    private val queue = ArrayDeque<EncodedSample>()

    private var firstVideoPtsUs: Long? = null
    private var latestVideoPtsUs: Long? = null

    private var writtenVideoFrames: Int = 0
    private var writtenSamples: Int = 0
    private var writtenDurationUs: Long = 0

    @Volatile
    private var finished = false

    /** 当前仍在内存中（即将被丢弃的尾部）的帧数 */
    val bufferedSampleCount: Int get() = queue.size

    /** 已交给写入器的视频帧数 */
    val writtenVideoFrameCount: Int get() = writtenVideoFrames

    /** 已落盘样本数 */
    val writtenSampleCount: Int get() = writtenSamples

    /**
     * 入队编码帧。
     *
     * 首帧关键帧对齐：写入器收到首个视频帧前，丢弃所有非关键帧视频包，
     * 以及早于首关键帧的音频包，确保文件开屏不花屏。
     */
    @Synchronized
    fun push(sample: EncodedSample) {
        if (finished) return

        if (sample.track == TrackType.VIDEO) {
            val anchor = firstVideoPtsUs
            if (anchor == null) {
                if (!sample.isKeyFrame) return
                firstVideoPtsUs = sample.ptsUs
            }
            val latest = latestVideoPtsUs
            latestVideoPtsUs = if (latest == null) sample.ptsUs else maxOf(latest, sample.ptsUs)
        } else {
            val anchor = firstVideoPtsUs ?: return
            if (sample.ptsUs < anchor) return
        }

        queue.addLast(sample)
        drainReadySamples()
    }

    /** 把已滑出延迟窗口的帧按时间顺序送入写入器 */
    private fun drainReadySamples() {
        val latest = latestVideoPtsUs ?: return
        while (queue.isNotEmpty()) {
            val head = queue.peekFirst()
            // trimTailUs == 0（用户选「不截尾」）时不做任何滞留：每帧随到随写，
            // 停止时队列里没有残余，因此尾帧一帧都不会被丢弃。
            // （此时不能只靠 `latest - head >= 0`：音频 pts 偶尔略超最新视频帧，
            //   那个比较会把它压到队列里，停止时就白丢了。）
            if (trimTailUs <= 0L || latest - head.ptsUs >= trimTailUs) {
                queue.removeFirst()
                emit(head)
            } else {
                break
            }
        }
    }

    /**
     * 截尾停止：丢弃最近 trimTailMs 的帧，关闭写入器。
     *
     * 整个过程不再向磁盘写尾部数据，保存为毫秒级操作。
     * `trimTailUs == 0` 时队列里本来就没有滞留帧，等同「不截尾」直接收尾。
     */
    @Synchronized
    fun stopAndDiscardTail() {
        if (finished) return
        finished = true

        if (writtenVideoFrames == 0 && keepFirstGopWhenEmpty) {
            flushFirstGopFallback()
        }
        queue.clear()
        writer.finish()
    }

    /** 立即丢弃全部缓冲并关闭（异常 / 作废场景，不保留任何尾部帧） */
    @Synchronized
    fun abort() {
        if (finished) return
        finished = true
        queue.clear()
        writer.finish()
    }

    /**
     * 短录像保护：当实际落盘时长为 0 时，保留队列中最早的 1 个 GOP（关键帧到下一个关键帧前）。
     */
    private fun flushFirstGopFallback() {
        if (queue.isEmpty()) return
        val keep = ArrayList<EncodedSample>(queue.size)
        var keyFrameCount = 0
        for (sample in queue) {
            if (sample.track == TrackType.VIDEO && sample.isKeyFrame) {
                keyFrameCount++
                if (keyFrameCount == 2) break
            }
            keep.add(sample)
        }
        if (keep.none { it.track == TrackType.VIDEO }) {
            keep.clear()
            keep.addAll(queue)
        }
        keep.forEach(::emit)
    }

    private fun emit(sample: EncodedSample) {
        writer.onSample(sample)
        writtenSamples++
        if (sample.track == TrackType.VIDEO) {
            writtenVideoFrames++
            writtenDurationUs = sample.ptsUs
        }
    }

    /** 已落盘视频时长（微秒，按最后一帧 pts 计） */
    fun writtenVideoDurationUs(): Long = writtenDurationUs
}
