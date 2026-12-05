package com.github.izerui.imux.settings.ui

import com.github.izerui.imux.SourceCode
import org.junit.Test

class DesignBriefSettingsSourceTest {
    private val code = SourceCode("src/main/kotlin/com/github/izerui/imux/settings/ui/ImuxIdeaMcpConfigurable.kt")

    @Test
    fun `提醒开关绑定设置并随工具开关置灰`() {
        code.assertSameCode(
            "设计交底提醒应紧跟工具开关，绑定持久设置，并在工具关闭时置灰",
            """
            {
            row {
                codeToolsToggle =
                    checkBox(ImuxBundle.message("settings.code.tools.inject"))
                        .bindSelected(settings.state::injectCodeTools)
                        .comment(ImuxBundle.message("settings.code.tools.inject.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
            }
            row {
                checkBox(ImuxBundle.message("settings.design.brief.nudge.enable"))
                    .bindSelected(settings.state::designBriefNudgeEnabled)
                    .comment(ImuxBundle.message("settings.design.brief.nudge.comment"), maxLineLength = MAX_LINE_LENGTH_WORD_WRAP)
            }.enabledIf(codeToolsToggle.selected)
            }
            """.trimIndent(),
            code.bodyAfter("group(ImuxBundle.message(\"settings.code.tools.group\"))", '{'),
        )
    }
}
