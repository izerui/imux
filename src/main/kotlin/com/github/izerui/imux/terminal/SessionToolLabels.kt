package com.github.izerui.imux.terminal

import com.github.izerui.imux.ImuxBundle
import com.github.izerui.imux.settings.PluginLanguage
import java.util.ResourceBundle

internal fun sessionToolLabel(fullName: String): Pair<String, String>? =
    SessionToolLabels(ImuxBundle.currentLanguage()).tool(fullName)

internal fun sessionServerLabel(name: String): String? =
    SessionToolLabels(ImuxBundle.currentLanguage()).server(name)

internal class SessionToolLabels(language: PluginLanguage) {
    // Never let the JVM default locale override the plugin's English base bundle.
    private val bundle = ResourceBundle.getBundle(
        "messages.SessionToolLabels",
        language.locale,
        javaClass.classLoader,
        ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES),
    )

    fun server(name: String): String? = lookup("server.$name")
    fun skill(name: String): String? = lookup("skill.$name")

    fun tool(fullName: String): Pair<String, String>? {
        val key = if (fullName.startsWith("mcp__")) fullName else fullName.lowercase()
        val text = lookup(key) ?: return null
        val separator = text.indexOf('|')
        if (separator <= 0 || separator == text.lastIndex) return null
        return text.substring(0, separator) to text.substring(separator + 1)
    }

    private fun lookup(key: String): String? = if (bundle.containsKey(key)) bundle.getString(key) else null
}
