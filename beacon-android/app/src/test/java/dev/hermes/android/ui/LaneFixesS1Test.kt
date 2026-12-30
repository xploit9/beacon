package dev.hermes.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.core.graphics.ColorUtils
import dev.hermes.android.chatBackLeaves
import dev.hermes.android.core.json
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BotModeBot
import dev.hermes.android.data.DEVICE_REMOVED_ERROR
import dev.hermes.android.data.SIGN_IN_AGAIN_ERROR
import dev.hermes.android.data.SIGN_IN_EXPIRED_ERROR
import dev.hermes.android.data.apiFailureText
import dev.hermes.android.data.appErrorText
import dev.hermes.android.data.memoryEntries
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.data.nativeErrorCodeText
import dev.hermes.android.data.nativeErrorMessage
import dev.hermes.android.data.offersRefresh
import dev.hermes.android.data.needsSignIn
import dev.hermes.android.tasks.ScheduleFormat
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/** The 13 Dec lane fixes whose bug lives in a pure or presentational seam. */
class LaneFixesS1Test {
    private fun mainFile(relative: String): String {
        var dir = File(System.getProperty("user.dir"))
        repeat(5) {
            val file = File(dir, "src/main/$relative")
            if (file.isFile) return file.readText(Charsets.UTF_8)
            dir = dir.parentFile ?: error("no project root above ${System.getProperty("user.dir")}")
        }
        error("missing source $relative from ${System.getProperty("user.dir")}")
    }

    private fun source(relative: String) = mainFile("java/dev/hermes/android/$relative")
    private fun catalog(language: String) = JSONObject(mainFile("assets/native-locales.json").removePrefix("\uFEFF")).getJSONObject(language)

    @Test fun memoryNotesStripTheMarkerAtTheStartOrEnd() {
        assertEquals(listOf("one", "two"), memoryEntries("§\none\n§\ntwo\n§"))
        assertEquals(listOf("one", "two"), memoryEntries("§\r\none\r\n§\r\ntwo\r\n§"))
    }

    @Test fun settingsSearchOpensMemoryRatherThanProfiles() {
        assertEquals("Memory", settingsRoute("Memory"))
    }

    @Test fun failedServerUpdateCheckIsNotUpToDate() {
        val update = json("update_available" to false)
        assertFalse(serverUpdateIsCurrent(NativeServerState(update = update, error = "Couldn't reach the update source")))
    }

    @Test fun unknownIsNotAVersionOnTheHealthPage() {
        assertEquals(null, serverHealthVersion("unknown"))
        assertEquals(null, serverHealthVersion("  "))
        assertEquals("1.2.10", serverHealthVersion(" 1.2.10 "))
    }

    @Test fun anEmptyThreadHasNoActivityAndCannotBeUnread() {
        val row = json("message_count" to 0, "started_at" to 1_700_000_000.0, "last_active" to 1_700_000_000.0)
        val activity = rowActivityMillis(row)
        assertEquals(0L, activity)
        assertFalse(chatUnread(activity, null, baselineMs = 0L, open = false))
    }

    @Test fun aBotWithoutARoleShowsAReadableModelName() {
        val profiles = listOf(json("name" to "writer", "model" to "claude-opus-5-5"))
        assertEquals("Claude Opus 5.5", botRole(BotModeBot("writer", "writer", ""), profiles))
    }

    @Test fun glassSelectionUsesAGoldTintRatherThanTheCardColour() {
        for (tokens in listOf(LightGlassTokens, DarkGlassTokens)) {
            val scheme = glassColorScheme(tokens)
            assertTrue(
                "a selected chip must stand apart from its card",
                nativeContrast(scheme.secondaryContainer, tokens.solidHigh) >= 1.25f,
            )
            assertTrue(
                "selected chip text must read on its gold tint",
                nativeContrast(scheme.onSecondaryContainer, scheme.secondaryContainer) >= 4.5f,
            )
        }
    }

