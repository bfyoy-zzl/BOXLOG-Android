package com.boxlog.app.recorder

/** 轨道类型 */
enum class TrackType { VIDEO, AUDIO }

/**
 * 编码器输出的一帧音视频数据（深拷贝后进入延迟环形缓冲）。
 *
 * @param ptsUs 显示时间戳（微秒）
 * @param data 编码后的裸流；视频为 Annex-B（SPS/PPS/IDR）或 AVCC 长度前缀格式
 * @param isKeyFrame 视频 IDR 关键帧
 * @param durationUs 该帧时长（微秒），0 表示由写入器按恒定帧率推导
 */
class EncodedSample(
    val track: TrackType,
    val ptsUs: Long,
    val data: ByteArray,
    val isKeyFrame: Boolean = false,
    val durationUs: Long = 0L
) {
    val size: Int get() = data.size
}
