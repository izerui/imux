package com.github.izerui.imux.peer

import com.github.izerui.imux.settings.PluginLanguage

/** 根据语言返回对应的默认提示词。 */
internal fun defaultPeerPromptForLanguage(language: PluginLanguage): String =
    if (language in setOf(PluginLanguage.SIMPLIFIED_CHINESE, PluginLanguage.TRADITIONAL_CHINESE)) {
        PeerCoordinator.DEFAULT_PROMPT_ZH
    } else {
        PeerCoordinator.DEFAULT_PROMPT_EN
    }