    @Test fun aDisabledSwitchKeepsItsEdgeOnLightGlass() {
        // Row 34: the disabled switch colors must keep a readable edge on the light pane.
        // Measure the actual values from disabledSwitchColors, composited as Compose renders them.
        val scheme = glassColorScheme(LightGlassTokens)
        val colors = disabledSwitchColors(scheme)
        for (surface in listOf(scheme.surface, scheme.surfaceContainerHigh)) {
            // The disabled, off switch: track and border keep the 3:1 edge the comment promises.
            val offTrack = colors.uncheckedTrack.compositeOver(surface)
            val offBorder = colors.uncheckedBorder.compositeOver(surface)
            assertTrue("disabled off track keeps 3:1 on the pane", nativeContrast(offTrack, surface) >= 3f)
            assertTrue("disabled off border keeps 3:1 on the pane", nativeContrast(offBorder, surface) >= 3f)
            // The off thumb stays distinguishable from its track and from the pane.
            val offThumb = colors.uncheckedThumb.compositeOver(offTrack)
            assertTrue("disabled off thumb stands apart from its track", nativeContrast(offThumb, offTrack) >= 1.5f)
            assertTrue("disabled off thumb stands apart from the pane", nativeContrast(offThumb, surface) >= 3f)
            // The disabled, on switch: the checked track stays visibly on (3:1 on the pane) and
            // distinguishable from the off track, and its thumb reads on the track.
            val onTrack = colors.checkedTrack.compositeOver(surface)
            val onThumb = colors.checkedThumb.compositeOver(onTrack)
            assertTrue("disabled on track keeps 3:1 on the pane", nativeContrast(onTrack, surface) >= 3f)
            assertTrue("disabled on track stands apart from the off track", nativeContrast(onTrack, offTrack) >= 1.25f)
            assertTrue("disabled on thumb stands apart from its track", nativeContrast(onThumb, onTrack) >= 3f)
        }
    }

    @Test fun statusInkKeepsItsHueWhenNoNeutralBlendCanPass() {
        val seed = Color(0xFFF0C674)
        val ink = readableInk(seed) { listOf(Color.Black, Color.White) }
        assertNotEquals(Color.Black, ink)
        assertNotEquals(Color.White, ink)
    }

    @Test fun aStatusPillKeepsItsColourOnDarkGlass() {
        val off = settingsStatusPalette(glassColorScheme(DarkGlassTokens)).off
        assertNotEquals(Color.White, off)
        assertNotEquals(Color.Black, off)
    }

    @Test fun aNeverOpenedHistoryRowUsesHermesActivityTime() {
        assertTrue(
            "the History row must fall back to rowActivityMillis when this phone has no preview",
            source("ui/ChatScreen.kt").contains("val messageAt = glance?.at ?: rowActivityMillis(row)"),
        )
    }

    private val russianMinutes = json(
        "every {n} minutes|one" to "каждую {n} минуту",
        "every {n} minutes|few" to "каждые {n} минуты",
        "every {n} minutes|many" to "каждые {n} минут",
        "every {n} minutes|other" to "каждые {n} минуты",
    )

    @Test fun aCountTakesTheFormThePhoneNames() {
        val ru = Locale("ru")
        assertEquals("каждую 1 минуту", pluralText(russianMinutes, "every {n} minutes", 1, ru, "one"))
        assertEquals("каждые 3 минуты", pluralText(russianMinutes, "every {n} minutes", 3, ru, "few"))
        assertEquals("каждые 5 минут", pluralText(russianMinutes, "every {n} minutes", 5, ru, "many"))
    }

    @Test fun arabicUsesItsOwnZeroAndTwoForms() {
        val arabicMinutes = json(
            "every {n} minutes|zero" to "كل {n} دقيقة",
            "every {n} minutes|one" to "كل {n} دقيقة واحدة",
            "every {n} minutes|two" to "كل {n} دقيقتين",
            "every {n} minutes|few" to "كل {n} دقائق",
            "every {n} minutes|many" to "كل {n} دقيقة",
            "every {n} minutes|other" to "كل {n} دقيقة",
        )
        val ar = Locale("ar")
        assertEquals("كل 0 دقيقة", pluralText(arabicMinutes, "every {n} minutes", 0, ar, "zero"))
        assertEquals("كل 1 دقيقة واحدة", pluralText(arabicMinutes, "every {n} minutes", 1, ar, "one"))
        assertEquals("كل 2 دقيقتين", pluralText(arabicMinutes, "every {n} minutes", 2, ar, "two"))
        assertEquals("كل 3 دقائق", pluralText(arabicMinutes, "every {n} minutes", 3, ar, "few"))
    }

    @Test fun theFiveCountTemplatesCarryEveryArabicAndSlavicPluralForm() {
        val templates = listOf("{n} chats", "{n} jobs", "{n} tools", "replaces {n} messages after it", "updated {n} times")
        val categories = mapOf(
            "ar" to listOf("zero", "one", "two", "few", "many", "other"),
            "ru" to listOf("one", "few", "many", "other"),
            "cs" to listOf("one", "few", "many", "other"),
            "pl" to listOf("one", "few", "many", "other"),
        )
        val counts = mapOf("zero" to 0, "one" to 1, "two" to 2, "few" to 3, "many" to 11, "other" to 100)
        for ((language, forms) in categories) {
            val dictionary = catalog(language)
            val locale = Locale.forLanguageTag(language)
            for (template in templates) for (category in forms) {
                assertTrue("$language lacks $template|$category", dictionary.has("$template|$category"))
                val shown = pluralText(dictionary, template, counts.getValue(category), locale, category, language = language)
                assertTrue("$language $template|$category is blank", shown.isNotBlank())
                assertFalse("$language $template|$category left {n}", shown.contains("{n}"))
            }
        }
    }

