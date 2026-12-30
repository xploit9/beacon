@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.hermes.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.BuildConfig
import dev.hermes.android.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val licenseDocuments = listOf(
    "hermes-LICENSE.txt", "conduit-LICENSE.txt", "androidsvg-LICENSE.txt",
    "androidsvg-NOTICE.txt", "jlatexmath-LICENSE.txt", "jlatexmath-COPYING.txt", "rich/MERMAID-LICENSE",
    "rich/JSOUP-LICENSE", "rich/KATEX-LICENSE", "rich/CORE-JS-LICENSE", "hermes-mobile-app-LICENSE.txt", "hermes-relay-LICENSE.txt",
    "PhoneDriver-LICENSE.txt", "xterm-LICENSE.txt", "xterm-addon-fit-LICENSE.txt",
)

/** A bundled work: its name, license id, and the notice exactly as the source states it. Notices are legal text, so they stay untranslated. */
internal data class LicensedWork(val name: String, val license: String, val notice: String)

/** Every bundled work, in the order the notices have always been shown. */
internal val openSourceWorks = listOf(
    LicensedWork("Beacon", "GPL-3.0-only", "Beacon Android · GPL-3.0-only. Complete corresponding source: https://github.com/xploit9/beacon."), // verbatim
    LicensedWork("Mermaid 11.17.2", "MIT", "Mermaid 11.17.2 · MIT. Source: https://github.com/mermaid-js/mermaid. Bundled offline diagram grammar and renderer."), // verbatim
    LicensedWork("KaTeX 0.18.2", "MIT", "KaTeX 0.18.2 · MIT. Source: https://github.com/KaTeX/KaTeX. Math in diagrams."), // verbatim
    LicensedWork("jsoup 1.23.2", "MIT", "jsoup 1.23.2 · MIT. Source: https://jsoup.org. Shows HTML."), // verbatim
    LicensedWork("core-js 3.50.0", "MIT", "core-js 3.50.0 · MIT. Source: https://github.com/zloirock/core-js. Diagram support."), // verbatim
    LicensedWork("hermes-mobile-app reference", "MIT", "Reference design: omarqaterge/hermes-mobile-app · MIT. Source: https://github.com/omarqaterge/hermes-mobile-app, revision 2d5c5881764c218c4393567f8698db670fb9ad7e. Profile selector, navigation and rich content ideas are implemented in native Compose."), // verbatim
    LicensedWork("Hermes Relay", "MIT", "Hermes Relay · MIT. Parts of chat, sign-in, voice, search and the sphere are adapted from it. See the source headers and the Hermes Relay MIT notice."), // verbatim
    LicensedWork("JLaTeXMath Android 0.2.0", "GPL-2.0-or-later", "Copyright 2017 Dimitry Ivanov and upstream contributors. GPL-2.0-or-later with the independent module linking exception. Full license texts are in the document list below.\nSource: https://github.com/noties/jlatexmath-android\nPinned commit: cc2a83dcf695028b5588f91a90734d94eb5bd02b"), // verbatim
    LicensedWork("AndroidSVG 1.4", "Apache-2.0", "AndroidSVG 1.4 · Apache-2.0. Copyright 2013 Paul LeBeau, Cave Rock Software Ltd. Source: https://github.com/BigBadaboom/androidsvg. Shows SVG images."), // verbatim
    LicensedWork("PhoneDriver", "Apache-2.0", "PhoneDriver by OminousIndustries · Apache-2.0. Beacon's Hermes plugin adapts its visual task runner.\nhttps://github.com/OminousIndustries/PhoneDriver/tree/a89b1044bb551693e458f5e2a8c19395291d75f8"),
    // 178: what the APK ships and the page did not list. CommonMark is BSD-2, which asks for its notice in binaries.
    LicensedWork("Hermes", "GPL-3.0-only", "Hermes · GPL-3.0-only. The agent and dashboard this app talks to. Its licence text ships with it (hermes-LICENSE.txt)."), // verbatim
    LicensedWork("Conduit", "MIT", "Conduit · MIT. Copyright (c) 2026 kaishi00. Its licence text ships with it (conduit-LICENSE.txt)."), // verbatim
    LicensedWork("Jetpack Compose", "Apache-2.0", "Jetpack Compose · Apache-2.0. Copyright The Android Open Source Project. Source: https://developer.android.com/jetpack/compose. Every screen in this app."), // verbatim
    LicensedWork("AndroidX", "Apache-2.0", "AndroidX (core, activity, lifecycle, profileinstaller, window, core-telecom, Room, DataStore, Browser) · Apache-2.0. Copyright The Android Open Source Project. Source: https://developer.android.com/jetpack/androidx."), // verbatim
    LicensedWork("Media3 1.11.1", "Apache-2.0", "Media3 1.11.1 · Apache-2.0. Copyright The Android Open Source Project. Source: https://developer.android.com/media/media3. Chat videos."),
    LicensedWork("Guava", "Apache-2.0", "Guava · Apache-2.0. Copyright The Guava Authors. Source: https://github.com/google/guava. Used by Media3."),
    LicensedWork("kotlinx-coroutines 1.10.2", "Apache-2.0", "kotlinx.coroutines 1.10.2 · Apache-2.0. Copyright JetBrains s.r.o. Source: https://github.com/Kotlin/kotlinx.coroutines."), // verbatim
    LicensedWork("OkHttp 4.12.0", "Apache-2.0", "OkHttp 4.12.0 · Apache-2.0. Copyright Square, Inc. Source: https://github.com/square/okhttp. Every request to Hermes."), // verbatim
    LicensedWork("Haze 1.6.10", "Apache-2.0", "Haze 1.6.10 · Apache-2.0. Copyright Chris Banes. Source: https://github.com/chrisbanes/haze. The glass headers."), // verbatim
    LicensedWork("CommonMark 0.25.1", "BSD-2-Clause", "CommonMark 0.25.1 · BSD-2-Clause. Copyright the CommonMark Java authors. Source: https://github.com/commonmark/commonmark-java. Renders Markdown."), // verbatim
    LicensedWork("Firebase Messaging", "Apache-2.0", "Firebase Messaging (BoM 34.4.0) · Apache-2.0. Copyright Google LLC. Source: https://firebase.google.com/docs/cloud-messaging/android/client. Alerts when Keep connected is off."), // verbatim
    LicensedWork("xterm.js 5.5.0", "MIT", "xterm.js 5.5.0 · MIT. Copyright (c) 2017-2019, The xterm.js authors. Source: https://github.com/xtermjs/xterm.js. Vendored terminal emulator."), // verbatim
    LicensedWork("xterm addon-fit 0.10.0", "MIT", "xterm addon-fit 0.10.0 · MIT. Copyright (c) 2019, The xterm.js authors. Source: https://github.com/xtermjs/xterm.js/tree/main/addons/addon-fit. Fits the terminal to the screen."), // verbatim
)

