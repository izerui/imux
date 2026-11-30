package com.github.izerui.imux.voice

/** 用户离开正在听写的会话的方式。 */
enum class VoiceLeaveReason {
    /** 在 IDE 里切到了别的标签，或关掉了这个会话、关掉了工程。 */
    TAB_SWITCHED,

    /** 切到了别的软件，IDE 整个失去焦点。 */
    IDE_DEACTIVATED,
}

/**
 * 离开会话时要不要自动停止录音。离开就停，防止切出去干别的事忘了关，把无关的话发出去。
 *
 * 启动中切 IDE 外不算离开：首次使用时 macOS 会弹系统的麦克风授权框，IDE 失焦是正常的；
 * 真开始录音后再切出去才停。启动中在 IDE 里切走标签则直接取消。
 */
internal fun shouldStopOnLeave(
    state: VoiceState,
    reason: VoiceLeaveReason,
): Boolean =
    when (reason) {
        VoiceLeaveReason.TAB_SWITCHED -> state == VoiceState.STARTING || state == VoiceState.RECORDING
        VoiceLeaveReason.IDE_DEACTIVATED -> state == VoiceState.RECORDING
    }

/**
 * 放进输入框时要不要同时回车。离开会话后不再回车：这时攒下的、以及停止后引擎吐出的最后几句，
 * 只放进输入框等用户回来确认，不替用户发出去。
 */
internal fun shouldPressEnter(
    autoSubmit: Boolean,
    leftTarget: Boolean,
): Boolean = autoSubmit && !leftTarget
