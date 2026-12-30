package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.data.mcpTestKey
import dev.hermes.android.data.settingsProfileKey
import dev.hermes.android.ui.toolRecordSwitched
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The switch the Tools and MCP pages draw at the tap: one row changes, the saved record does not. */
class NativeToolSwitchTest {
    private fun record(rowsKey: String = "items") = json(
        "scope_key" to "account",
        rowsKey to JSONArray().put(json("name" to "search", "enabled" to false, "source" to "plugin", "description" to "Search the web"))
            .put(json("name" to "mail", "enabled" to true, "source" to "config")),
    )

    @Test fun onlyTheNamedRowFlipsAndTheSavedRecordStaysUntouched() {
        val saved = record()
        val before = saved.toString()
        val switched = requireNotNull(toolRecordSwitched(saved, "items", "search", true))
        assertTrue(switched.getJSONArray("items").getJSONObject(0).getBoolean("enabled"))
        assertTrue(switched.getJSONArray("items").getJSONObject(1).getBoolean("enabled"))
        assertEquals("Search the web", switched.getJSONArray("items").getJSONObject(0).getString("description"))
        assertEquals("plugin", switched.getJSONArray("items").getJSONObject(0).getString("source"))
        assertEquals("account", switched.getString("scope_key"))
        assertEquals("the record in `data` is not mutated in place", before, saved.toString())
        // The same call with the old value is the rollback.
        val rolledBack = requireNotNull(toolRecordSwitched(switched, "items", "search", false))
        assertEquals(before, rolledBack.toString())
    }

    @Test fun mcpUsesItsOwnRowsKeyAndAnUnknownRowChangesNothing() {
        val mcp = record("servers")
        val switched = requireNotNull(toolRecordSwitched(mcp, "servers", "mail", false))
        assertFalse(switched.getJSONArray("servers").getJSONObject(1).getBoolean("enabled"))
        assertNull(toolRecordSwitched(mcp, "servers", "missing", true))
        assertNull(toolRecordSwitched(null, "items", "search", true))
        assertNull(toolRecordSwitched(json("items" to JSONArray()), "items", "search", true))
        println("PERF_B_TOOL_SWITCH_OK")
    }

    /** 460: the signed-in profile keeps the keys it always wrote; another profile's switches and test answers sit under their own. */
    @Test fun onlyAnotherProfileGetsItsOwnDataKeys() {
        assertEquals("native-tools", settingsProfileKey("native-tools", "default", "default"))
        assertEquals("native-tools:work", settingsProfileKey("native-tools", "work", "default"))
        assertEquals("no profile keeps the plain key", "native-tools", settingsProfileKey("native-tools", "", "default"))
        assertEquals("mcp-test:search", mcpTestKey("search", "default", "default"))
        assertEquals("the same server in two profiles keeps two test answers", "mcp-test:work:search", mcpTestKey("search", "work", "default"))
    }
}