    @Test fun arabicAndSlavicCountsUseTheirFewManyAndDualForms() {
        val cases = listOf(
            listOf("ar", "{n} chats", "2", "two", "محادثتان"),
            listOf("ar", "{n} tools", "11", "many", "11 أداة"),
            listOf("ar", "replaces {n} messages after it", "2", "two", "يستبدل رسالتين بعده"),
            listOf("ar", "updated {n} times", "3", "few", "تم التحديث 3 مرات"),
            listOf("cs", "{n} chats", "2", "few", "2 chaty"),
            listOf("pl", "{n} chats", "2", "few", "2 czaty"),
            listOf("pl", "{n} jobs", "2", "few", "2 zadania"),
            listOf("ru", "replaces {n} messages after it", "2", "few", "Заменяет 2 следующих сообщения"),
        )
        for ((language, template, countText, category, want) in cases) {
            val count = countText.toInt()
            val shown = pluralText(catalog(language), template, count, Locale.forLanguageTag(language), category, language = language)
            assertEquals("$language $template $count", want, shown)
        }
    }

    @Test fun arabicCountPhrasesNoLongerUseOneWrongForm() {
        val arabic = catalog("ar")
        val locale = Locale.forLanguageTag("ar")
        assertEquals("7 أيام", pluralText(arabic, "{n} days", 7, locale, "few", language = "ar"))
        assertEquals("30 يومًا", pluralText(arabic, "{n} days", 30, locale, "many", language = "ar"))
        assertEquals("90 يومًا", pluralText(arabic, "{n} days", 90, locale, "many", language = "ar"))
        val expected = mapOf(
            "{0} d" to "{0} ي",
            "in {0} spaces" to "عدد المساحات: {0}",
            "{0} servers" to "الخوادم: {0}",
            "alert {0} min before" to "تنبيه قبل {0} د",
            "{0} missed calls" to "المكالمات الفائتة: {0}",
            "{0} images" to "الصور: {0}",
            "{0} models" to "النماذج: {0}",
            "{0} profiles" to "الملفات الشخصية: {0}",
            "{0} alerts while you were away" to "التنبيهات أثناء غيابك: {0}",
            "{0} tokens" to "الرموز: {0}",
        )
        for ((key, want) in expected) assertEquals("ar $key", want, arabic.getString(key))
    }

    @Test fun remainingCountLabelsUseCountNeutralWording() {
        val cases = mapOf(
            "ar" to mapOf("traceback · {0} lines" to "تتبع الخطأ · عدد الأسطر: {0}", "{0} skills · {1} notes" to "المهارات: {0} · الملاحظات: {1}", "{0} bots are typing..." to "الروبوتات التي تكتب: {0}…"),
            "ru" to mapOf("traceback · {0} lines" to "Трассировка · строк: {0}", "{0} skills · {1} notes" to "Навыков: {0} · заметок: {1}", "{0} missed calls" to "Пропущенные звонки: {0}", "{0} models" to "Моделей: {0}"),
            "cs" to mapOf("traceback · {0} lines" to "Trasování · počet řádků: {0}", "{0} skills · {1} notes" to "Dovednosti: {0} · poznámky: {1}", "{0} missed calls" to "Zmeškané hovory: {0}", "{0} models" to "Modely: {0}"),
            "pl" to mapOf("traceback · {0} lines" to "Ślad błędu · liczba wierszy: {0}", "{0} skills · {1} notes" to "Umiejętności: {0} · notatki: {1}", "{0} missed calls" to "Nieodebrane połączenia: {0}", "{0} models" to "Modele: {0}", "{0} alerts while you were away" to "Alerty podczas Twojej nieobecności: {0}"),
        )
        for ((language, entries) in cases) {
            val strings = catalog(language)
            for ((key, value) in entries) assertEquals("$language $key", value, strings.getString(key))
        }
        assertEquals("ar", uiLocaleFor("ar", Locale.US).language)
    }

    @Test fun aCountWithNoCategoryOrFormFallsBackToOtherAndNeverToEnglish() {
        // A JVM test has no phone behind it, so the platform names no category there and the "other" form answers.
        assertEquals("каждые 3 минуты", pluralText(russianMinutes, "every {n} minutes", 3, Locale("ru")))
        assertTrue("the phone names no category in a JVM test", pluralCategory(Locale("ru"), 3).isEmpty())
        val onlyOther = json("every {n} days|other" to "каждые {n} дней")
        assertEquals("каждые 3 дней", pluralText(onlyOther, "every {n} days", 3, Locale("ru"), "few"))
        assertEquals("every 3 days", pluralText(EmptyUiStrings, "every {n} days", 3, Locale.ENGLISH))
    }

