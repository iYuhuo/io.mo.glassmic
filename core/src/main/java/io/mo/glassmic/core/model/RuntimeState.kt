package io.mo.glassmic.core.model

/**
 * 运行态——不持久化，仅在内存与跨进程查询。
 * 任何字段的变化都要经过 EffectiveSourceResolver。
 */
data class RuntimeState(
    val enabled: Boolean = false,
    val safeMode: Boolean = false,
    val currentSourceType: SourceType = SourceType.REAL_MIC,
    val currentGroupId: String? = null,
    val currentAudioId: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val paused: Boolean = false,
    val playbackPolicy: PlaybackPolicy = PlaybackPolicy.LOOP,
    val floatingWindowVisible: Boolean = false,
    val isStreaming: Boolean = false,
    val liveState: LivePipelineState = LivePipelineState.REAL_MIC,
    val livePackage: String = "",
    val liveError: String? = null,
    val lastError: String? = null,
    /**
     * yuhuo：每次用户点「解除麦克风占用」递增。Xposed 侧在 resolve 里读到更大值时，
     * 对本进程已跟踪的 AudioRecord / AAudio / OpenSL 录音会话执行 stop/release。
     */
    val forceReleaseToken: Long = 0L,
    /**
     * yuhuo：墙钟截止时间，此前作用域内 App 的 startRecording / MediaRecorder.start 会被拒绝。
     * 取 [io.mo.glassmic.core.Constants.MIC_RELEASE_BLOCK_INDEFINITE_UNTIL] 表示持续禁录直至用户手动恢复；
     * 取 0 表示未禁录。
     */
    val recordingBlockUntilMs: Long = 0L
)

/**
 * 配置快照——给 Xposed 进程做 scope 匹配用，必须是 Serializable 且字段稳定。
 */
data class ConfigSnapshot(
    val globalSwitch: Boolean,
    val scopeMode: ScopeMode,
    val whitelist: Set<String>,
    val blacklist: Set<String>,
    val onboardingCompleted: Boolean,
    val audioPolicyBackend: Boolean = false,
    val audioPolicyPackages: Set<String> = emptySet(),
    val audioPolicyAllApps: Boolean = false,
    val kernelSuBackend: Boolean = false
) {
    fun handlesInAppBackend(forAudioPolicy: Boolean): Boolean =
        !kernelSuBackend && audioPolicyBackend == forAudioPolicy
}
