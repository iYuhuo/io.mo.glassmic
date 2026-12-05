package io.mo.glassmic.data.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import dagger.hilt.android.qualifiers.ApplicationContext
import io.mo.glassmic.audio.BufferedPcmSource
import io.mo.glassmic.audio.FileAudioSource
import io.mo.glassmic.audio.Pcm16Converter
import io.mo.glassmic.audio.SharedPcmPublisher
import io.mo.glassmic.audio.SilenceSource
import io.mo.glassmic.R
import io.mo.glassmic.audio.tts.PcmSink
import io.mo.glassmic.audio.tts.TtsProgress
import io.mo.glassmic.audio.tts.TtsRequest
import io.mo.glassmic.audio.tts.TtsSynthesizerFactory
import io.mo.glassmic.core.model.SourceType
import io.mo.glassmic.data.config.AppLocale
import io.mo.glassmic.data.config.ConfigStore
import io.mo.glassmic.data.db.AudioDao
import io.mo.glassmic.data.runtime.RuntimeStateHolder
import io.mo.glassmic.log.GlassLog
import io.mo.glassmic.memory.MemoryPressure
import io.mo.glassmic.memory.MemoryPressureBus
import io.mo.glassmic.memory.MemoryReleasable
import io.mo.glassmic.root.LiveCaptureController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 把 UI 的"设为当前音源"动作衔接到音频管线。
 *
 * - 修改 RuntimeStateHolder 当前音源
 * - 通知 SharedPcmPublisher 切换 source
 * - 持久化当前选中 ID 到 ConfigStore（用于重启后恢复显示）
 *
 * 不负责 BootGate / SafeMode 判断——这些在 EffectiveSourceResolver 里。
 */
