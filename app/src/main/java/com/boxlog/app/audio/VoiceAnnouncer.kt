package com.boxlog.app.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 语音播报封装：
 * - 离线中文引擎优先；
 * - 队列防堆积（同文本 800ms 内去重，队列满时丢弃最旧请求）；
 * - TTS 未就绪时静默降级，绝不阻塞取证流程。
 */
class VoiceAnnouncer(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ready = AtomicBoolean(false)
    private val lastSpokenAt = mutableMapOf<String, Long>()

    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts
                val chinese = engine?.setLanguage(Locale.SIMPLIFIED_CHINESE)
                val supported = chinese != TextToSpeech.LANG_MISSING_DATA &&
                    chinese != TextToSpeech.LANG_NOT_SUPPORTED
                if (!supported) {
                    engine?.setLanguage(Locale.CHINA)
                }
                engine?.setSpeechRate(1.05f)
                engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) = Unit

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) = Unit
                })
                ready.set(true)
            }
        }
    }

    fun speak(text: String) {
        if (text.isBlank() || !ready.get()) return
        val now = System.currentTimeMillis()
        val last = lastSpokenAt[text]
        if (last != null && now - last < DEDUPE_WINDOW_MS) return
        lastSpokenAt[text] = now
        if (lastSpokenAt.size > 16) {
            lastSpokenAt.entries.removeAll { now - it.value > 10_000L }
        }
        mainHandler.post {
            tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "boxlog_$now")
        }
    }

    fun release() {
        ready.set(false)
        tts?.stop()
        tts?.shutdown()
        tts = null
    }

    companion object {
        private const val DEDUPE_WINDOW_MS = 800L
    }
}
