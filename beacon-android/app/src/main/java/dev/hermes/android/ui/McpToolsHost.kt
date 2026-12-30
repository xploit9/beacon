package dev.hermes.android.ui

import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.Scope
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.McpPendingRemovals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

internal interface McpToolsHost {
    val client: BeaconClient?
    /** The account's own client, which outlives this page: a delete already scheduled is carried out after the owner leaves. */
    val account: BeaconClient?
    val jobScope: CoroutineScope
    val mcpRemovals: McpPendingRemovals
    val data: StateFlow<Map<String, JSONObject>>
    fun storeData(key: String, value: JSONObject)
    fun invalidate(scope: Scope, path: String)
    fun load(key: String, path: String, force: Boolean): Job
}

/** The server list belongs to the page's own [profile]: its client edits that profile, never the one this chat is signed in as (460). */
internal class BeaconMcpToolsHost(private val vm: BeaconViewModel, private val profile: String) : McpToolsHost {
    override val client: BeaconClient? get() = vm.profileSettingsClient(profile)
    override val account: BeaconClient? get() = vm.client
    override val jobScope: CoroutineScope get() = vm.viewModelScope
    override val mcpRemovals: McpPendingRemovals get() = vm.mcpRemovals
    override val data: StateFlow<Map<String, JSONObject>> get() = vm.data
    override fun storeData(key: String, value: JSONObject) = vm.storeData(key, value)
    override fun invalidate(scope: Scope, path: String) = vm.screens.invalidate(scope, path)
    override fun load(key: String, path: String, force: Boolean): Job = vm.loadSettingsProfile(key, path, profile, force)
}
