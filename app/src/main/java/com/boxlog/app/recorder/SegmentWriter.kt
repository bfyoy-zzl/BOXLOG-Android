package com.boxlog.app.recorder

/** 落盘写入器：延迟环形缓冲把「已经过延迟窗口」的帧交给它 */
interface SegmentWriter {
    fun onSample(sample: EncodedSample)
    fun finish()
}
