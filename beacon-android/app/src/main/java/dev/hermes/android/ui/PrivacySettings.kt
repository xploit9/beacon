package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.KeyboardHide
import androidx.compose.material.icons.rounded.NoPhotography
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel

/**
 * 270: Settings › Privacy. One row: how long Beacon may be away before it asks the phone's own unlock again. The dialer and a
 * live call are never behind it; every screen of the app, and a call's chats with them, are.
 *
 * 271: a second row, "Private screen", hands the task switcher a blank thumbnail, so the last chat is not on show to whoever looks
 * at the phone's Recents. It works whether or not the lock is on, and a lock choice other than "off" already covers it.
 */
@Composable
internal fun PrivacySettings(vm: BeaconViewModel) {
    // The choice lives in LockLeaveStore alone, because a cold start's cover is decided from it before the first frame.
    val lockAfter by vm.lockAfter.collectAsStateWithLifecycle()
    val privateScreen by vm.privateScreen.collectAsStateWithLifecycle()
    val blockScreenshots by vm.blockScreenshots.collectAsStateWithLifecycle()
    val incognitoKeyboard by vm.incognitoKeyboard.collectAsStateWithLifecycle()
    SettingsPage(uiText("Privacy"), onBack = { vm.backFromSettings() }, testTag = "settings-privacy") {
        item {
            SettingsSection(testTag = "settings-lock-beacon") {
                SettingsChoiceRow(uiText("Lock Beacon"), lockAfter, lockChoices, { vm.setLockAfter(it) },
                    icon = Icons.Rounded.Lock, optionLabels = lockChoices.associateWith(::lockChoiceLabel), style = ChoiceStyle.Menu,
                    anchorTestTag = "settings-lock-after", optionTestTags = lockChoices.associateWith { "settings-lock-after:$it" })
            }
        }
        item {
            SettingsSection(testTag = "settings-private-screen") {
                SettingsSwitchRow(uiText("Private screen"), privateScreen, { vm.setPrivateScreen(it) },
                    icon = Icons.Rounded.CropFree, summary = uiText("Hide your chats in the recent apps screen."), fullSummary = true,
                    testTag = "settings-private-screen-switch")
                SettingsDivider()
                SettingsSwitchRow(uiText("Block screenshots"), blockScreenshots, { vm.setBlockScreenshots(it) },
                    icon = Icons.Rounded.NoPhotography, summary = uiText("No screenshots, recordings or screen sharing."), fullSummary = true,
                    testTag = "settings-block-screenshots-switch")
                SettingsDivider()
                SettingsSwitchRow(uiText("Incognito keyboard"), incognitoKeyboard, { vm.setIncognitoKeyboard(it) },
                    icon = Icons.Rounded.KeyboardHide, summary = uiText("Don't learn what you type."),
                    testTag = "settings-incognito-keyboard-switch")
            }
        }
    }
}
