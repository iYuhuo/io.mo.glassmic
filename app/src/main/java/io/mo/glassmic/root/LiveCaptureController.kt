package io.mo.glassmic.root

import android.content.Context
import android.content.pm.ApplicationInfo
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.view.KeyEvent
import dagger.hilt.android.qualifiers.ApplicationContext
import io.mo.glassmic.audio.LiveCaptureSource
import io.mo.glassmic.log.GlassLog
import io.mo.glassmic.core.model.LivePipelineState
import io.mo.glassmic.data.runtime.RuntimeStateHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

enum class LivePhase { REAL_MIC, STARTING, READY, STREAMING, ERROR }

/** 应用显示名；取不到时退回包名。 */
fun Context.appLabelOf(packageName: String): String {
    if (packageName.isBlank()) return "—"
    return runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    }.getOrDefault(packageName)
}

data class LiveStatus(
    val phase: LivePhase = LivePhase.REAL_MIC,
    val packageName: String = "",
    val detail: String = ""
)

/**
 * 实时 App 音频（issue #42）的 root 抓取会话。
 *
 * [open] 启动 [PlaybackCaptureMain]（root app_process），把它写进私有 FIFO 的 PCM 推给返回的
 * [LiveCaptureSource]；音源被 Publisher 换掉时 [LiveCaptureSource.release] 回调到这里结束会话。
 * 同一时间只保留一个会话。
 */
