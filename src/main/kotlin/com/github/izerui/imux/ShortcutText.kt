package com.github.izerui.imux

import com.intellij.openapi.actionSystem.KeyboardGestureAction
import com.intellij.openapi.actionSystem.KeyboardModifierGestureShortcut
import com.intellij.openapi.actionSystem.Shortcut
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.util.SystemInfo
import java.awt.event.KeyEvent

/** 全局「新建 AI 会话」动作的 id，与 plugin.xml 一致。 */
internal const val NEW_AGENT_SESSION_ACTION_ID = "imux.NewAgentSession"

/**
 * 当前键位方案里 [actionId] 的全部快捷键，写成人一看就懂的文字；一个都没有时返回 null。
 * 跟着键位方案走：macOS 默认是「双击 ⌘」，Windows 是「双击 Ctrl」，Linux 是「双击 Alt」，用户改过就显示改后的。
 * 设置页和工具窗口「+」菜单共用，所以放在根包。
 */
internal fun activeShortcutText(actionId: String): String? =
    KeymapUtil.getActiveKeymapShortcuts(actionId).shortcuts
        .mapNotNull { shortcutText(it, SystemInfo.isMac) }
        .distinct()
        .takeIf { it.isNotEmpty() }
        ?.joinToString(" / ")

/**
 * 一个快捷键的显示文字。双击 / 按住修饰键这类手势写成「双击 ⌘」「按住 Ctrl」：
 * 平台自带的写法只给键名、不说是双击，用户看不出要怎么按。普通快捷键照平台的写法（⌘N、Ctrl+N）。
 */
internal fun shortcutText(shortcut: Shortcut, mac: Boolean): String? {
    if (shortcut is KeyboardModifierGestureShortcut) {
        val key = modifierKeyName(shortcut.stroke.keyCode, mac) ?: return KeymapUtil.getShortcutText(shortcut).takeIf { it.isNotBlank() }
        val pattern = if (shortcut.type == KeyboardGestureAction.ModifierType.dblClick) "shortcut.double.press" else "shortcut.hold"
        return ImuxBundle.message(pattern, key)
    }
    return KeymapUtil.getShortcutText(shortcut).takeIf { it.isNotBlank() }
}

/** 修饰键的叫法：macOS 用键帽上的符号（⌘、⌥、⌃、⇧），Windows / Linux 用键帽上的字（Ctrl、Alt、Shift）。 */
internal fun modifierKeyName(keyCode: Int, mac: Boolean): String? =
    when (keyCode) {
        KeyEvent.VK_META -> if (mac) "⌘" else "Win"
        KeyEvent.VK_CONTROL -> if (mac) "⌃" else "Ctrl"
        KeyEvent.VK_ALT -> if (mac) "⌥" else "Alt"
        KeyEvent.VK_SHIFT -> if (mac) "⇧" else "Shift"
        else -> null
    }