/** 393: the works under one licence, in the order the notices already had. */
internal data class LicenseGroup(val license: String, val works: List<LicensedWork>)

/** The works grouped by their licence id, in the order each licence first appears. */
internal fun licenseGroups(works: List<LicensedWork>): List<LicenseGroup> =
    works.groupBy { it.license }.entries.map { (license, group) -> LicenseGroup(license, group) }

@Composable fun LicenseScreen(vm: BeaconViewModel) {
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    var openWork by remember { mutableStateOf<LicensedWork?>(null) }
    var openDocument by remember { mutableStateOf<String?>(null) }
    // 393: one group open at a time; the rest stay folded, so About opens as a header and a short list.
    var openGroup by rememberSaveable { mutableStateOf("") }
    val plural = pluralTextLookup()
    SettingsList(testTag = "licenses-page") {
        item {
            // 393: a still dust mark, the version, and what this app is for; no turning core here, because nothing is working.
            SettingsStatusHero(null, "Beacon ${BuildConfig.VERSION_NAME}", line = uiText("For Hermes"), mark = { BeaconDustMarkIdle(24.dp) },
                secondary = SettingsAction(uiText("Source code"), { uri.openUri("https://github.com/xploit9/beacon") }, testTag = "license-source"),
                testTag = "license-hero")
        }
        item {
            SettingsSection(title = uiText("Open source"), testTag = "license-open-source") {
                licenseGroups(openSourceWorks).forEachIndexed { index, group ->
                    if (index > 0) SettingsDivider()
                    val open = openGroup == group.license
                    SettingsNavRow(group.license, { openGroup = if (open) "" else group.license },
                        minHeight = SettingsKit.RowMinHeight, value = plural("{n} works", group.works.size),
                        trailingIcon = if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, testTag = "license-group-${group.license}")
                    if (open) group.works.forEach { work ->
                        SettingsDivider()
                        SettingsNavRow(work.name, { openWork = work }, value = "", minHeight = SettingsKit.RowMinHeight, testTag = "license-work-${work.name}")
                    }
                }
            }
        }
        item {
            SettingsSection(title = uiText("License texts"), testTag = "license-texts") {
                licenseDocuments.forEachIndexed { index, document ->
                    if (index > 0) SettingsDivider()
                    SettingsNavRow(document, { openDocument = document }, icon = Icons.Rounded.Description, testTag = "license-document-$document")
                }
            }
        }
    }
    openWork?.let { work ->
        ModalBottomSheet(onDismissRequest = { openWork = null }) {
            DialogEscapeHandler(onDismiss = { openWork = null })
            LicenseNoticeSheet(work)
        }
    }
    openDocument?.let { document ->
        ModalBottomSheet(onDismissRequest = { openDocument = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            DialogEscapeHandler(onDismiss = { openDocument = null })
            LicenseTextSheet(vm, document)
        }
    }
}

@Composable private fun LicenseNoticeSheet(work: LicensedWork) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(work.name, style = MaterialTheme.typography.titleLarge)
        SelectionContainer { Text(work.notice, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable private fun LicenseTextSheet(vm: BeaconViewModel, document: String) {
    val unavailable = uiText("License text unavailable")
    val text by produceState("", document) { value = withContext(Dispatchers.IO) { try { vm.app.assets.open(if (document.startsWith("rich/")) document else "licenses/$document").bufferedReader().use { it.readText() } } catch (_: java.io.IOException) { unavailable } } }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(document, style = MaterialTheme.typography.titleMedium)
        SelectionContainer { Text(text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)) }
    }
}
