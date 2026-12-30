package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.ui.connectionActionLabel
import dev.hermes.android.ui.connectionActionTitle
import dev.hermes.android.ui.connectionNeedsKey
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hermes 1.1.0: a connection card's title and button follow each target's action, and an install's key goes on the computer. */
class H110ConnectionActionsTest {
    private val chat = listOf(
        java.io.File("src/main/java/dev/hermes/android/ui/ChatScreen.kt"),
        java.io.File("app/src/main/java/dev/hermes/android/ui/ChatScreen.kt"),
        java.io.File("beacon-android/app/src/main/java/dev/hermes/android/ui/ChatScreen.kt"),
    ).first { it.isFile }.readText()

    @Test fun theCardFollowsTheActionAndNamesWhereAnInstallKeyGoes() {
        assertTrue("the title follows the operation action", "Text(uiText(connectionActionTitle(action))," in chat)
        assertTrue("the button follows its row's action", "Text(uiText(connectionActionLabel(target.string(\"action\"))))" in chat)
        assertTrue("the sign-in line needs a connect_url",
            "if (hasSignIn) Text(uiText(\"Open its sign-in, then tap Done.\")," in chat &&
                "connectionSignInUrl(it.string(\"connect_url\")) != null" in chat)
        assertTrue("an install that needs a key says where it is entered",
            "if (connectionNeedsKey(target)) Text(uiText(\"Enter the key on the computer.\")" in chat)
    }

    @Test fun theTitleAndButtonFollowHermesTargetActions() {
        assertEquals("Remove a tool", connectionActionTitle("remove"))
        assertEquals("Turn off a tool", connectionActionTitle("disable"))
        assertEquals("Install a tool", connectionActionTitle("install"))
        for (action in listOf("connect", "reconnect", "enable", "authorize", "", "rename")) {
            assertEquals("$action stays Connect a tool", "Connect a tool", connectionActionTitle(action))
        }
        assertEquals("Remove", connectionActionLabel("remove"))
        assertEquals("Turn off", connectionActionLabel("disable"))
        assertEquals("Install", connectionActionLabel("install"))
        for (action in listOf("connect", "reconnect", "enable", "authorize", "")) {
            assertEquals("$action stays Connect", "Connect", connectionActionLabel(action))
        }
    }

    @Test fun onlyAnInstallWithARequiredKeyNamesTheComputer() {
        val required = json("name" to "files", "kind" to "mcp", "action" to "install", "state" to "pending",
            "required_env" to JSONArray().put(json("name" to "API_KEY", "required" to true, "secret" to true)))
        assertTrue(connectionNeedsKey(required))
        val optional = json("name" to "files", "kind" to "mcp", "action" to "install", "state" to "pending",
            "required_env" to JSONArray().put(json("name" to "API_KEY", "required" to false, "secret" to true)))
        assertFalse(connectionNeedsKey(optional))
        assertFalse(connectionNeedsKey(json("name" to "files", "kind" to "mcp", "action" to "remove", "state" to "pending")))
        assertFalse(connectionNeedsKey(json("name" to "files", "kind" to "mcp", "action" to "authorize", "state" to "pending",
            "required_env" to JSONArray().put(json("name" to "API_KEY", "required" to true, "secret" to true)))))
    }
}