    @Test fun theDirectionalArrowsFlipInArabic() {
        val logs = source("ui/NativeServerSettings.kt")
        assertTrue("Send in Logs must mirror in Arabic", logs.contains("icon = Icons.AutoMirrored.Rounded.Send"))
        assertFalse("the Send that never flips is gone", logs.contains("icon = Icons.Rounded.Send"))
        val draft = source("ui/DraftCard.kt")
        assertTrue("the draft's previous arrow must mirror", draft.contains("Icons.AutoMirrored.Rounded.KeyboardArrowLeft, previousLabel"))
        assertTrue("the draft's next arrow must mirror", draft.contains("Icons.AutoMirrored.Rounded.KeyboardArrowRight, nextLabel"))
        assertFalse("the Chevrons that never flip are gone", draft.contains("Icons.Rounded.ChevronLeft") || draft.contains("Icons.Rounded.ChevronRight"))
    }

    @Test fun backInAChatOpensHistoryThenLeaves() {
        // A chat: Back opens History and remembers that Back opened it.
        assertFalse(chatBackLeaves("Chat", showSessions = false, openedByBack = false, persistent = false))
        // The next Back leaves the app instead of closing the History Back opened: nothing handles it, so the system backgrounds the task.
        assertTrue(chatBackLeaves("Chat", showSessions = true, openedByBack = true, persistent = false))
        // History opened from the menu or a swipe still closes on Back.
        assertFalse(chatBackLeaves("Chat", showSessions = true, openedByBack = false, persistent = false))
        // Picking a chat clears the marker, so Back opens History again rather than leaving.
        assertFalse(chatBackLeaves("Chat", showSessions = false, openedByBack = false, persistent = false))
        // Settings and other destinations keep their own move.
        assertFalse(chatBackLeaves("More", showSessions = true, openedByBack = false, persistent = false))
        // History already stands beside the chat (wide or unfolded): Back in a chat leaves, as it did before.
        assertTrue(chatBackLeaves("Chat", showSessions = false, openedByBack = false, persistent = true))
        // Beacon's own chat behaves like a chat.
        assertFalse(chatBackLeaves("Beacon", showSessions = false, openedByBack = false, persistent = false))
    }

    @Test fun aScheduleLineFillsItsCountThroughTheLanguage() {
        val format = ScheduleFormat(is24Hour = true, locale = Locale("ru"), text = { it },
            plural = { template, count -> pluralText(russianMinutes, template, count, Locale("ru"), "few") })
        assertEquals("каждые 3 минуты", format.fill("every {n} minutes", "n" to 3))
    }

    @Test fun busyAndChangedChatLinesOfferRefresh() {
        // Row 217: the lines Hermes' own answers become are the ones that carry Refresh.
        assertTrue(offersRefresh(apiFailureText(429, "")))
        assertTrue(offersRefresh(nativeErrorCodeText("revision_conflict")!!))
        // A gateway's 502 reaches the bar as the reconnecting line, so the "your draft is kept" line is no entry of its own.
        assertEquals("Hermes is reconnecting. Try again in a moment.", appErrorText(ApiFailure(502, nativeErrorMessage(JSONObject(), 502))))
        for (line in listOf(apiFailureText(401, ""), "This item changed. Refresh and try again.", nativeErrorMessage(JSONObject(), 502), "")) assertFalse(line, offersRefresh(line))
    }

    @Test fun signInLinesOfferSignInAndOrdinaryErrorsDoNot() {
        // Row 217: every removed-phone and sign-in line gets the Sign in action; nothing else does.
        assertTrue(needsSignIn(SIGN_IN_EXPIRED_ERROR))
        assertTrue(needsSignIn(SIGN_IN_AGAIN_ERROR))
        assertTrue(needsSignIn(DEVICE_REMOVED_ERROR))
        // The 401 mapping and the device_removed code produce these same lines.
        assertTrue(needsSignIn(apiFailureText(401, "")))
        assertTrue(needsSignIn(nativeErrorCodeText("device_removed")!!))
        // Ordinary API, network, approval and Beacon-off lines do not offer Sign in.
        for (line in listOf(
            "Can't reach Hermes. Check your connection, then try again.",
            "Hermes couldn't do that. Try again.",
            "Hermes didn't allow that.",
            "Beacon isn't turned on for this profile.",
            "Couldn't turn on Beacon for this profile.",
            "Hermes no longer has this profile.",
            "This chat changed. Refresh and try again.",
            "The model rejected this request. Pick another model.",
            "",
        )) assertFalse("'$line' must not offer Sign in", needsSignIn(line))
    }
}
