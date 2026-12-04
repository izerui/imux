package com.github.izerui.imux.voice

internal enum class ContinuousDictationMenuResult {
    ENABLED, DISABLED, FEATURE_DISABLED, NO_SESSION, STOPPING,
}

/** 菜单决策与平台事件分开；startRecording 必须只启不停，避免异步启动中的状态变化变成停止。 */
internal fun <T : Any> changeContinuousDictationFromMenu(
    settings: VoiceSettings,
    target: () -> T?,
    state: () -> VoiceState,
    startRecording: (T) -> Unit,
): ContinuousDictationMenuResult {
    if (!settings.state.stopAfterSend) {
        settings.update { it.copy(stopAfterSend = true) }
        return ContinuousDictationMenuResult.DISABLED
    }
    if (!settings.state.enabled) return ContinuousDictationMenuResult.FEATURE_DISABLED
    val session = target() ?: return ContinuousDictationMenuResult.NO_SESSION
    if (state() == VoiceState.STOPPING) return ContinuousDictationMenuResult.STOPPING
    settings.update { it.copy(stopAfterSend = false) }
    startRecording(session)
    return ContinuousDictationMenuResult.ENABLED
}
