package com.github.izerui.imux.settings.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.keymap.impl.ui.KeymapPanel
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.options.ex.Settings
import com.intellij.util.ui.UIUtil
import java.awt.Component

/**
 * 设置页里「自定义快捷键…」链接：跳到 Keymap 并选中 [actionId]。语音听写与新建会话共用。
 *
 * 在设置窗口里点的，就复用当前窗口切过去，保留尚未应用的修改；拿不到当前窗口时按配置类另开一个。
 */
internal fun openShortcutSettings(
    source: Component,
    actionId: String,
) {
    val context = DataManager.getInstance().getDataContext(source)
    val settings = Settings.KEY.getData(context)
    val keymap = settings?.find(KeymapPanel::class.java)
    if (settings != null && keymap != null) {
        // select 的回调不保证 UI 已初始化：先初始化页面并清掉筛选，再选中动作
        settings.select(keymap).doWhenDone {
            settings.getConfigurableWithInitializedUiComponent("preferences.keymap", true)
            clearKeymapFilters(keymap)
            keymap.selectAction(actionId)
        }
    } else {
        ShowSettingsUtil.getInstance().showSettingsDialog(CommonDataKeys.PROJECT.getData(context), KeymapPanel::class.java) {
            it.selectAction(actionId)
        }
    }
}

/**
 * 当前键位方案里 [actionId] 的全部快捷键，写成人看的文字（「双击 ⌘」这类手势也算）；一个都没有时返回 null。
 *
 * 不用 `KeymapUtil.getShortcutTextOrNull(actionId)`：它只取普通按键，会把新建会话的双击手势漏掉。
 */
internal fun activeShortcutText(actionId: String): String? =
    KeymapUtil.getActiveKeymapShortcuts(actionId).shortcuts
        .takeIf { it.isNotEmpty() }
        ?.let(KeymapUtil::getShortcutsText)
        ?.takeIf { it.isNotBlank() }

private fun clearKeymapFilters(keymap: KeymapPanel) {
    // showOption 只清文字与按键筛选。262 的 KeymapEdit 工具栏以警告图标表示系统
    // 冲突筛选；复用它的原生 ToggleAction，不依赖内部文案类或私有字段。
    // 每次跳转现查，不保存组件或监听器；动作组包含当前隐藏的冲突筛选按钮。
    val context = DataManager.getInstance().getDataContext(keymap)
    UIUtil.uiTraverser(keymap)
        .filter(ActionToolbar::class.java)
        .filter { it.place == "KeymapEdit" }
        .mapNotNull { it.actionGroup as? DefaultActionGroup }
        .flatMap { it.childActionsOrStubs.asIterable() }
        .filterIsInstance<ToggleAction>()
        .filter { it.templatePresentation.icon == AllIcons.General.ShowWarning }
        .forEach { action ->
            val event = AnActionEvent.createEvent(action, context, null, ActionPlaces.UNKNOWN, ActionUiKind.NONE, null)
            if (action.isSelected(event)) action.setSelected(event, false)
        }
    keymap.showOption("")
}