@Singleton
class PlaybackController @Inject constructor(
    private val publisher: SharedPcmPublisher,
    private val resolver: AudioFileResolver,
    private val configStore: ConfigStore,
    private val runtime: RuntimeStateHolder,
    private val dao: AudioDao,
    private val ttsFactory: TtsSynthesizerFactory,
    private val ttsProgress: TtsProgress,
    private val liveCapture: LiveCaptureController,
    @ApplicationContext private val context: Context
) : MemoryReleasable {
    private val sourceSwitchMutex = Mutex()

    /**
     * 暂停中的实时会话包名。实时音频没法像文件那样"静音暂停"——只要会话还在，原 App 的声
     * 音就仍被抓进 loopback（既不出声也听不到）。所以暂停等于关会话、交还真麦克风，
     * 继续时按这个包名重新接上。
     */
    private val pausedLive = MutableStateFlow<String?>(null)

    /** 非 null 表示实时音频正暂停在 [pausedLive] 这个包上，UI 据此保持播放键可点。 */
    val pausedLiveSource: StateFlow<String?> = pausedLive.asStateFlow()

    /**
     * 实时音源的所有过渡（开始/暂停/继续/停止/重开关）都串行执行。
     *
     * root 启动和关闭分别要等 READY 和进程退出（合计数秒），若允许并发，旧的"暂停"协程会
     * 在"继续"刚建好会话后把它关掉，或把用户刚选的片段覆盖成静音。
     */
    private val liveMutex = Mutex()
    private val _sourceSwitchInFlight = MutableStateFlow(false)
    val sourceSwitchInFlight: StateFlow<Boolean> = _sourceSwitchInFlight.asStateFlow()

    private suspend fun <T> withSourceSwitch(block: suspend () -> T): T {
        _sourceSwitchInFlight.value = true
        return try { block() } finally { _sourceSwitchInFlight.value = false }
    }

    /** 用户每次主动切源/暂停/继续都自增；后台过渡提交前据此判断自己是否已被取代。 */
    private val liveIntent = AtomicLong(0L)

    /** 正在启动或继续中的实时包，供暂停按钮在过渡窗口期取消它。 */
    @Volatile private var openingLive: OpeningLive? = null

    /** 暂停过渡进行中：连点暂停不重复下发媒体命令，也不重新打开会话。 */
    @Volatile private var pauseInFlight = false

    private data class OpeningLive(val packageName: String, val intent: Long)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        // 本类持有整个进程里最大的一块可丢弃内存（TTS 生成的 PCM），登记到内存压力总线
        MemoryPressureBus.register(this)
        // 服务停止（用户关闭总开关 / 安全模式）时结束实时抓取：root 进程和 AudioPolicy 不能在服务之外常驻
        scope.launch {
            runtime.flow.map { it.enabled }.distinctUntilChanged().collect { enabled ->
                if (enabled) return@collect
                // 先清暂停态：暂停时运行态已经是 REAL_MIC，只判断 currentSourceType 会把
                // pausedLive 永远留在 UI 上（服务都关了还显示"已暂停"）。
                val paused = takePausedLive()
                nextLiveIntent()
                if (paused != null) {
                    // 原 App 是被我们暂停的，服务停了就恢复它的播放，别让它一直停着
                    scope.launch { runCatching { liveCapture.resumePlayback(paused) } }
                }
                if (runtime.value.currentSourceType == SourceType.LIVE) {
                    GlassLog.b("Playback") { "服务已停止，结束实时应用音频" }
                    setRealMic()
                }
                liveCapture.close()
            }
        }
    }

    /** Linked documents keep their records on access failure so reauthorization can recover them. */
    suspend fun setCurrentClip(clipId: String, startPaused: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        _sourceSwitchInFlight.value = true
        try {
        // 选歌也必须和实时音频的启动/暂停/继续串行；否则正在启动的 root 会在
        // 这里切到文件之后又把实时源写回来，随后“切回真麦”看起来就失效了。
        nextLiveIntent()
        liveMutex.withLock {
            val clip = dao.findClip(clipId) ?: return@withContext false
            if (clip.hidden) return@withContext false
            if (clip.sourceUri == null && !resolver.fileFor(clip.relativePath).exists()) {
                GlassLog.b("Playback") { "音频文件丢失，清理记录: ${clip.relativePath}" }
                dao.deleteClip(clipId)
                return@withContext false
            }
            val src = runCatching { resolver.openSource(clip) }
                .onFailure { GlassLog.b("Playback") { "FileAudioSource 创建失败: ${it.message}" } }
                .getOrNull() ?: return@withContext false

            // 只有真正切成功才丢弃"实时已暂停"状态；加载失败时保留播放键，用户还能继续实时
            val pausedPkg = takePausedLive()
            sourceSwitchMutex.withLock {
                publisher.setSource(src, groupId = clip.groupId, audioId = clip.id)
                publisher.setPaused(startPaused)
                configStore.update {
                    it.setCurrentGroupId(clip.groupId)
                    it.setCurrentAudioId(clip.id)
                }
            }
            // 文件源不再需要 loopback AudioPolicy。必须关闭旧会话，否则它会继续占着
            // 实时状态/路由，之后从文件源点“切回真麦”时仍可能被旧会话拦截。
            runCatching { liveCapture.close() }
            if (pausedPkg != null) {
                // 恢复动作也在本次 source transition 内执行，新的切源不会被旧协程反向覆盖。
                runCatching { liveCapture.resumePlayback(pausedPkg) }
            }
            true
        }
        } finally { _sourceSwitchInFlight.value = false }
    }

    // ============ 文字转语音（先生成后播放） ============
    enum class TtsGen { IDLE, GENERATING, READY, FAILED }

    private val _ttsGen = MutableStateFlow(TtsGen.IDLE)
    /** 生成状态：供悬浮窗决定「播放」按钮是否可用。 */
    val ttsGen: StateFlow<TtsGen> = _ttsGen.asStateFlow()

    private val _ttsPreviewing = MutableStateFlow(false)
    /** 本地试听状态：供悬浮窗显示试听/停止按钮。 */
    val ttsPreviewing: StateFlow<Boolean> = _ttsPreviewing.asStateFlow()
    private var previewJob: Job? = null
    private var previewTrack: AudioTrack? = null

    @Volatile private var generatedTtsPcm: ByteArray? = null

    /**
     * 在本机扬声器/耳机试听上次生成的语音（不占用虚拟麦克风推流管线）。
     */
    suspend fun togglePreviewTts() = withContext(Dispatchers.IO) {
        if (_ttsPreviewing.value) {
            stopPreviewTts()
        } else {
            startPreviewTts()
        }
    }

    fun stopPreviewTts() {
        previewJob?.cancel()
        previewJob = null
        previewTrack?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        previewTrack = null
        _ttsPreviewing.value = false
    }

    private fun startPreviewTts() {
        val pcm = generatedTtsPcm ?: run {
            GlassLog.b("Playback") { "TTS 试听失败：尚未生成语音" }
            return
        }
        stopPreviewTts()
        previewJob = CoroutineScope(Dispatchers.IO).launch {
            _ttsPreviewing.value = true
            try {
                val minBuf = AudioTrack.getMinBufferSize(
                    MASTER_SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val track = AudioTrack(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                    AudioFormat.Builder()
                        .setSampleRate(MASTER_SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                    maxOf(minBuf, MASTER_SAMPLE_RATE * 2),
                    AudioTrack.MODE_STREAM,
                    AudioManager.AUDIO_SESSION_ID_GENERATE
                )
                previewTrack = track
                track.play()
                var written = 0
                val chunkSize = 4096
                while (isActive && written < pcm.size) {
                    val len = minOf(chunkSize, pcm.size - written)
                    val ret = track.write(pcm, written, len)
                    if (ret < 0) break
                    written += ret
                }
                // 等待缓冲音频播放完毕：计算实际播放时长
                val durationMs = pcm.size.toLong() * 1000 / (MASTER_SAMPLE_RATE * 2)
                delay(durationMs + 300)
            } catch (t: Throwable) {
                GlassLog.b("Playback") { "TTS 试听异常: ${t.message}" }
            } finally {
                previewTrack?.let {
                    runCatching { it.stop() }
                    runCatching { it.release() }
                }
                previewTrack = null
                _ttsPreviewing.value = false
            }
        }
    }

    /**
     * 生成 [text] 的语音并缓存为主格式 PCM（不立即播放）。成功返回 true。
     * 之后调用 [playGeneratedTts] 才真正喂给目标 App，可重复播放。
     */
    suspend fun generateTts(text: String): Boolean = withContext(Dispatchers.IO) {
        stopPreviewTts()
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return@withContext false
        _ttsGen.value = TtsGen.GENERATING
        generatedTtsPcm = null
        val ttsCfg = configStore.current().tts
        val synth = ttsFactory.current()
        val req = TtsRequest(
            text = trimmed,
            rate = ttsCfg.speechRate.takeIf { it > 0f } ?: 1f,
            pitch = ttsCfg.pitch.takeIf { it > 0f } ?: 1f,
            voice = ttsCfg.voice
        )
        ttsProgress.start()
        // AI TTS 可能先走一次 LLM 自动标签再合成，长文本两段加起来常超过 30s，给足余量
        val pcm = withTimeoutOrNull(TTS_GENERATE_TIMEOUT_MS) { synthesizeToMasterPcm(synth, req) }
        if (pcm == null) {
            ttsProgress.step(AppLocale.string(context, R.string.tts_step_timeout, TTS_GENERATE_TIMEOUT_MS / 1000))
        }
        if (pcm != null && pcm.isNotEmpty()) {
            generatedTtsPcm = pcm
            _ttsGen.value = TtsGen.READY
            GlassLog.b("Playback") { "TTS 已生成: ${trimmed.take(20)} (${pcm.size} B)" }
            true
        } else {
            _ttsGen.value = TtsGen.FAILED
            GlassLog.b("Playback") { "TTS 生成失败/超时: ${trimmed.take(20)}" }
            false
        }
    }

    private val _ttsDelayRemainingMs = MutableStateFlow(0L)
    /** 延时播放倒计时剩余毫秒，0 表示当前没有待播放的语音。供悬浮窗显示倒计时。 */
    val ttsDelayRemainingMs: StateFlow<Long> = _ttsDelayRemainingMs.asStateFlow()

    /**
     * 把上次生成的语音喂给目标 App，可重复调用重播。
     *
     * 配置了 tts.delay_ms 时先倒计时再出声，留出切到目标 App 的时间；
     * 倒计时期间可用 [cancelDelayedTts] 取消。返回 true 表示语音已真正开始播放
     * （被取消则返回 false）。
     */
    suspend fun playGeneratedTts(): Boolean = withContext(Dispatchers.IO) {
        stopPreviewTts()
        val pcm = generatedTtsPcm ?: return@withContext false

        val delayMs = configStore.current().tts.delayMs.toLong().coerceAtLeast(0L)
        if (delayMs > 0) {
            // 已有倒计时在跑时不叠加，交给调用方先取消
            if (_ttsDelayRemainingMs.value > 0L) return@withContext false
            val deadline = System.currentTimeMillis() + delayMs
            try {
                var remaining = delayMs
                while (remaining > 0) {
                    _ttsDelayRemainingMs.value = remaining
                    // 100ms 一档刷新，倒计时读数够跟手又不至于频繁重组
                    delay(remaining.coerceAtMost(COUNTDOWN_TICK_MS))
                    remaining = deadline - System.currentTimeMillis()
                }
            } catch (e: CancellationException) {
                // 取消后要清干净，否则下次播放会被上面的"已有倒计时"分支挡掉
                _ttsDelayRemainingMs.value = 0L
                GlassLog.b("Playback") { "TTS 延时播放已取消" }
                throw e
            }
            _ttsDelayRemainingMs.value = 0L
        }

        // 倒计时结束、真正切换音源时才作废正在进行的实时过渡（倒计时被取消则不受影响）
        nextLiveIntent()
        sourceSwitchMutex.withLock {
            val pausedPkg = takePausedLive()
            publisher.setSource(BufferedPcmSource(pcm))
            publisher.setPaused(false)
            if (pausedPkg != null) {
                runCatching { liveCapture.resumePlayback(pausedPkg) }
            }
            configStore.update {
                it.setCurrentGroupId("")
                it.setCurrentAudioId("")
            }
        }
        true
    }

    /** 倒计时归零，[playGeneratedTts] 的协程被取消后由调用方触发。 */
    fun clearTtsDelayCountdown() {
        _ttsDelayRemainingMs.value = 0L
    }

    /** 合成并转成主时钟格式（48kHz 单声道 PCM16）。 */
    private suspend fun synthesizeToMasterPcm(
        synth: io.mo.glassmic.audio.tts.SpeechSynthesizer,
        req: TtsRequest
    ): ByteArray? = suspendCancellableCoroutine { cont ->
        val out = ByteArrayOutputStream()
        var converter: Pcm16Converter? = null
        val sink = object : PcmSink {
            override fun onFormat(sampleRate: Int, channels: Int) {
                converter = Pcm16Converter(
                    sourceSampleRate = sampleRate.coerceAtLeast(8_000),
                    sourceChannels = channels.coerceAtLeast(1),
                    targetSampleRate = MASTER_SAMPLE_RATE,
                    targetChannels = MASTER_CHANNELS
                )
            }
            override fun onPcm(chunk: ByteArray) {
                val c = converter ?: return
                out.write(c.convert(chunk))
            }
            override fun onDone() {
                if (cont.isActive) cont.resumeWith(Result.success(out.toByteArray()))
            }
            override fun onError(message: String) {
                if (cont.isActive) cont.resumeWith(Result.success(null))
            }
        }
        synth.synthesize(req, sink)
        cont.invokeOnCancellation { synth.cancel() }
    }

    private companion object {
        const val MASTER_SAMPLE_RATE = 48_000
        const val MASTER_CHANNELS = 1
        const val COUNTDOWN_TICK_MS = 100L
        const val TTS_GENERATE_TIMEOUT_MS = 90_000L
    }

    // ============ 实时 App 音频（issue #42，实验） ============

    /** 每次主动切源/暂停/继续/停止都递增，用来作废已经过期的后台实时过渡。 */
    private fun nextLiveIntent(): Long = liveIntent.incrementAndGet()

    /** 当前实时音源的包名：优先正在运行的会话，其次上次选择的 App。 */
    private fun currentLivePackage(): String? =
        liveCapture.status.value.packageName.takeIf { it.isNotBlank() }
            ?: liveCapture.selectedPackage.value.takeIf { it.isNotBlank() }
            ?: pausedLive.value

    /** 原子地取出并清空暂停态。MutableStateFlow 没有 getAndSet，用它避免两处都以为自己是清理者。 */
    private fun takePausedLive(): String? = synchronized(pausedLive) {
        val pkg = pausedLive.value
        if (pkg != null) pausedLive.value = null
        pkg
    }

    /**
     * 把 [packageName] 正在播放的声音实时当作虚拟麦克风音源（root 抓取）。
     * 失败返回错误信息，成功返回 null。
     *
     * 成功后会恢复原 App 的播放：暂停实时音频时它被暂停过，从这里"重新开始"也应把它接上。
     */
    suspend fun setLiveSource(packageName: String): String? = withContext(Dispatchers.IO) {
        _sourceSwitchInFlight.value = true
        try {
        if (!runtime.value.enabled) return@withContext AppLocale.string(context, R.string.live_need_service)
        val previousPaused = takePausedLive()
        val intent = nextLiveIntent()
        val opening = OpeningLive(packageName, intent)
        openingLive = opening
        try {
            liveMutex.withLock {
                if (liveIntent.get() != intent) return@withLock null
                if (!runtime.value.enabled) return@withLock AppLocale.string(context, R.string.live_need_service)
                val wasLive = runtime.value.currentSourceType == SourceType.LIVE
                // 从"已暂停"重新开始同一个 App 等同"继续"，会话就绪后要恢复它的播放
                val resumeMedia = previousPaused == packageName
                // 同一 App 切到"接管原声"要重开策略：先暂停它，避免切换期间漏音
                val gapPaused = pauseBeforeMuting(packageName)
                val error = openLiveLocked(packageName, intent, resumeMedia = resumeMedia || gapPaused)
                if (error != null) {
                    if (liveIntent.get() == intent) {
                        // 之前有暂停中的会话就还原暂停态，让用户还能点"继续"重试
                        if (previousPaused != null) pausedLive.value = previousPaused
                        // 旧会话已经被 open() 关掉了，别停在"实时源 + 死会话"上：交回真麦
                        if (wasLive) fallbackToRealMicLocked()
                    }
                    // 切换接管设置失败：把为填补空窗而暂停的原 App 恢复播放
                    if (gapPaused && previousPaused == null && liveIntent.get() == intent) {
                        runCatching { liveCapture.resumePlayback(packageName) }
                    }
                    return@withLock error
                }
                if (liveIntent.get() != intent) return@withLock null
                if (previousPaused != null && previousPaused != packageName) {
                    // 换了音源：之前被暂停的原 App 恢复播放，别让它一直停着
                    if (liveIntent.get() == intent) runCatching { liveCapture.resumePlayback(previousPaused) }
                }
                null
            }
        } finally {
            if (openingLive === opening) openingLive = null
        }
        } finally { _sourceSwitchInFlight.value = false }
    }

    /**
     * 打开抓取会话并把发布器切过去。必须在 [liveMutex] 内调用。
     * 返回 null 表示成功（或被更新的操作取代），否则是错误信息。
     *
     * [resumeMedia] 只应从"继续"传入：会话就绪后恢复原 App 的播放。首次开始/重开接管
     * 时原 App 通常本来就在播，不该为了抓取去按别家 App 的播放键（没有媒体会话时会误伤）。
     */
    private suspend fun openLiveLocked(
        packageName: String,
        intent: Long,
        resumeMedia: Boolean = false
    ): String? {
        stopPreviewTts()
        val src = try {
            liveCapture.open(packageName, render = !liveCapture.muteOriginal.value)
        } catch (error: Exception) {
            return error.message ?: error.javaClass.simpleName
        }
        // root 授权可能耗时数秒，期间用户换了音源/停了服务就不再接上这个会话
        if (liveIntent.get() != intent) {
            runCatching { liveCapture.close() }
            return null
        }
        if (!runtime.value.enabled) {
            runCatching { liveCapture.close() }
            return AppLocale.string(context, R.string.live_need_service)
        }
        var swapped = false
        sourceSwitchMutex.withLock {
            if (liveIntent.get() == intent) {
                publisher.setSource(src)
                publisher.setPaused(false)
                // 和切源放在同一临界区，避免刚切到实时后又被别的动作改写持久化选择
                configStore.update {
                    it.setCurrentGroupId("")
                    it.setCurrentAudioId("")
                }
                swapped = true
            }
        }
        if (!swapped) {
            // 已被更新的切源动作取代：拆掉刚起来的 root 抓取，别留下无人使用的 AudioPolicy
            runCatching { liveCapture.close() }
            return null
        }
        if (liveIntent.get() != intent) {
            runCatching { liveCapture.close() }
            return null
        }
        // 会话接上后再让播放器继续，开头的声音才不会被漏掉
        if (resumeMedia) runCatching { liveCapture.resumePlayback(packageName) }
        return null
    }

    /** 实时会话已经不可用时的兜底：立刻交回真麦，UI 不留"实时 + 静音"的半死状态。 */
    private suspend fun fallbackToRealMicLocked() {
        sourceSwitchMutex.withLock {
            publisher.setSource(SilenceSource)
            publisher.setPaused(false)
            runtime.setSource(SourceType.REAL_MIC, groupId = null, audioId = null, durationMs = 0L)
        }
    }

    /**
     * 重开 AudioPolicy 前，如果当前策略让原声外放、而新策略要接管静音，先让原播放器停下；
     * 否则旧策略注销到新策略生效之间会漏出一两秒原声。返回是否为此暂停了原 App。
     *
     * 只在重开的是同一个 App 时才有意义：换 App 时旧会话本来就该退出接管、恢复外放。
     */
    private suspend fun pauseBeforeMuting(packageName: String): Boolean {
        if (!liveCapture.muteOriginal.value) return false
        if (liveCapture.status.value.packageName != packageName) return false
        if (liveCapture.currentRenderedToSpeaker() != true) return false
        val paused = runCatching { liveCapture.pausePlayback(packageName) }.getOrDefault(false)
        if (!paused) return false
        // 确认状态停下，并且抓到的 PCM 已经安静，再重开策略，避免切换空窗漏音
        val confirmed = liveCapture.awaitPlaybackStopped(packageName, 800) &&
            liveCapture.awaitCapturedSilence(200, 800)
        if (!confirmed) delay(300)
        return true
    }

    /** 切回真实麦克风：释放当前音源，运行态置 REAL_MIC，清空持久化选中。 */
    suspend fun setRealMic() = withContext(Dispatchers.IO) {
        _sourceSwitchInFlight.value = true
        try {
        // 和实时启动/暂停/选歌串行，避免旧的 root 启动协程在本次切换后又覆盖 REAL_MIC。
        nextLiveIntent()
        liveMutex.withLock {
            val pausedPkg = takePausedLive()
            sourceSwitchMutex.withLock {
                publisher.setSource(SilenceSource)
                publisher.setPaused(false)
                runtime.setSource(SourceType.REAL_MIC, groupId = null, audioId = null, durationMs = 0L)
                configStore.update {
                    it.setCurrentGroupId("")
                    it.setCurrentAudioId("")
                }
            }
            // 切回真麦后彻底释放实时 AudioPolicy/root 会话；只改 RuntimeState 不够，
            // 旧会话仍可能继续占用路由并让后续真麦看起来没有生效。
            runCatching { liveCapture.close() }
            if (pausedPkg != null) {
                // 恢复动作在本次切源临界区内完成，避免旧协程晚到覆盖新操作。
                runCatching { liveCapture.resumePlayback(pausedPkg) }
            }
        }
        } finally { _sourceSwitchInFlight.value = false }
    }

    suspend fun restorePersistedClip(): Boolean {
        val clipId = configStore.current().currentAudioId.takeIf { it.isNotBlank() } ?: return false
        return setCurrentClip(clipId, startPaused = true)
    }

    /** Removing a selected clip stops injection without unexpectedly enabling the real mic. */
    suspend fun clearRemovedClip() = withContext(Dispatchers.IO) {
        sourceSwitchMutex.withLock {
            val id = configStore.current().currentAudioId.takeIf { it.isNotBlank() } ?: return@withContext
            val clip = dao.findClip(id)
            if (clip != null && !clip.hidden) return@withContext
            publisher.setSource(SilenceSource)
            runtime.setSource(SourceType.SILENCE, groupId = null, audioId = null, durationMs = 0L)
            configStore.update { it.setCurrentGroupId("").setCurrentAudioId("") }
        }
    }

    val isPaused: Boolean get() = publisher.isPaused

    fun pause() {
        if (_sourceSwitchInFlight.value) return
        val pending = openingLive?.packageName
        val paused = pausedLive.value
        val live = runtime.value.currentSourceType == SourceType.LIVE || paused != null || pending != null
        if (!live) {
            // 歌单/TTS 的“暂停”语义不是停在当前片段继续占用虚拟麦克风，
            // 而是立即把输入切回真实麦克风；不能等文件自然播放到 EOF 才回退。
            scope.launch {
                setRealMic()
            }
            GlassLog.b("Playback") { "暂停歌单音频并立即切回真麦" }
            return
        }
        // 已经处于暂停态（真麦已经在用）：重复暂停不再下发一轮媒体命令；
        // 但如果正在"继续"途中，则继续往下走，用来取消这次继续。
        if (paused != null && pending == null && runtime.value.currentSourceType != SourceType.LIVE) {
            return
        }
        if (pauseInFlight) return
        // 先同步进入"暂停中"，UI 立即可见；真正的交接在协程里完成
        pausedLive.value = currentLivePackage() ?: paused ?: pending
        val intent = nextLiveIntent()
        pauseInFlight = true
        GlassLog.b("Playback") { "暂停实时应用音频：暂停原 App 并交回真麦" }
        scope.launch {
            try {
                liveMutex.withLock {
                    if (liveIntent.get() != intent) return@withLock
                    val pkg = pausedLive.value.orEmpty()
                    // 1) 让原 App 自己的播放器停下（只作用于它的媒体会话）
                    val mediaPaused = pkg.isNotBlank() &&
                        runCatching { liveCapture.pausePlayback(pkg) }.getOrDefault(false)
                    // 2) 立刻把麦克风交回真麦，但先不注销 AudioPolicy：
                    //    策略一注销，原 App 的音频就会立刻恢复外放。
                    var committed = false
                    sourceSwitchMutex.withLock {
                        if (liveIntent.get() == intent) {
                            publisher.setPaused(true)
                            runtime.setSource(SourceType.REAL_MIC, groupId = null, audioId = null, durationMs = 0L)
                            committed = true
                        }
                    }
                    if (!committed) {
                        // 已被"继续/切源/停止"取代：撤销刚才对原 App 的暂停
                        val handingOver = openingLive?.packageName == pkg
                        if (mediaPaused && !handingOver) runCatching { liveCapture.resumePlayback(pkg) }
                        return@withLock
                    }
                    // 3) 确认播放器真的停了再注销策略。只发 pause() 马上关会话时，
                    //    播放器还在处理命令/排空缓冲，原声会从扬声器或听筒漏出来。
                    val stopped = mediaPaused && liveCapture.awaitPlaybackStopped(pkg)
                    if (liveIntent.get() != intent) {
                        val handingOver = openingLive?.packageName == pkg
                        if (mediaPaused && !handingOver) runCatching { liveCapture.resumePlayback(pkg) }
                        return@withLock
                    }
                    if (!stopped) {
                        // 无法确认（没有通知使用权 / 没有媒体会话 / 播放器不响应）：
                        // 保留 AudioPolicy 让原 App 继续被静音，这样不会外放；
                        // "继续"时可以直接复用这个会话，不必重开 root 进程。
                        GlassLog.b("Playback") { "无法确认原 App 已停止，保留 AudioPolicy 静音原声" }
                        return@withLock
                    }
                    // 4) 状态已经离开 PLAYING，但播放器的输出缓冲/淡出往往还在出声：
                    //    等抓到的 PCM 真正安静下来再注销策略。这段时间 AudioPolicy 仍在
                    //    静音原声，麦克风已经是真麦，用户可以直接说话。
                    val silent = liveCapture.awaitCapturedSilence()
                    if (liveIntent.get() != intent) {
                        val handingOver = openingLive?.packageName == pkg
                        if (mediaPaused && !handingOver) runCatching { liveCapture.resumePlayback(pkg) }
                        return@withLock
                    }
                    if (!silent) {
                        // 还在出声（或无法判断）：保留策略继续静音，宁可暂不释放 root 进程
                        GlassLog.b("Playback") { "暂停后仍检测到原声，保留 AudioPolicy 静音原声" }
                        return@withLock
                    }
                    // 5) 已确认停止且尾音排空：先换成静音源再解除暂停。
                    //    顺序不能反：先 setPaused(false) 会让广播线程多播一帧实时音频到
                    //    耳返/录音端，同样会听到"很短的一下"。
                    sourceSwitchMutex.withLock {
                        if (liveIntent.get() == intent) {
                            publisher.setSource(SilenceSource)
                            publisher.setPaused(false)
                            runtime.setSource(SourceType.REAL_MIC, groupId = null, audioId = null, durationMs = 0L)
                        }
                    }
                    runCatching { liveCapture.close() }
                }
            } finally {
                pauseInFlight = false
            }
        }
    }

    fun resume() {
        val livePackage = pausedLive.value
        if (livePackage != null) {
            // 已经在接回来的路上（例如连点了两次播放）
            if (openingLive?.packageName == livePackage) return
            if (!runtime.value.enabled) {
                GlassLog.b("Playback") { "恢复实时应用音频失败：服务未开启" }
                return
            }
            val intent = nextLiveIntent()
            val opening = OpeningLive(livePackage, intent)
            openingLive = opening
            scope.launch {
                try {
                    liveMutex.withLock {
                        if (pausedLive.value != livePackage || liveIntent.get() != intent) return@withLock
                        // 暂停时保留了会话、且接管设置没变：直接恢复注入，不重开 root 进程
                        val canReuse = liveCapture.hasLiveSession() &&
                            liveCapture.currentRenderedToSpeaker() == !liveCapture.muteOriginal.value
                        if (canReuse) {
                            var resumed = false
                            sourceSwitchMutex.withLock {
                                if (liveIntent.get() == intent) {
                                    publisher.setPaused(false)
                                    runtime.setSource(SourceType.LIVE, groupId = null, audioId = null, durationMs = 0L)
                                    resumed = true
                                }
                            }
                            if (!resumed) return@withLock
                            if (liveIntent.get() != intent) return@withLock
                            pausedLive.value = null
                            runCatching { liveCapture.resumePlayback(livePackage) }
                            return@withLock
                        }
                        // 需要重开策略：若当前是外放而新设置要接管，先暂停原 App，避免切换期间漏音
                        pauseBeforeMuting(livePackage)
                        val error = openLiveLocked(livePackage, intent, resumeMedia = true)
                        if (liveIntent.get() != intent) return@withLock
                        if (error == null) {
                            pausedLive.value = null
                        } else {
                            // 失败时保留暂停态：原 App 仍是暂停的，真麦也仍然可用，用户可重试
                            pausedLive.value = livePackage
                            GlassLog.b("Playback") { "恢复实时应用音频失败: $error" }
                        }
                    }
                } finally {
                    if (openingLive === opening) openingLive = null
                }
            }
            return
        }
        publisher.setPaused(false)
        GlassLog.b("Playback") { "恢复" }
    }

    fun togglePause() {
        if (pausedLive.value != null || publisher.isPaused) resume() else pause()
    }

    suspend fun seekTo(positionMs: Long) = withContext(Dispatchers.IO) {
        publisher.seekCurrent(positionMs)
    }

    // ============ 公平运行内存：可回收内存 ============

    /**
     * 释放 TTS 生成缓存。
     *
     * 48kHz 单声道 PCM16 = 96KB/秒，一段一分钟的语音就是 5.6MB，是本进程最大的一块
     * 可丢弃内存。丢掉只影响「重复播放上一段语音」，用户重新生成即可恢复。
     *
     * 正在合成、或这段 PCM 正是当前音源（目标 App 正在读它）时绝不丢——那会直接打断
     * 核心功能。正在出声的音频管线在任何压力等级下都不动。
     */
    override fun onMemoryPressure(level: MemoryPressure): Long {
        val pcm = generatedTtsPcm ?: return 0L
        if (_ttsGen.value == TtsGen.GENERATING) return 0L
        if (publisher.playingBufferedPcm) return 0L
        val shouldDrop = when (level) {
            // 只是切到后台/系统轻度吃紧，用户可能马上回来重播，留着
            MemoryPressure.LIGHT -> false
            // 没有 App 在读 PCM 时才丢，避免录音过程中用户点重播落空
            MemoryPressure.MODERATE -> publisher.consumerCount == 0
            else -> true
        }
        if (!shouldDrop) return 0L
        generatedTtsPcm = null
        _ttsGen.value = TtsGen.IDLE
        GlassLog.b("Playback") { "内存压力($level)：释放 TTS 缓存 ${pcm.size / 1024}KB" }
        return pcm.size.toLong()
    }
}
