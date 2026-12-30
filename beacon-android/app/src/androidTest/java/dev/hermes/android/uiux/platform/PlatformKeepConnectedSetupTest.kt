package dev.hermes.android.uiux.platform

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.activity.ComponentActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.push.KeepConnectedService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Demo-only sign-in; all local credentials and preferences are restored by demo-fixture. */
class PlatformKeepConnectedSetupTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun connectWorkWithoutChangingItsData() = runBlocking {
        check(InstrumentationRegistry.getArguments().getString("platformDemoWork") == "1")
        val app = compose.activity.application as BeaconApplication
        check(app.packageName == "dev.hermes.android.debug")
        val file = File(app.filesDir, "live-auth.json")
        val credentials = JSONObject(file.readText())
        check(file.delete() && credentials.getString("purpose") == "beacon_visual_tour_demo")
        val origin = credentials.getString("origin")
        val client = BeaconClient(AuthContext(origin, emptyList()))
        try {
            client.login(credentials.getString("password"), username = credentials.getString("username"))
            client.post("/api/profile/switch", json("name" to "work"))
            check(client.auth.profile == "work")
            app.auth.write(client.auth)
            withContext(Dispatchers.Main.immediate) { KeepConnectedService.setEnabled(app, client.auth, true) }
            withTimeout(60_000) { while (KeepConnectedService.status(app) != KeepConnectedService.STATUS_CONNECTED) delay(100) }
            check(KeepConnectedService.isEnabledFor(app, client.scope))
        } finally { client.closeNative() }
    }
}
