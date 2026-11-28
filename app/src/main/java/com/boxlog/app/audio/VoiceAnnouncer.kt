package com.boxlog.app.audio

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.boxlog.app.model.AudioFeedbackMode
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 音频反馈封装，三种模式：
 * - [AudioFeedbackMode.VOICE]：中文语音播报（离线引擎优先，队列防堆积）；
 * - [AudioFeedbackMode.BEEP_FAST]：ToneGenerator 短音，连续作业时比语音快得多；
 * - [AudioFeedbackMode.MUTE]：静音，只保留画面反馈。
 *
 * TTS / 提示音都按"可用则用、不可用就静默"处理，绝不阻塞取证流程。
 */
class VoiceAnnouncer(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ready = AtomicBoolean(false)
    private val lastSpokenAt = mutableMapOf<String, Long>()
    private val lastCueAt = mutableMapOf<AudioCue, Long>()

    @Volatile
    private var mode: AudioFeedbackMode = AudioFeedbackMode.VOICE

    private var tts: TextToSpeech? = null
    private var toneGenerator: ToneGenerator? = null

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

    /** 切换提示方式；从极速音效切走时释放 ToneGenerator，省一路音频资源 */
    fun setMode(next: AudioFeedbackMode) {
        if (next == mode) return
        mode = next
        if (next != AudioFeedbackMode.BEEP_FAST) releaseTone()
    }

    fun currentMode(): AudioFeedbackMode = mode

    /**
     * 统一的"说点什么 / 响一下"入口。
     *
     * 调用方只交中文文案，音型由 [AudioCue.forMessage] 分类；
     * 静音模式下直接返回，连 TTS 队列都不进。
     */
    fun speak(text: String) {
        when (mode) {
            AudioFeedbackMode.MUTE -> Unit
            AudioFeedbackMode.VOICE -> speakText(text)
            AudioFeedbackMode.BEEP_FAST -> playCue(AudioCue.forMessage(text))
        }
    }

    private fun speakText(text: String) {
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

    /**
     * 极速音效：所有音都在主线程串行发出，避免两条提示音叠在一起变成噪音。
     *
     * 同一音型 250ms 内去重，防止一次扫码被多帧识别成多次提示。
     */
    private fun playCue(cue: AudioCue) {
        val now = System.currentTimeMillis()
        val last = lastCueAt[cue]
        if (last != null && now - last < CUE_DEDUPE_MS) return
        lastCueAt[cue] = now
        if (lastCueAt.size > 16) {
            lastCueAt.entries.removeAll { now - it.value > 10_000L }
        }
        mainHandler.post {
            val tone = ensureTone() ?: return@post
            when (cue) {
                // 开始/续录：清脆单短音
                AudioCue.START -> tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120)

                // 保存成功：双短音（间隔 120ms）
                AudioCue.SUCCESS -> {
                    tone.startTone(ToneGenerator.TONE_PROP_ACK, 90)
                    mainHandler.postDelayed({
                        toneGenerator?.startTone(ToneGenerator.TONE_PROP_ACK, 90)
                    }, 210L)
                }

                // 打标：低沉提示音
                AudioCue.ABNORMAL -> tone.startTone(ToneGenerator.TONE_PROP_NACK, 200)

                // 作废 / 致命告警：双长警示音，必须比别的提示更"吵"
                AudioCue.WARNING -> {
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
                    mainHandler.postDelayed({
                        toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
                    }, 450L)
                }

                AudioCue.NEUTRAL -> tone.startTone(ToneGenerator.TONE_PROP_BEEP, 90)
            }
        }
    }

    private fun ensureTone(): ToneGenerator? {
        val current = toneGenerator
        if (current != null) return current
        val created = runCatching {
            ToneGenerator(AudioManager.STREAM_MUSIC, TONE_VOLUME)
        }.getOrNull()
        toneGenerator = created
        return created
    }

    private fun releaseTone() {
        val current = toneGenerator ?: return
        toneGenerator = null
        runCatching { current.release() }
    }

    fun release() {
        ready.set(false)
        tts?.stop()
        tts?.shutdown()
        tts = null
        releaseTone()
    }

    companion object {
        private const val DEDUPE_WINDOW_MS = 800L
        private const val CUE_DEDUPE_MS = 250L
        private const val TONE_VOLUME = 85
    }
}
