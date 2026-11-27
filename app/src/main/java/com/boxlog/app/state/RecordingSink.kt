package com.boxlog.app.state

import com.boxlog.app.model.AppState
import com.boxlog.app.model.Bookmark
import com.boxlog.app.model.RecordingSnapshot

/**
 * 状态机对外副作用出口：录制器启停、UI 刷新、TTS 播报。
 *
 * 状态机本身不持有 Android 依赖，所有副作用均通过该接口转交。
 */
interface RecordingSink {

    fun onStateChanged(state: AppState)

    /** 开始录制某单（含续录） */
    fun onRecordingStarted(snapshot: RecordingSnapshot)

    /** 录制结束：正常保存（trimTail = true）或作废（discard = true） */
    fun onRecordingFinished(snapshot: RecordingSnapshot)

    /** 新增异常标签（画面角标 + 书签） */
    fun onTagAdded(label: String, bookmark: Bookmark)

    /** 语音播报 */
    fun onAnnounce(text: String)

    companion object {
        val NO_OP: RecordingSink = object : RecordingSink {
            override fun onStateChanged(state: AppState) = Unit
            override fun onRecordingStarted(snapshot: RecordingSnapshot) = Unit
            override fun onRecordingFinished(snapshot: RecordingSnapshot) = Unit
            override fun onTagAdded(label: String, bookmark: Bookmark) = Unit
            override fun onAnnounce(text: String) = Unit
        }
    }
}