@Singleton
class LiveCaptureController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val runtime: RuntimeStateHolder
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val mutableStatus = MutableStateFlow(LiveStatus())
    val status: StateFlow<LiveStatus> = mutableStatus.asStateFlow()

    private fun publishUnified(state: LivePipelineState, packageName: String = "", detail: String = "") {
        runtime.setLiveState(state, packageName, detail.takeIf { it.isNotBlank() })
        mutableStatus.value = LiveStatus(
            when (state) {
                LivePipelineState.REAL_MIC -> LivePhase.REAL_MIC
                LivePipelineState.STARTING -> LivePhase.STARTING
                LivePipelineState.READY -> LivePhase.READY
                LivePipelineState.STREAMING -> LivePhase.STREAMING
                LivePipelineState.ERROR -> LivePhase.ERROR
            }, packageName, detail
        )
    }

    // 用户选好的音源 App。音频库页和悬浮窗共用，悬浮窗「开始实时」直接用它。
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutableSelected = MutableStateFlow(prefs.getString(KEY_PACKAGE, "").orEmpty())
    val selectedPackage: StateFlow<String> = mutableSelected.asStateFlow()

    /**
     * 是否接管原 App 的播放：true 时注册的 AudioPolicy 只带 LOOP_BACK、不带 ROUTE_FLAG_RENDER，
     * 原 App 不再外放到扬声器，声音只进入虚拟麦克风（想听到就打开耳返监听）；
     * false 保持上游行为，原 App 照常出声。切换只影响下一次 [open]。
     */
    private val mutableMuteOriginal = MutableStateFlow(prefs.getBoolean(KEY_MUTE_ORIGINAL, true))
    val muteOriginal: StateFlow<Boolean> = mutableMuteOriginal.asStateFlow()

    fun selectPackage(packageName: String) {
        mutableSelected.value = packageName
        prefs.edit().putString(KEY_PACKAGE, packageName).apply()
    }

    fun setMuteOriginal(enabled: Boolean) {
        mutableMuteOriginal.value = enabled
        prefs.edit().putBoolean(KEY_MUTE_ORIGINAL, enabled).apply()
    }

    @Volatile private var session: Session? = null // 写入仅在持有 mutex 时；读取允许无锁（见 hasLiveSession）

    private class Session(
        val process: Process,
        val fifo: File?,
        val fd: FileDescriptor?,
        val source: LiveCaptureSource
    ) {
        val ready = CompletableDeferred<Unit>()
        var reader: Job? = null
        var heartbeat: Job? = null
        var pump: Thread? = null
        @Volatile var closed = false
        @Volatile var error: String? = null
    }

    /** 当前会话的抓取统计，供诊断使用。 */
    fun stats(): String? {
        val src = session?.source ?: return null
        return "pkg=${src.packageName} pushed=${src.pushedBytes.get()} dropped=${src.droppedBytes.get()} " +
            "underruns=${src.underruns.get()} buffered=${src.bufferedMs}ms"
    }

    /** 开始抓取 [packageName] 的播放声音；失败抛异常并把状态置为 ERROR。 */
    suspend fun open(packageName: String, render: Boolean = true, moduleSession: Long? = null): LiveCaptureSource = mutex.withLock {
        closeLocked()
        publishUnified(LivePipelineState.STARTING, packageName)
        try {
            val app = context.packageManager.getApplicationInfo(packageName, 0)
            require(app.uid % 100000 >= 10000 && app.uid != android.os.Process.myUid()) {
                "不支持抓取系统进程或 GlassMic 自身"
            }
            if (app.flags and ApplicationInfo.FLAG_INSTALLED == 0) throw IOException("应用未安装")
            val opened = start(app.uid, render, packageName, moduleSession)
            session = opened
            withTimeout(START_TIMEOUT_MS) { opened.ready.await() }
            if (moduleSession == null) startPump(opened)
            publishUnified(LivePipelineState.READY, packageName)
            GlassLog.b("LiveCapture") { "已开始抓取 $packageName uid=${app.uid} render=$render" }
            opened.source
        } catch (error: Throwable) {
            closeLocked()
            val message = when (error) {
                is TimeoutCancellationException -> "root 抓取进程启动超时"
                else -> error.message ?: error.javaClass.simpleName
            }
            publish(LivePhase.ERROR, packageName, message)
            GlassLog.b("LiveCapture") { "启动失败 $packageName: $message" }
            throw IOException(message, error)
        }
    }

    /** 主动结束（例如用户点停止）。音源被替换时也会经 release 回调走到这里。 */
    suspend fun close() = mutex.withLock {
        closeLocked()
        publishUnified(LivePipelineState.REAL_MIC)
    }

    /**
     * 是否还留着一个可复用的抓取会话。
     *
     * 暂停时如果无法确认原播放器已经停下，就不会注销 AudioPolicy（否则原声会立刻外放），
     * 会话留在这里；"继续"可以直接复用它，避免重开 root 进程。
     */
    fun hasLiveSession(): Boolean {
        val current = session ?: return false
        return !current.closed && current.process.isAlive
    }

    /** 当前会话抓取时原 App 是否仍在外放；没有会话时返回 null。 */
    fun currentRenderedToSpeaker(): Boolean? = session?.source?.renderedToSpeaker

    /**
     * 让正在播放的 App 跟着暂停 / 继续。
     *
     * 只操控 [packageName] 自己的活跃媒体会话。拿不到会话列表（没有 MEDIA_CONTENT_CONTROL、
     * 也没被授予通知使用权）时回落到 root `cmd media_session` / 媒体键；但**目标 App 明确
     * 没有会话**时不再发全局媒体命令，避免误伤用户其它播放器。
     *
     * 以前"找不到目标会话就作用于全部活跃会话"会把用户别的播放器一起暂停/恢复，这里不再那样做。
     *
     * @return 是否至少成功发出了一条命令
     */
    suspend fun pausePlayback(packageName: String): Boolean = controlPlayback(pause = true, packageName)

    /** 见 [pausePlayback]。 */
    suspend fun resumePlayback(packageName: String): Boolean = controlPlayback(pause = false, packageName)

    /**
     * 等目标 App 的媒体会话离开 PLAYING。
     *
     * AudioPolicy 一旦注销，原 App 的播放会立刻恢复外放，所以暂停时不能只发一条 pause()
     * 就马上关会话——播放器处理命令、停掉缓冲往往需要几百毫秒，这正是"暂停后漏约一秒"的来源。
     *
     * 拿不到通知使用权、或目标 App 没有可见会话时返回 false（无法确认），调用方应保留策略。
     */
    suspend fun awaitPlaybackStopped(packageName: String, timeoutMs: Long = 1_500L): Boolean =
        withContext(Dispatchers.IO) {
            if (!MediaControlAccess.isGranted(context)) return@withContext false
            val target = packageName.takeIf { it.isNotBlank() } ?: return@withContext false
            val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() <= deadline) {
                val controllers = runCatching {
                    manager.getActiveSessions(MediaControlAccess.component(context))
                        .filter { it.packageName == target }
                }.getOrNull() ?: return@withContext false
                // 没有可见会话就无从确认；不能当成"已停止"，否则会提前注销策略导致外放
                if (controllers.isEmpty()) return@withContext false
                if (controllers.none { it.playbackState?.state == PlaybackState.STATE_PLAYING }) {
                    return@withContext true
                }
                delay(50)
            }
            false
        }

    private suspend fun controlPlayback(pause: Boolean, packageName: String): Boolean =
        withContext(Dispatchers.IO) {
            when (controlViaMediaSession(pause, packageName)) {
                true -> true
                null -> {
                    // 读不到会话列表（没有通知使用权）：只能让 root 把命令发给当前媒体键持有者
                    val command = if (pause) "pause" else "play"
                    val keyCode = if (pause) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY
                    GlassLog.b("LiveCapture") { "MediaSession 不可用，回落到 root 命令 $command" }
                    sendTransport(command, keyCode)
                }
                // 能读到会话列表、但目标 App 没有可操作的会话：不再发全局媒体键，
                // 否则命令会落到别的媒体键持有者身上，误暂停/误播放用户的其它 App。
                false -> {
                    GlassLog.b("LiveCapture") {
                        "目标 App 没有可操作的媒体会话，跳过 ${if (pause) "pause" else "play"}"
                    }
                    false
                }
            }
        }

    /**
     * 等抓到的 PCM 连续安静 [silenceMs] 毫秒：播放器的 PlaybackState 可能先变成暂停，
     * 但输出缓冲/淡出还在继续出声。只有确认安静了才能注销 AudioPolicy，否则会漏出尾音。
     *
     * 返回 false 表示超时或没有会话；调用方应保留策略，宁可暂不释放也不能外放。
     */
    suspend fun awaitCapturedSilence(silenceMs: Long = 250L, timeoutMs: Long = 1_500L): Boolean {
        val source = session?.source ?: return false
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() <= deadline) {
            if (SystemClock.elapsedRealtime() - source.lastLoudAtMs >= silenceMs) return true
            delay(40)
        }
        return false
    }

    /** 只操控 [packageName] 自己的活跃 MediaController；返回 null 表示读不到会话列表。 */
    private fun controlViaMediaSession(pause: Boolean, packageName: String): Boolean? = runCatching {
        // 没有通知使用权时 getActiveSessions 会抛 SecurityException，传 null 又需要
        // MEDIA_CONTENT_CONTROL（普通 App 没有）；这种情况只能交给 root 兜底。
        if (!MediaControlAccess.isGranted(context)) return@runCatching null
        val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val target = packageName.takeIf { it.isNotBlank() }
            ?: status.value.packageName.takeIf { it.isNotBlank() }
            ?: selectedPackage.value
        // 只认目标 App 的会话：命中的是别的 App 会莫名其妙暂停/恢复用户的其它播放器
        val candidates = manager.getActiveSessions(MediaControlAccess.component(context))
            .filter { it.packageName == target }
        var sent = 0
        for (controller in candidates) {
            val state = controller.playbackState?.state
            val controls = controller.transportControls
            if (pause) {
                if (state == PlaybackState.STATE_PLAYING) {
                    controls.pause()
                    sent++
                }
            } else if (state != PlaybackState.STATE_PLAYING && state != PlaybackState.STATE_NONE) {
                controls.play()
                sent++
            }
        }
        GlassLog.b("LiveCapture") {
            "MediaSession ${if (pause) "pause" else "play"}：$target 命中 $sent/${candidates.size} 个会话"
        }
        sent > 0
    }.onFailure { GlassLog.b("LiveCapture") { "MediaSession 控制失败: ${it.message}" } }
        .getOrNull()

    private suspend fun sendTransport(command: String, keyCode: Int): Boolean = withContext(Dispatchers.IO) {
        val detail = runSu("/system/bin/cmd media_session dispatch $command")
        val lower = detail?.lowercase().orEmpty()
        val handled = detail != null && listOf("error", "exception", "unknown", "usage", "no session")
            .none { lower.contains(it) }
        if (handled) return@withContext true
        GlassLog.b("LiveCapture") { "media_session dispatch $command 未生效（${detail ?: "无输出"}），改用媒体键" }
        runSu("/system/bin/input keyevent $keyCode") != null
    }

    /** 以 root 执行一条 shell 命令，返回合并输出；超时或起不来返回 null。 */
    private fun runSu(command: String): String? = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        if (!process.waitFor(4, TimeUnit.SECONDS)) {
            process.destroy()
            return null
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        output.ifBlank { if (process.exitValue() == 0) "ok" else null }
    }.getOrNull()

    private fun onSourceReleased(source: LiveCaptureSource) {
        scope.launch {
            mutex.withLock {
                if (session?.source === source) {
                    closeLocked()
                    publishUnified(LivePipelineState.REAL_MIC)
                }
            }
        }
    }

    private fun start(uid: Int, render: Boolean, packageName: String, moduleSession: Long?): Session {
        val dir = File(context.filesDir, "live-capture").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // 上次异常退出残留的 FIFO
        val fifo = if (moduleSession == null) File(dir, "pcm-${UUID.randomUUID()}") else null
        fifo?.let { Os.mkfifo(it.absolutePath, 0x180 /* 0600 */) }
        // 先以非阻塞方式打开读端：root 端随后以阻塞方式打开写端时不会卡住
        val fd = try {
            fifo?.let { Os.open(it.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0) }
        } catch (error: ErrnoException) {
            fifo?.delete(); throw error
        }
        val destination = if (moduleSession != null) {
            KsuLiveProtocol.request(packageName, moduleSession) // validate before building shell text
            "--ksu ${quote(packageName)} $moduleSession"
        } else quote(checkNotNull(fifo).absolutePath)
        val command = "CLASSPATH=${quote(context.applicationInfo.sourceDir)} exec /system/bin/app_process " +
            "/system/bin io.mo.glassmic.root.PlaybackCaptureMain $uid ${if (render) 1 else 0} $destination"
        val process = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (error: Exception) {
            fd?.let { runCatching { Os.close(it) } }
            fifo?.delete()
            throw error
        }
        val current = Session(process, fifo, fd, LiveCaptureSource(packageName, render, ::onSourceReleased))
        current.heartbeat = scope.launch {
            try {
                while (isActive && process.isAlive) {
                    process.outputStream.write("PING\n".toByteArray())
                    process.outputStream.flush()
                    delay(1000)
                }
            } catch (error: IOException) { current.error = error.message }
        }
        current.reader = scope.launch {
            val line = ByteArrayOutputStream()
            val bytes = ByteArray(1024)
            try {
                val input = process.inputStream
                while (isActive && (process.isAlive || input.available() > 0)) {
                    val count = input.available().coerceAtMost(bytes.size)
                    if (count == 0) { delay(25); continue }
                    val n = input.read(bytes, 0, count)
                    if (n < 0) break
                    for (i in 0 until n) {
                        if (bytes[i] == 10.toByte()) {
                            val text = line.toString("UTF-8").trim()
                            line.reset()
                            when {
                                text == "READY" -> current.ready.complete(Unit)
                                text.startsWith("ERROR ") -> {
                                    current.error = text.removePrefix("ERROR ").take(500)
                                    current.ready.completeExceptionally(IOException(current.error))
                                }
                                text.isNotEmpty() -> GlassLog.b("LiveCapture") { "helper: ${text.take(200)}" }
                            }
                        } else if (line.size() < 2048) line.write(bytes[i].toInt())
                    }
                }
                if (!current.ready.isCompleted) current.ready.completeExceptionally(
                    IOException("root 抓取进程已退出（未授权 root？）"))
            } catch (error: IOException) {
                current.error = error.message
                current.ready.completeExceptionally(error)
            }
            // 进程在运行中途退出：反映到状态上，音源继续输出静音
            if (!current.closed) {
                publishUnified(LivePipelineState.ERROR, current.source.packageName, current.error ?: "root 抓取进程已退出")
            }
        }
        return current
    }

    /** 专用线程：poll FIFO，把 PCM 推进环形缓冲。 */
    private fun startPump(current: Session) {
        val captureFd = checkNotNull(current.fd)
        current.pump = Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val buf = ByteArray(4096)
            val pfd = StructPollfd().apply { fd = captureFd; events = OsConstants.POLLIN.toShort() }
            var carry = -1 // 奇数字节时暂存，保证推进去的始终是完整 16 位样本
            while (!current.closed) {
                try {
                    if (Os.poll(arrayOf(pfd), 200) <= 0) continue
                    val n = Os.read(captureFd, buf, 1, buf.size - 1)
                    if (n == 0) { Thread.sleep(20); continue } // 写端尚未打开或已关闭
                    var start = 1
                    var len = n
                    if (carry >= 0) { buf[0] = carry.toByte(); start = 0; len++ ; carry = -1 }
                    if (len % 2 != 0) { carry = buf[start + len - 1].toInt() and 0xFF; len-- }
                    if (len > 0) {
                        if (start == 1) System.arraycopy(buf, 1, buf, 0, len)
                        current.source.push(buf, len)
                    }
                } catch (error: ErrnoException) {
                    if (error.errno == OsConstants.EAGAIN || error.errno == OsConstants.EINTR) continue
                    current.error = error.message
                    break
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "glassmic-live-pump").apply { isDaemon = true; start() }
    }

    private suspend fun closeLocked() = withContext(NonCancellable) {
        val current = session ?: return@withContext
        session = null
        current.closed = true
        current.heartbeat?.cancelAndJoin()
        // 关闭 owner 通道 → root 进程退出并注销 AudioPolicy
        runCatching { current.process.outputStream.close() }
        current.pump?.join(500)
        current.fd?.let { runCatching { Os.close(it) } }
        withContext(Dispatchers.IO) {
            if (!current.process.waitFor(2, TimeUnit.SECONDS)) current.process.destroyForcibly()
        }
        current.reader?.cancelAndJoin()
        runCatching { current.process.inputStream.close() }
        current.fifo?.delete()
        GlassLog.b("LiveCapture") { "已结束抓取 ${current.source.packageName}" }
    }

    private fun publish(phase: LivePhase, packageName: String = "", detail: String = "") {
        mutableStatus.value = LiveStatus(phase, packageName, detail)
    }

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        const val START_TIMEOUT_MS = 30_000L
        // 沿用旧版音频库页的存储位置，升级后选择不丢
        const val PREFS_NAME = "live_capture"
        const val KEY_PACKAGE = "package"
        const val KEY_MUTE_ORIGINAL = "mute_original"
    }
}
