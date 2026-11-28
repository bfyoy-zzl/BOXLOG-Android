package com.boxlog.app.recorder

/**
 * 帧时长推导与 mdat 交错排布（纯 Kotlin，可直接 JVM 单测）。
 *
 * 为什么需要它：
 * - 编码器偶尔会在起拍阶段输出不均匀的帧间隔（首关键帧前 AE 未收敛、首帧延迟出队），
 *   如果一律按写死的 30fps 帧时长填 `stts/trun`，播放器会按 33ms 均匀铺时间线，
 *   与真实采集时刻错开，表现为「第 1 秒画面追帧 / 卡顿一下」；
 * - 样本在 mdat 里按「视频全在前、音频全在后」排列时，播放器起播要跨越大段文件
 *   跳读音频，同样会在第 1 秒出现缓冲卡顿，因此需要按时间切成约 1 秒的 chunk 交错写入。
 */
internal object FrameTiming {

    /** 30fps 兜底帧时长（timescale 与调用方一致） */
    const val DEFAULT_VIDEO_FRAME_TS = 3_000L

    /** 单帧时长上限：1 秒。异常巨大的间隔（暂停 / 断流）不得拉长整条时间线 */
    const val MAX_VIDEO_FRAME_TS = 90_000L

    /** 音频帧（AAC 1024 samples @44.1kHz）兜底时长 */
    const val DEFAULT_AUDIO_FRAME_TS = 1_024L

    /**
     * 按相邻两帧真实间隔推导每帧时长。
     *
     * - 第 i 帧时长 = pts[i+1] - pts[i]；
     * - 间隔 <= 0（同一时刻重复出帧）或超过 [maxTs]（断流）时用兜底值 / 上限收敛；
     * - 最后一帧没有「下一帧」，沿用前一帧的时长，列表只有一帧时用 [defaultTs]。
     *
     * 返回值与 [ptsTs] 长度一一对应，总和即整条轨道的真实时长。
     */
    fun durations(ptsTs: List<Long>, defaultTs: Long, maxTs: Long): LongArray {
        if (ptsTs.isEmpty()) return LongArray(0)
        val out = LongArray(ptsTs.size)
        var lastValid = defaultTs
        for (i in ptsTs.indices) {
            val delta = if (i < ptsTs.lastIndex) ptsTs[i + 1] - ptsTs[i] else -1L
            val resolved = resolve(delta, lastValid, defaultTs, maxTs)
            out[i] = resolved
            lastValid = resolved
        }
        return out
    }

    /** 单个间隔 → 合法帧时长 */
    fun resolve(deltaTs: Long, previousTs: Long, defaultTs: Long, maxTs: Long): Long =
        when {
            deltaTs <= 0L -> if (previousTs > 0L) previousTs else defaultTs
            deltaTs > maxTs -> maxTs
            else -> deltaTs
        }
}

/** mdat 内的一个 chunk：同一轨道上连续的一段样本 */
internal data class Mp4Chunk(
    val track: TrackType,
    val firstSampleIndex: Int,
    val sampleCount: Int
) {
    val isVideo: Boolean get() = track == TrackType.VIDEO
}

internal object SampleInterleaver {

    /** chunk 目标时长：约 1 秒一次轨间切换，兼顾起播寻址与索引体积 */
    const val DEFAULT_CHUNK_US = 1_000_000L

    /**
     * 把两条轨道的样本按时间顺序切成约 [chunkTargetUs] 秒的 chunk。
     *
     * 结果只描述「谁在前、连续几个样本」，偏移/大小由调用方按实际字节累加。
     */
    fun plan(
        video: List<SampleRef>,
        audio: List<SampleRef>,
        videoTimescale: Int = Fmp4SegmentWriter.VIDEO_TIMESCALE,
        audioTimescale: Int = Fmp4SegmentWriter.AUDIO_TIMESCALE,
        chunkTargetUs: Long = DEFAULT_CHUNK_US
    ): List<Mp4Chunk> {
        val chunks = ArrayList<Mp4Chunk>()
        var v = 0
        var a = 0
        while (v < video.size || a < audio.size) {
            val takeVideo = when {
                v >= video.size -> false
                a >= audio.size -> true
                else -> toUs(video[v].ptsTs, videoTimescale) <= toUs(audio[a].ptsTs, audioTimescale)
            }
            if (takeVideo) {
                val startUs = toUs(video[v].ptsTs, videoTimescale)
                var count = 0
                while (v < video.size &&
                    (count == 0 || toUs(video[v].ptsTs, videoTimescale) - startUs < chunkTargetUs)
                ) {
                    v++
                    count++
                }
                chunks.add(Mp4Chunk(TrackType.VIDEO, v - count, count))
            } else {
                val startUs = toUs(audio[a].ptsTs, audioTimescale)
                var count = 0
                while (a < audio.size &&
                    (count == 0 || toUs(audio[a].ptsTs, audioTimescale) - startUs < chunkTargetUs)
                ) {
                    a++
                    count++
                }
                chunks.add(Mp4Chunk(TrackType.AUDIO, a - count, count))
            }
        }
        return chunks
    }

    /** 每个 chunk 的字节数（样本大小求和） */
    fun chunkSizes(
        chunks: List<Mp4Chunk>,
        video: List<SampleRef>,
        audio: List<SampleRef>
    ): LongArray = LongArray(chunks.size) { index ->
        val chunk = chunks[index]
        val samples = if (chunk.isVideo) video else audio
        var size = 0L
        for (i in chunk.firstSampleIndex until chunk.firstSampleIndex + chunk.sampleCount) {
            size += samples[i].size
        }
        size
    }

    private fun toUs(ts: Long, timescale: Int): Long =
        if (timescale <= 0) ts else ts * 1_000_000L / timescale
}
