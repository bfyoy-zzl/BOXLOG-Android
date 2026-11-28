package com.boxlog.app.audio

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 极速音效的音型分类：必须靠关键词把"打标"和"作废/中断"区分开，
 * 否则异常标签会被播成警报音，长期作业会把提示音变成噪音。
 */
class AudioCueTest {

    @Test
    fun testSaveIsSuccess() {
        assertEquals(AudioCue.SUCCESS, AudioCue.forMessage("保存成功"))
        assertEquals(AudioCue.SUCCESS, AudioCue.forMessage("已保存 SF1012345678901"))
    }

    @Test
    fun testAbnormalFlagsUseLowTone() {
        assertEquals(AudioCue.ABNORMAL, AudioCue.forMessage("已标记异常"))
        assertEquals(AudioCue.ABNORMAL, AudioCue.forMessage("已标记少件"))
        assertEquals(AudioCue.ABNORMAL, AudioCue.forMessage("已标记破损"))
        assertEquals(AudioCue.ABNORMAL, AudioCue.forMessage("已标记错发"))
    }

    @Test
    fun testStartAndAppendUseShortBeep() {
        assertEquals(AudioCue.START, AudioCue.forMessage("开始录像"))
        assertEquals(AudioCue.START, AudioCue.forMessage("续录上一单，开始录像"))
        assertEquals(AudioCue.START, AudioCue.forMessage("开始工作，请在镜头下扫描面单"))
    }

    @Test
    fun testCancelAndInterruptUseWarning() {
        assertEquals(AudioCue.WARNING, AudioCue.forMessage("已作废，请重新扫描"))
        assertEquals(AudioCue.WARNING, AudioCue.forMessage("录像已中断，请检查"))
        assertEquals(AudioCue.WARNING, AudioCue.forMessage("存储空间不足 1GB，无法开始工作"))
    }

    @Test
    fun testAbnormalFlagWinsOverWarningKeywords() {
        // 文案里同时含"标记"和"异常"：异常是标签名，不是警报
        assertEquals(AudioCue.ABNORMAL, AudioCue.forMessage("已标记异常"))
    }

    @Test
    fun testNeutralFallback() {
        assertEquals(AudioCue.NEUTRAL, AudioCue.forMessage("已暂停工作"))
        assertEquals(AudioCue.NEUTRAL, AudioCue.forMessage("   "))
        assertEquals(AudioCue.NEUTRAL, AudioCue.forMessage(""))
    }
}
