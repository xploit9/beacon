package dev.hermes.android.hermescore

import dev.hermes.android.data.NativeHermesSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HermesSettingsLeaveTest {
    @Test fun refusedWriteRollsBackWithOnePlainMessageOnOrOffThePage() = runBlocking {
        for ((leaving, hiding) in listOf(false to false, true to false, false to true)) HermesSettingsFixture().use { fixture ->
            val asked = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            val notices = mutableListOf<String>()
            var onPage = true
            var visible = true
            val model = NativeHermesSettings(fixture.client, rpc = { _, _ ->
                asked.complete(Unit)
                answer.await()
                throw dev.hermes.android.data.ApiFailure(500, "Internal server error")
            }).apply {
                refusalPage = { { line, surfaceVisible -> if (onPage && surfaceVisible) true else { notices += line; false } } }
            }
            fixture.enqueue(body = envelope(fixture.profile, "display.personality" to ""))
            model.load(force = true)
            val page = launch { assertFalse(model.set("display.personality", "brief", { visible })) }
            asked.await()
            assertEquals("brief", model.state.value.settings.getString("display.personality"))
            if (leaving) { onPage = false; page.cancel() }
            if (hiding) visible = false
            answer.complete(Unit)
            page.join()
            val state = model.state.value
            val plain = "Couldn't save this setting. Try again."
            assertEquals("", state.settings.getString("display.personality"))
            assertEquals(if (leaving || hiding) "" else "display.personality", state.errorKey)
            assertEquals(if (leaving || hiding) "" else plain, state.errorDetail)
            assertEquals(if (leaving || hiding) listOf(plain) else emptyList<String>(), notices)
            if (hiding) { visible = true; assertEquals("", model.state.value.errorDetail) }
        }
    }

    @Test fun refusedResetUndoBelongsOnlyToTheResetCard() = runBlocking {
        for (visible in listOf(true, false)) HermesSettingsFixture().use { f ->
            val previous = JSONObject().put("auxiliary.vision.provider", "openai").put("auxiliary.vision.model", "sample")
            val notices = mutableListOf<String>()
            f.load()
            f.model.refusalPage = { { line, inline -> if (!inline) notices += line; inline } }
            f.enqueue(code = 400, body = JSONObject().put("detail", "provider required for auxiliary"))
            assertFalse(f.model.restoreAuxiliary(previous) { visible })
            assertEquals("vision", f.bodyOf(f.take()).getString("task"))
            val state = f.model.state.value
            val line = "Couldn't save this setting. Try again."
            assertEquals(if (visible) "__undo_reset__" else "", state.errorKey)
            assertEquals(if (visible) line else "", state.errorDetail)
            assertEquals(if (visible) emptyList<String>() else listOf(line), notices)
        }
    }

    @Test fun blocklistFieldsKeepEachOtherAcrossASuccessfulWrite() = runBlocking {
        HermesSettingsFixture().use { f ->
            val key = "security.website_blocklist"
            f.load(key to JSONObject().put("enabled", true).put("domains", jsonArray("old.example")))
            f.enqueue()
            assertTrue(f.model.set(key, JSONObject().put("domains", jsonArray("new.example"))))
            val wire = f.bodyOf(f.take()).getJSONObject("config").getJSONObject("security").getJSONObject("website_blocklist")
            assertFalse("the write is only the edited field", wire.has("enabled"))
            val block = f.model.state.value.settings.getJSONObject(key)
            assertTrue(block.getBoolean("enabled"))
            assertEquals("new.example", block.getJSONArray("domains").getString(0))
        }
    }

    @Test fun aTappedChangeIsSentEvenWhenThePageIsLeftAtOnce() = runBlocking {
        HermesSettingsFixture().use { fixture ->
            val asked = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            var sent = false
            val model = NativeHermesSettings(fixture.client, rpc = { _, _ ->
                asked.complete(Unit)
                answer.await()
                sent = true
                JSONObject().put("ok", true)
            })
            fixture.enqueue(body = envelope(fixture.profile, "display.personality" to ""))
            model.load(force = true)
            val page = launch { model.set("display.personality", "brief") }
            asked.await()
            page.cancel()
            answer.complete(Unit)
            page.join()
            assertTrue(sent)
        }
    }
}
