package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.data.NativeBot
import dev.hermes.android.ui.profileDisplayName
import dev.hermes.android.ui.profileTitle
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * APP-10: Hermes fills a default profile's display name from the computer's name and marks the row
 * (hermes_cli/web_routers/profiles.py:1013-1021, display_name_from_machine). The computer's name is not the profile's name.
 */
class H110ProfileMachineNameTest {
    private val rows = listOf(
        json("name" to "default", "display_name" to "Spark", "display_name_from_machine" to true),
        json("name" to "coder", "display_name" to "Coder the builder"),
    )

    // The id is what profileDisplayName answers for a row with no name of its own (every caller reads it as words).
    @Test fun theComputersNameIsNotTheProfilesName() {
        assertEquals("default", profileDisplayName("default", rows))
        assertEquals("Hermes", profileTitle("default", rows, assistantName = "Hermes", assistantProfile = "default"))
    }

    @Test fun aNameSomeoneGaveTheProfileStands() {
        assertEquals("Coder the builder", profileDisplayName("coder", rows))
        assertEquals("Coder the builder", profileTitle("coder", rows, assistantName = "Hermes", assistantProfile = "default"))
    }

    @Test fun aProfileHermesOnlyNamedAfterTheMachineFallsBackToItsId() {
        assertEquals("coder", profileDisplayName("coder", listOf(json("name" to "coder", "display_name" to "Spark", "display_name_from_machine" to true))))
    }

    @Test fun theBotsOwnPageDoesNotTakeTheMachineNameEither() {
        val row = JSONArray().put(rows.first()).optJSONObject(0)!!
        assertEquals("default", NativeBot.fromNative(row, "").title)
    }
}
