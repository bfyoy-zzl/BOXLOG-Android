package com.boxlog.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.boxlog.app.R
import com.boxlog.app.model.AudioFeedbackMode
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 音频反馈封装，三种模式：
 * - [AudioFeedbackMode.VOICE]：预置语音走 [SoundPool] 内存秒播，未命中的文本才用离线 TTS；
 * - [AudioFeedbackMode.BEEP_FAST]：ToneGenerator 短音，连续作业时比语音快得多；
 * - [AudioFeedbackMode.MUTE]：静音，只保留画面反馈。
 *
 * 语音为什么不用 TTS 播：国产 ROM 的 TTS 首次合成要 4~5 秒（有的还要连云），
 * 扫完码等半句"保存成功"毫无意义。这里把 12 条固定文案预装成 mp3，
 * 开机 load() 进内存，播放延迟只有几毫秒。TTS 仅作为动态文案的兜底。
 */
class VoiceAnnouncer(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ready = AtomicBoolean(false)
    private val lastSpokenAt = mutableMapOf<String, Long>()
    private val lastCueAt = mutableMapOf<AudioCue, Long>()

    @Volatile
    private var mode: AudioFeedbackMode = AudioFeedbackMode.VOICE

    /**
     * 提示音量（10..100）。
     *
     * 三种输出共用这一档：SoundPool 的左右声道增益、ToneGenerator 的 0..100 音量、
     * TTS 的 `KEY_PARAM_VOLUME`。默认满音量，设置页拖滑块会实时改。
     */
    @Volatile
    private var volumePercent: Int = 100

    private var tts: TextToSpeech? = null
    private var toneGenerator: ToneGenerator? = null

    /** 预置语音池；设备不支持时降级为纯 TTS */
    private val soundPool: SoundPool? = createSoundPool()

    private val soundIds = HashMap<VoicePrompt, Int>()

    /** load() 是异步的，只有回调 status=0 的 sample 才能播 */
    private val loadedSamples: MutableSet<Int> = Collections.synchronizedSet(HashSet())

    @Volatile
    private var lastStreamId: Int? = null

    /** 预置语音全部载入后只记一次日志，方便现场排查"没声音" */
    private val loadReported = AtomicBoolean(false)

    init {
        preloadPresets()
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts
                if (engine != null) {
                    selectOfflineVoice(engine)
                    engine.setSpeechRate(1.05f)
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) = Unit

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) = Unit
                    })
                    ready.set(true)
                }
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
     * 设置提示音量（10..100）。越界值直接收敛，不做异常提示。
     *
     * ToneGenerator 的音量是构造参数，改档必须重建，所以这里先释放（下次播放时按新音量重建）。
     */
    fun setVolume(percent: Int) {
        val next = percent.coerceIn(MIN_VOLUME, MAX_VOLUME)
        if (next == volumePercent) return
        volumePercent = next
        releaseTone()
        Log.i(TAG, "提示音量 = $next%")
    }

    fun currentVolume(): Int = volumePercent

    /** 试听：设置页拖完滑块立刻听一耳朵，绕过 800ms 去重窗口，连着调也能听到 */
    fun preview() {
        when (mode) {
            AudioFeedbackMode.MUTE -> Unit
            AudioFeedbackMode.BEEP_FAST -> playCue(AudioCue.START)
            AudioFeedbackMode.VOICE ->
                if (!playPreset(VoicePrompt.START_RECORD)) speakWithTts("开始录像")
        }
    }

    /**
     * 统一的"说点什么 / 响一下"入口。
     *
     * 调用方只交中文文案；VOICE 模式下先查预置语音，命中即秒播，未命中才交给 TTS。
     * 静音模式下直接返回，连音频设备都不碰。
     */
    fun speak(text: String) {
        when (mode) {
            AudioFeedbackMode.MUTE -> Unit
            AudioFeedbackMode.VOICE -> speakVoice(text)
            AudioFeedbackMode.BEEP_FAST -> playCue(AudioCue.forMessage(text))
        }
    }

    private fun speakVoice(text: String) {
        if (text.isBlank()) return
        val now = System.currentTimeMillis()
        val last = lastSpokenAt[text]
        if (last != null && now - last < DEDUPE_WINDOW_MS) return
        lastSpokenAt[text] = now
        if (lastSpokenAt.size > 16) {
            lastSpokenAt.entries.removeAll { now - it.value > 10_000L }
        }

        val prompt = VoiceScript.match(text)
        if (prompt != null && playPreset(prompt)) return
        speakWithTts(text)
    }

    /**
     * 播放预置语音。先 [SoundPool.stop] 掉上一条，避免 `maxStreams = 1` 时
     * 新旧两条在系统层排队或叠音；整个调用是毫秒级的，不需要切主线程。
     */
    private fun playPreset(prompt: VoicePrompt): Boolean {
        val pool = soundPool ?: return false
        val sampleId = soundIds[prompt] ?: return false
        if (!loadedSamples.contains(sampleId)) return false
        lastStreamId?.let { runCatching { pool.stop(it) } }
        val gain = volumePercent / 100f
        val streamId = runCatching { pool.play(sampleId, gain, gain, 1, 0, 1f) }.getOrDefault(0)
        lastStreamId = streamId.takeIf { it != 0 }
        return streamId != 0
    }

    private fun speakWithTts(text: String) {
        if (!ready.get()) return
        val now = System.currentTimeMillis()
        val gain = volumePercent / 100f
        mainHandler.post {
            // QUEUE_FLUSH：打断上一条立即播本次，避免排队把提示音拖到几秒之后
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, gain)
            }
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "boxlog_$now")
        }
    }

    private fun preloadPresets() {
        val pool = soundPool ?: return
        pool.setOnLoadCompleteListener { _, sampleId, status ->
            if (status == 0) {
                loadedSamples.add(sampleId)
                reportLoadedOnce()
            } else {
                Log.w(TAG, "预置语音加载失败 sampleId=$sampleId status=$status")
            }
        }
        VoicePrompt.entries.forEach { prompt ->
            val resId = rawResId(prompt)
            if (resId != 0) {
                runCatching { pool.load(appContext, resId, 1) }
                    .getOrNull()
                    ?.let { soundIds[prompt] = it }
            }
        }
    }

    private fun reportLoadedOnce() {
        if (loadReported.get() || loadedSamples.size < soundIds.size) return
        if (loadReported.compareAndSet(false, true)) {
            Log.i(TAG, "预置语音已载入 ${loadedSamples.size}/${soundIds.size}")
        }
    }

    /**
     * 优先挑**纯离线**的中文语音。
     *
     * 国产 ROM 常把默认引擎指向云端音色，合成要连网、超时就退化成 4~5 秒的静默；
     * `isNetworkConnectionRequired = false` 的音色是打包在本地的，合成几乎无延迟。
     */
    private fun selectOfflineVoice(engine: TextToSpeech) {
        val offline = runCatching { engine.voices }.getOrNull()
            ?.asSequence()
            ?.filter { voice ->
                voice.locale.language == Locale.CHINESE.language &&
                    runCatching { !voice.isNetworkConnectionRequired }.getOrDefault(false)
            }
            ?.sortedWith(
                compareBy<Voice> { if (it.locale.country == Locale.CHINA.country) 0 else 1 }
                    .thenBy { it.name }
            )
            ?.firstOrNull()

        if (offline != null && runCatching { engine.voice = offline }.isSuccess) return

        // 没有离线音色就退回按语言设置，至少保证能出声
        val chinese = engine.setLanguage(Locale.SIMPLIFIED_CHINESE)
        if (chinese == TextToSpeech.LANG_MISSING_DATA ||
            chinese == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            engine.setLanguage(Locale.CHINA)
        }
    }

    private fun createSoundPool(): SoundPool? = runCatching {
        SoundPool.Builder()
            .setMaxStreams(MAX_STREAMS)
            .setAudioAttributes(
                // 必须走媒体通道：MIUI 等 ROM 会把"系统音效/辅助"通道整体压低，
                // 而用户按音量键调的是媒体音量——同一条通道才不会出现"调大了还是听不见"。
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
    }.getOrNull()

    /** 预置语音与 res/raw 的对应关系；写死而不是 getIdentifier，避免混淆后查不到 */
    private fun rawResId(prompt: VoicePrompt): Int = when (prompt) {
        VoicePrompt.START_WORK -> R.raw.voice_start_work
        VoicePrompt.START_RECORD -> R.raw.voice_start_record
        VoicePrompt.SAVE_SUCCESS -> R.raw.voice_save_success
        VoicePrompt.FLAG_ABNORMAL -> R.raw.voice_flag_abnormal
        VoicePrompt.FLAG_MISSING -> R.raw.voice_flag_missing
        VoicePrompt.FLAG_DAMAGED -> R.raw.voice_flag_damaged
        VoicePrompt.FLAG_WRONG -> R.raw.voice_flag_wrong
        VoicePrompt.APPEND_RECORD -> R.raw.voice_append_record
        VoicePrompt.CANCEL_RECORD -> R.raw.voice_cancel_record
        VoicePrompt.NO_HISTORY -> R.raw.voice_no_history
        VoicePrompt.WARNING -> R.raw.voice_warning
        VoicePrompt.PAUSE_WORK -> R.raw.voice_pause_work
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
            ToneGenerator(AudioManager.STREAM_MUSIC, volumePercent.coerceIn(0, 100))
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
        lastStreamId?.let { id -> runCatching { soundPool?.stop(id) } }
        lastStreamId = null
        loadedSamples.clear()
        soundIds.clear()
        runCatching { soundPool?.release() }
        releaseTone()
    }

    companion object {
        private const val TAG = "VoiceAnnouncer"
        private const val MAX_STREAMS = 1
        private const val DEDUPE_WINDOW_MS = 800L
        private const val CUE_DEDUPE_MS = 250L

        /** 与 [com.boxlog.app.model.SessionConfig.MIN_AUDIO_VOLUME] 保持一致 */
        private const val MIN_VOLUME = 10
        private const val MAX_VOLUME = 100
    }
}
