package com.github.izerui.imux.voice

import com.github.izerui.imux.ImuxBundle
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 把听写服务和「文字去哪」接起来：
 * 动作只负责切换，识别出的稳定句在这里投递到活动终端或剪贴板；错误以通知告知。
 *
 * 本轮是「终端听写」还是「剪贴板听写」由触发动作决定，本轮结束自动复位。
 */
@Service(Service.Level.APP)
class VoiceDictationController(private val scope: CoroutineScope) {
    private val service = VoiceDictationService.getInstance()
    private val settings = VoiceSettings.getInstance()
    private val sink = VoiceTerminalSink()

    @Volatile
    private var clipboardRound = false

    private val bridge =
        object : VoiceEventSink {
            override fun onState(state: VoiceState) {
                if (state == VoiceState.IDLE || state == VoiceState.ERROR || state == VoiceState.UNAVAILABLE) {
                    clipboardRound = false
                }
            }

            override fun onTemp(text: String) = Unit

            override fun onVolume(value: Double) = Unit

            override fun onFinal(text: String) {
                val asClipboard = clipboardRound
                val autoSubmit = settings.state.autoSubmit
                ApplicationManager.getApplication().invokeLater {
                    sink.deliver(text, autoSubmit = autoSubmit, clipboardMode = asClipboard)
                }
            }

            override fun onError(message: String) {
                ApplicationManager.getApplication().invokeLater {
                    NotificationGroupManager
                        .getInstance()
                        .getNotificationGroup("imux.voice")
                        .createNotification(
                            ImuxBundle.message("voice.notification.title"),
                            message,
                            NotificationType.WARNING,
                        ).notify(null)
                }
            }
        }

    init {
        service.addSink(bridge)
    }

    fun toggle(clipboardMode: Boolean) {
        if (!settings.state.enabled) return
        clipboardRound = clipboardMode
        scope.launch {
            val result = service.toggle()
            if (result is VoiceToggleResult.Unavailable) {
                withContext(Dispatchers.Main) {
                    NotificationGroupManager
                        .getInstance()
                        .getNotificationGroup("imux.voice")
                        .createNotification(
                            ImuxBundle.message("voice.notification.title"),
                            result.reason,
                            NotificationType.WARNING,
                        ).notify(null)
                }
            }
        }
    }

    fun cancel() = service.cancel()

    val state: VoiceState get() = service.state

    companion object {
        fun getInstance(): VoiceDictationController =
            ApplicationManager.getApplication().getService(VoiceDictationController::class.java)
    }
}
