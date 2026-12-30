package dev.hermes.android.ui

import android.view.KeyEvent

internal enum class KeyboardShortcut { NewChat, FindChat, Call, PreviousChat, NextChat, Dismiss }

internal enum class DismissTarget { ModelSheet, Search }

internal data class SystemKeyboardShortcut(val label: String, val keyCode: Int, val modifiers: Int)

internal fun keyboardShortcut(
    keyCode: Int,
    action: Int,
    ctrl: Boolean,
    shift: Boolean,
    alt: Boolean,
    meta: Boolean,
    repeat: Int,
): KeyboardShortcut? {
    if (action != KeyEvent.ACTION_DOWN || repeat != 0) return null
    if (ctrl && shift && !alt && !meta) {
        return when (keyCode) {
            KeyEvent.KEYCODE_C -> KeyboardShortcut.Call
            else -> null
        }
    }
    if (ctrl && !shift && !alt && !meta) {
        return when (keyCode) {
            KeyEvent.KEYCODE_N -> KeyboardShortcut.NewChat
            KeyEvent.KEYCODE_K -> KeyboardShortcut.FindChat
            // 59: the chats either side of the open one; plain Escape stays Dismiss.
            KeyEvent.KEYCODE_LEFT_BRACKET -> KeyboardShortcut.PreviousChat
            KeyEvent.KEYCODE_RIGHT_BRACKET -> KeyboardShortcut.NextChat
            else -> null
        }
    }
    if (!ctrl && !shift && !alt && !meta && keyCode == KeyEvent.KEYCODE_ESCAPE) return KeyboardShortcut.Dismiss
    return null
}

internal fun keyboardShortcut(event: KeyEvent): KeyboardShortcut? =
    keyboardShortcut(event.keyCode, event.action, event.isCtrlPressed, event.isShiftPressed, event.isAltPressed, event.isMetaPressed, event.repeatCount)

internal fun systemKeyboardShortcuts(lookup: (String) -> String): List<SystemKeyboardShortcut> = listOf(
    SystemKeyboardShortcut(lookup("New chat"), KeyEvent.KEYCODE_N, KeyEvent.META_CTRL_ON),
    SystemKeyboardShortcut(lookup("Find in chat"), KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON),
    SystemKeyboardShortcut(lookup("Call"), KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON),
    SystemKeyboardShortcut(lookup("Previous chat"), KeyEvent.KEYCODE_LEFT_BRACKET, KeyEvent.META_CTRL_ON),
    SystemKeyboardShortcut(lookup("Next chat"), KeyEvent.KEYCODE_RIGHT_BRACKET, KeyEvent.META_CTRL_ON),
)

/**
 * 59: the chat Ctrl+[ or Ctrl+] opens — the one [step] places from the open chat in the list the drawer shows, wrapping at either
 * end. A list with no open chat starts at its first row.
 */
internal fun chatSwitchTarget(keys: List<String>, openKey: String, step: Int): String? {
    if (keys.isEmpty() || step == 0) return null
    val at = keys.indexOf(openKey)
    if (at < 0) return keys.first()
    return keys[(at + step).mod(keys.size)]
}

/** Ctrl+Shift+C asks for a call on the call button's own terms, so the shortcut never starts one the button would refuse. */
internal fun callShortcutReady(canonical: Boolean, callAvailable: Boolean, callActive: Boolean, readOnly: Boolean, streaming: Boolean, offered: Boolean, heldBySend: Boolean = false): Boolean =
    canonical && callAvailable && !callActive && !readOnly && !streaming && offered && !heldBySend

internal fun composerPickerShortcut(onDismiss: () -> Unit): (KeyEvent) -> Boolean = { event ->
    composerPickerShortcutFor(keyboardShortcut(event), onDismiss)
}

internal fun composerPickerShortcutFor(shortcut: KeyboardShortcut?, onDismiss: () -> Unit): Boolean {
    if (shortcut == KeyboardShortcut.Dismiss) {
        onDismiss()
        return true
    }
    return false
}

internal fun topmostDismissTarget(
    catalogOpen: Boolean = false,
    searchOpen: Boolean = false,
): DismissTarget? = when {
    catalogOpen -> DismissTarget.ModelSheet
    searchOpen -> DismissTarget.Search
    else -> null
}
