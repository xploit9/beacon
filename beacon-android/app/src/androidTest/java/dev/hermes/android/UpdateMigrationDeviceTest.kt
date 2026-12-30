package dev.hermes.android

import android.app.Instrumentation
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.sha256
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.updates.ApkUpdater
import dev.hermes.android.updates.GitHubReleases
import dev.hermes.android.updates.PluginStatus
import dev.hermes.android.updates.ReleaseSigner
import dev.hermes.android.updates.pluginVersionAccount
import dev.hermes.android.updates.UpdateFailure
import dev.hermes.android.updates.UpdateManager
import dev.hermes.android.updates.UpdatePhase
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** The real update manager on isolated storage, with a canned GitHub and no installer: what an update may and may not do. */
class UpdateMigrationDeviceTest {
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var prefix: String
    private lateinit var directory: File
    private lateinit var app: BeaconApplication
    private lateinit var prefs: SharedPreferences
    private val installerOpened = AtomicInteger()
    private val apk = ByteArray(4096) { (it % 251).toByte() } // not an APK: it must never get as far as Android
    private val installedCode get() = ApkUpdater(app).installedVersion()
    // 279: the release metadata is signed, so every fixture here is signed by a test key this manager is told to trust.
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val commit = "0123456789abcdef0123456789abcdef01234567"
    private fun signed(bytes: ByteArray) = Signature.getInstance("SHA256withRSA").run { initSign(keys.private); update(bytes); sign() }
    private val sessionsBefore get() = target.packageManager.packageInstaller.mySessions.size
    private fun sessionIds(): Set<Int> = target.packageManager.packageInstaller.mySessions.map { it.sessionId }.toSet()
    private fun abandonSessionsNewerThan(before: Set<Int>) {
        val installer = target.packageManager.packageInstaller
        installer.mySessions.filter { it.sessionId !in before }.forEach { session -> runCatching { installer.abandonSession(session.sessionId) } }
    }

    @Before fun isolateApplication() {
        check(BuildConfig.DEBUG && target.packageName.endsWith(".debug")) { "Use the isolated debug test installation" }
        prefix = "update-device-${UUID.randomUUID()}"
        directory = File(target.cacheDir, prefix).apply { check(mkdirs()) }
        val context = object : ContextWrapper(target) {
            override fun getFilesDir() = directory
            override fun getDatabasePath(name: String) = File(File(directory, "databases").apply { mkdirs() }, name)
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("$prefix-$name", mode)
            override fun startActivity(intent: Intent) { installerOpened.incrementAndGet() }
        }
        // Attach without onCreate(): no real startup jobs, pairing, Firebase or cache maintenance.
        app = Instrumentation.newApplication(BeaconApplication::class.java, context) as BeaconApplication
        prefs = app.getSharedPreferences("android-updates", Context.MODE_PRIVATE)
        ReleaseSigner.key = keys.public
    }

    @After fun discardApplication() {
        ReleaseSigner.key = null
        runBlocking { cancelCard(target.getSystemService(NotificationManager::class.java)) }
        if (::prefix.isInitialized) target.deleteSharedPreferences("$prefix-android-updates")
        if (::directory.isInitialized) check(directory.deleteRecursively())
    }

    /** GitHub, as the app sees it: the latest release, its metadata file and its APK. Every request is recorded. */
    private inner class FakeGitHub(var code: Long = installedCode + 1, var digest: String = "", var signer: String = ApkUpdater(app).signer(), var name: String = "99.0.0",
                                  private val log: MutableList<String>? = null) : Interceptor {
        val paths = CopyOnWriteArrayList<String>()
        val latestConditions = CopyOnWriteArrayList<String>()
        var etag = "\"v1\""
        private val sha get() = digest.ifBlank { sha256(apk) }
        private fun assetUrl(file: String) = "https://github.com/xploit9/beacon/releases/download/v$name/$file"
        fun announcement() = JSONObject().put("tag_name", "v$name").put("draft", false).put("prerelease", false).put("body", "## What's new\n- Calmer updates")
            .put("published_at", "2026-10-24T09:00:00Z").put("assets", JSONArray(listOf(
                JSONObject().put("name", "Beacon-$name.json").put("browser_download_url", assetUrl("Beacon-$name.json")).put("size", metadataBytes().size).put("state", "uploaded"),
                JSONObject().put("name", "Beacon-$name.json.sig").put("browser_download_url", assetUrl("Beacon-$name.json.sig")).put("size", signature().size).put("state", "uploaded"),
                JSONObject().put("name", "Beacon-$name.apk").put("browser_download_url", assetUrl("Beacon-$name.apk")).put("size", apk.size).put("state", "uploaded"))))
        private fun metadata() = JSONObject().put("package_name", target.packageName).put("version_name", name).put("version_code", code).put("artifact_filename", "Beacon-$name.apk")
            .put("size_bytes", apk.size).put("sha256", sha).put("certificate_sha256", signer).put("plugin_version", name).put("plugin_commit", commit)
        private fun metadataBytes() = metadata().toString().toByteArray()
        private fun signature() = signed(metadataBytes())
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val path = request.url.encodedPath
            paths += path
            fun answer(status: Int, body: ByteArray = ByteArray(0)) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("canned").header("ETag", etag)
                .body(body.toResponseBody("application/octet-stream".toMediaType())).build()
            return when {
                path.endsWith("/releases/latest") -> {
                    latestConditions += request.header("If-None-Match").orEmpty()
                    if (request.header("If-None-Match") == etag) answer(304) else answer(200, announcement().toString().toByteArray())
                }
                // The check also asks which commit the release's tag names (the plugin install pins it).
                path.contains("/commits/") -> answer(200, commit.toByteArray())
                path.endsWith(".json.sig") -> answer(200, signature())
                path.endsWith(".json") -> answer(200, metadataBytes())
                path.endsWith(".apk") -> { log?.add("github:apk"); answer(200, apk) }
                else -> answer(404)
            }
        }
        fun requests(suffix: String) = paths.count { it.endsWith(suffix) }
    }

    private fun manager(github: Interceptor, selfUpdates: Boolean = true) = UpdateManager(app, GitHubReleases(OkHttpClient.Builder().addInterceptor(github).build()), selfUpdates)
    private fun dueAgain() = assertTrue(prefs.edit().remove("last_check").remove("last_attempt").commit())

    @Suppress("UNCHECKED_CAST")
    private fun setColdTapUi(model: BeaconViewModel) {
        val flow = BeaconViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(model) as MutableStateFlow<AppState>
        flow.value = flow.value.copy(connected = true, loading = false, restoringSession = false, bootstrap = JSONObject())
    }
    private fun notifications(): NotificationManager = target.getSystemService(NotificationManager::class.java).also {
        check(it.areNotificationsEnabled()) { "Enable notifications for the isolated debug test installation" }
        // The category as the app makes it: an update notice pops up (a lower importance here would also lower the app's own category).
        it.createNotificationChannel(NotificationChannel(UpdateManager.CHANNEL, "Beacon app updates", dev.hermes.android.updates.updateChannelImportance(null)))
    }
    private fun posted(manager: NotificationManager) = manager.activeNotifications.any { it.id == 4202 && it.tag == null }
    /**
     * The system applies a cancel after the call has returned, so for a moment (longer on a loaded emulator) the card can still be listed.
     * Every cancel inside a test waits until the card is gone, so what the next step finds posted is what that step posted.
     */
    private suspend fun cancelCard(manager: NotificationManager) {
        manager.cancel(4202)
        // Again each time: a card the app was still posting can land after the first cancel.
        withTimeout(5_000) { while (posted(manager)) { kotlinx.coroutines.delay(25); manager.cancel(4202) } }
    }
    /** The post is applied by the system after notify() returns, so a card the app has just posted is listed a moment later (longer on a loaded emulator): wait for it, up to 5 s. */
    private suspend fun postedSoon(manager: NotificationManager): Boolean {
        val until = SystemClock.elapsedRealtime() + 5_000
        while (!posted(manager) && SystemClock.elapsedRealtime() < until) kotlinx.coroutines.delay(25)
        return posted(manager)
    }
    /** The update-id cards that are listed, for a failure message: a card the app posted and one the test left read differently. */
    private fun cards(manager: NotificationManager) = manager.activeNotifications.filter { it.id == 4202 && it.tag == null }
        .joinToString { "'${it.notification.extras.getString(android.app.Notification.EXTRA_TITLE)}' on ${it.notification.channelId}, posted ${System.currentTimeMillis() - it.postTime} ms ago" }.ifEmpty { "none" }

    private fun retainHermesStagedUpdate(): File {
        val file = File(File(directory, "updates").apply { mkdirs() }, "legacy.apk").apply { writeBytes(apk) }
        assertTrue(prefs.edit().clear().putString("origin", "https://native.example").putString("owner", "alice").putString("id", "legacy-source").putString("native_provider", "basic")
            .putString("pending_file", file.name).putString("pending_source", "legacy-source").putString("pending_sha", sha256(file)).putLong("pending_size", apk.size.toLong())
            .putLong("pending_version", Long.MAX_VALUE).putInt("pending_session_id", -1).putBoolean("continue_install", true).putBoolean("awaiting_permission", true)
            .putString("notification_token", "a".repeat(32)).putLong("notification_version", Long.MAX_VALUE).putLong("notified_version", 0).putBoolean("auto_app_updates", true).commit())
        return file
    }

    @Test fun startupDiscardsTheHermesStagedUpdateOfAnOlderBeacon() {
        val file = retainHermesStagedUpdate()
        val partial = File(file.parentFile, "killed.part").apply { writeBytes(apk) }
        val github = FakeGitHub()
        val manager = manager(github)
        assertFalse(file.exists())
        assertFalse(partial.exists())
        assertEquals(setOf("format"), prefs.all.keys)
        assertEquals(UpdatePhase.Idle, manager.state.value.phase)
        assertNull(manager.state.value.release)
        assertTrue(github.paths.isEmpty())
        assertEquals(0, installerOpened.get())
    }

    @Test fun startupCancelsTheOldUpdateNotification() {
        retainHermesStagedUpdate()
        val system = notifications()
        check(system.activeNotifications.none { it.id == 4202 && it.tag == null }) { "An existing update notification must not be replaced by the test" }
        try {
            system.notify(4202, NotificationCompat.Builder(target, UpdateManager.CHANNEL).setSmallIcon(R.drawable.ic_beacon_notification).setContentTitle("Synthetic old update").build())
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (!posted(system) && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
            assertTrue(posted(system))
            manager(FakeGitHub())
            while (posted(system) && SystemClock.elapsedRealtime() < deadline + 5_000) SystemClock.sleep(20)
            assertFalse(posted(system))
        } finally { system.cancel(4202) }
    }

    @Test fun aNewerGitHubReleaseIsOfferedAndNotifiedOnceAndNothingInstallsByItself() = runBlocking {
        val system = notifications()
        check(system.activeNotifications.none { it.id == 4202 && it.tag == null }) { "An existing update notification must not be replaced by the test" }
        val sessions = sessionsBefore
        val github = FakeGitHub()
        val manager = manager(github)
        try {
            manager.backgroundCheck()
            val offered = manager.state.value
            assertEquals(UpdatePhase.Available, offered.phase)
            assertEquals(installedCode + 1, offered.release?.version)
            assertEquals("99.0.0", offered.release?.name)
            assertEquals("99.0.0", offered.release?.pluginVersion)
            assertTrue(offered.checkedAt > 0)
            assertEquals(installedCode + 1, prefs.getLong("notified_version", 0))
            assertTrue(postedSoon(system))
            // A background check's notice goes to the update category that pops up, not to the quiet one it replaced.
            assertEquals(UpdateManager.CHANNEL, system.activeNotifications.single { it.id == 4202 && it.tag == null }.notification.channelId)
            // The same release again: GitHub says 304, nothing more is posted, and nothing was downloaded.
            cancelCard(system)
            dueAgain()
            manager.backgroundCheck()
            assertEquals(2, github.requests("/releases/latest"))
            assertEquals(1, github.requests(".json"))
            assertEquals(0, github.requests(".apk"))
            assertEquals(UpdatePhase.Available, manager.state.value.phase)
            assertFalse(posted(system))
            assertFalse(prefs.contains("pending_file"))
            assertEquals(sessions, sessionsBefore)
            assertEquals(0, installerOpened.get())
        } finally { system.cancel(4202) }
    }

    // 279: a record an earlier build kept carries a "commit" that was never signed, so the next check asks GitHub again rather than
    // trusting that record's ETag, and what it keeps afterwards is the signed commit the release metadata names.
    @Test fun aRecordFromBeforeTheSignatureAsksGitHubAgainAndKeepsTheSignedCommit() = runBlocking {
        val system = notifications()
        check(system.activeNotifications.none { it.id == 4202 && it.tag == null }) { "An existing update notification must not be replaced by the test" }
        val github = FakeGitHub()
        val manager = manager(github)
        val legacy = JSONObject().put("version_code", installedCode + 1).put("version_name", "99.0.0").put("package_name", target.packageName)
            .put("download_url", "https://github.com/xploit9/beacon/releases/download/v99.0.0/Beacon-99.0.0.apk").put("sha256", sha256(apk))
            .put("size_bytes", apk.size).put("certificate_sha256", ApkUpdater(app).signer()).put("plugin_version", "99.0.0").put("commit", commit)
        assertTrue(prefs.edit().putString("release", legacy.toString()).putString("etag", github.etag).commit())
        try {
            manager.backgroundCheck()
            assertEquals("an unsigned commit is no ETag", listOf(""), github.latestConditions)
            assertEquals(1, github.requests("/releases/latest"))
            assertEquals(commit, requireNotNull(dev.hermes.android.core.Release.decode(prefs.getString("release", null))).commit)
        } finally { system.cancel(4202) }
    }

    // Owner, 3 Nov: a published release always reaches the phone. The release Hermes read from GitHub and announced over Keep connected
    // posts the update notice at once, without this phone asking GitHub's API (a shared mobile address can be refused there); its
    // metadata still comes from GitHub and is checked like GitHub's own answer.
    @Test fun aReleaseHermesAnnouncesIsNotifiedAtOnceWithoutAskingGitHubsApi() = runBlocking {
        val system = notifications()
        check(system.activeNotifications.none { it.id == 4202 && it.tag == null }) { "An existing update notification must not be replaced by the test" }
        val github = FakeGitHub()
        val manager = manager(github)
        try {
            manager.releaseAnnounced(github.announcement())
            assertEquals(0, github.requests("/releases/latest"))
            assertEquals(1, github.requests(".json"))
            assertEquals(0, github.requests(".apk"))
            assertEquals(installedCode + 1, manager.state.value.release?.version)
            assertTrue(postedSoon(system))
            assertEquals(UpdateManager.CHANNEL, system.activeNotifications.single { it.id == 4202 && it.tag == null }.notification.channelId)
        } finally { system.cancel(4202) }
    }

    @Test fun anAnnouncementWithoutAUsableReleaseAsksGitHubAtOnce() = runBlocking {
        val system = notifications()
        check(system.activeNotifications.none { it.id == 4202 && it.tag == null }) { "An existing update notification must not be replaced by the test" }
        val github = FakeGitHub()
        val manager = manager(github)
        try {
            // A Hermes too old to relay the release, or a document that does not verify: the phone's own check runs now, not in hours.
            manager.releaseAnnounced(null)
            assertEquals(1, github.requests("/releases/latest"))
            assertTrue(postedSoon(system))
            cancelCard(system)
            manager.releaseAnnounced(JSONObject().put("tag_name", "v99.0.0"))
            assertEquals(2, github.requests("/releases/latest"))
        } finally { system.cancel(4202) }
    }

    @Test fun aBlockedUpdateAlertRetriesFromVerifiedCacheBeforeAnotherNetworkCheck() = runBlocking {
        val system = notifications()
        check(!posted(system)) { "An existing update notification must not be replaced by the test" }
        val github = FakeGitHub()
        val manager = manager(github)
        val sessions = sessionsBefore
        try {
            manager.backgroundCheck()
            assertTrue(postedSoon(system))
            val requests = github.paths.size
            cancelCard(system)
            // This is the state left when the fetch succeeds but permission or the channel blocks posting.
            assertTrue(prefs.edit().remove("notified_version").remove("notification_token").remove("notification_version").commit())
            val restored = manager(github)
            restored.backgroundCheck()
            assertTrue("A permitted pending update must not wait six hours for another fetch", postedSoon(system))
            assertEquals(requests, github.paths.size)
            val firstPost = system.activeNotifications.single { it.id == 4202 && it.tag == null }.postTime
            restored.backgroundCheck()
            assertEquals(firstPost, system.activeNotifications.single { it.id == 4202 && it.tag == null }.postTime)
            assertEquals(0, github.requests(".apk"))
            assertEquals(sessions, sessionsBefore)
            assertEquals(0, installerOpened.get())
        } finally { system.cancel(4202) }
    }

    @Test fun cachedAlertRecoveryProtectsInstallerPromptsAndReplacedMetadata() = runBlocking {
        val system = notifications()
        check(!posted(system)) { "An existing update notification must not be replaced by the test" }
        val github = FakeGitHub()
        val manager = manager(github)
        try {
            manager.backgroundCheck()
            cancelCard(system)
            assertTrue(prefs.edit().remove("notified_version").putInt("pending_session_id", 12345).commit())
            val prompt = NotificationCompat.Builder(app, UpdateManager.CHANNEL).setSmallIcon(R.drawable.ic_beacon_notification).setContentTitle("Synthetic installer confirmation").build()
            system.notify(4202, prompt)
            withTimeout(5_000) { while (!posted(system)) kotlinx.coroutines.delay(25) }
            val requests = github.paths.size
            manager.backgroundCheck()
            assertEquals("Synthetic installer confirmation", system.activeNotifications.single { it.id == 4202 }.notification.extras.getString(android.app.Notification.EXTRA_TITLE))
            assertEquals(requests, github.paths.size)
            dueAgain()
            manager.backgroundCheck()
            assertEquals("A due release check must not replace an installer confirmation", 0L, prefs.getLong("notified_version", 0))
            assertEquals("Synthetic installer confirmation", system.activeNotifications.single { it.id == 4202 }.notification.extras.getString(android.app.Notification.EXTRA_TITLE))
            val afterDue = github.paths.size
            cancelCard(system)
            val cached = requireNotNull(dev.hermes.android.core.Release.decode(prefs.getString("release", null)))
            assertTrue(prefs.edit().remove("pending_session_id").putString("release", cached.copy(sha = "d".repeat(64)).encode()).commit())
            manager(github).backgroundCheck()
            // The system lists a card a moment after notify() returns (postedSoon waits for the positive checks): look for a wrong one only after that moment, so it cannot slip past by being early.
            kotlinx.coroutines.delay(1_000)
            assertFalse("A replaced cached version must never be announced; update cards listed: ${cards(system)}", posted(system))
            assertEquals(afterDue, github.paths.size)
        } finally { system.cancel(4202) }
    }

    @Test fun anApkThatIsNotThisAppSignedByItsOwnerFailsVerificationAndLeavesNothingBehind() = runBlocking {
        val sessions = sessionsBefore
        val manager = manager(FakeGitHub())
        manager.backgroundCheck()
        assertEquals(UpdatePhase.Available, manager.state.value.phase)
        manager.startUpdate(null, appOnly = true)
        val failed = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.Failed } }
        assertEquals(UpdateFailure.Verification, failed.failure)
        assertFalse(prefs.contains("pending_file"))
        assertTrue(File(directory, "updates").listFiles().orEmpty().isEmpty())
        assertEquals(sessions, sessionsBefore)
        assertEquals(0, installerOpened.get())
    }

    /** The verified download an earlier tap kept for [version], as download() leaves it: the stand-in bytes carry exactly the size and checksum FakeGitHub announces. */
    private fun retainDownload(version: Long) {
        val name = "Beacon-$version-${sha256(apk).take(16)}.apk"
        File(File(directory, "updates").apply { mkdirs() }, name).writeBytes(apk)
        assertTrue(prefs.edit().putString("pending_file", name).putString("pending_sha", sha256(apk)).putLong("pending_size", apk.size.toLong()).putLong("pending_version", version).commit())
    }

    /** Where a run that reaches the installer ends on these stand-in bytes: Android's permission page, or with that permission the install-time check that refuses them. No session is created either way. */
    private suspend fun reachedTheInstaller(manager: UpdateManager) {
        val settled = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.NeedsPermission || it.phase == UpdatePhase.Failed } }
        if (app.packageManager.canRequestPackageInstalls()) assertEquals(UpdateFailure.Verification, settled.failure) else assertEquals(UpdatePhase.NeedsPermission, settled.phase)
    }

    @Test fun aReleaseOlderThanOneAlreadySeenIsNeitherOfferedNorKeptForTheNextStart() = runBlocking {
        val github = FakeGitHub(code = installedCode + 2, name = "99.0.2")
        val manager = manager(github)
        manager.backgroundCheck()
        assertEquals(installedCode + 2, manager.state.value.release?.version)
        // The newer release is withdrawn and an older one, with bytes never published before, takes its place.
        github.code = installedCode + 1; github.name = "99.0.1"; github.digest = "c".repeat(64); github.etag = "\"v2\""
        dueAgain()
        manager.backgroundCheck()
        assertNull(manager.state.value.release)
        assertNull(manager.state.value.failure)
        assertFalse(prefs.contains("release"))
        // A restart reads the stored release back without asking GitHub, as the install after Android's permission screen does.
        assertNull(manager(github).state.value.release)
    }

    @Test fun anUpdateTapDownloadsTheReleaseGitHubHasNowAndNotTheOneFromTheLastCheck() = runBlocking {
        val sessions = sessionsBefore
        val github = FakeGitHub()
        val manager = manager(github)
        manager.backgroundCheck()
        assertEquals(installedCode + 1, manager.state.value.release?.version)
        // GitHub moves on after that check: the offer on screen still names the older release, the tap must not.
        github.code = installedCode + 2; github.name = "99.0.1"; github.etag = "\"v2\""
        manager.startUpdate(null, appOnly = true)
        // The stand-in bytes are not an APK, so the run ends at the download's own verification, before any installer.
        val failed = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.Failed } }
        assertEquals(UpdateFailure.Verification, failed.failure)
        assertEquals(installedCode + 2, failed.release?.version)
        assertEquals(installedCode + 2, prefs.getLong("seen_code", 0))
        assertEquals(2, github.requests("/releases/latest"))
        assertEquals(1, github.requests("Beacon-99.0.1.apk"))
        assertEquals(0, github.requests("Beacon-99.0.0.apk"))
        assertFalse(prefs.contains("pending_file"))
        assertTrue(File(directory, "updates").listFiles().orEmpty().isEmpty())
        assertEquals(sessions, sessionsBefore)
        assertEquals(0, installerOpened.get())
    }

    @Test fun anUpdateTapOffersTheNewestReleasesKeptDownloadForInstallAndNeverTheOlderOne() = runBlocking {
        val sessions = sessionsBefore
        val github = FakeGitHub()
        val manager = manager(github)
        manager.backgroundCheck()
        github.code = installedCode + 2; github.name = "99.0.1"; github.etag = "\"v2\""
        retainDownload(installedCode + 2)
        manager.startUpdate(null, appOnly = true)
        reachedTheInstaller(manager)
        assertEquals(installedCode + 2, manager.state.value.release?.version)
        assertEquals(2, github.requests("/releases/latest"))
        assertEquals(0, github.requests(".apk"))
        assertEquals(sessions, sessionsBefore)
    }

    private fun keptReleaseInstallsWithoutAskingGitHub(start: (UpdateManager) -> Unit) = runBlocking {
        val sessions = sessionsBefore
        val github = FakeGitHub()
        val manager = manager(github)
        manager.backgroundCheck()
        retainDownload(installedCode + 1)
        assertTrue(prefs.edit().putString("after_permission", "app").commit())
        val asked = github.paths.size
        start(manager)
        reachedTheInstaller(manager)
        // Not even the release check: the stored release and its kept download are what installs.
        assertEquals(asked, github.paths.size)
        assertEquals(installedCode + 1, manager.state.value.release?.version)
        assertEquals(sessions, sessionsBefore)
    }

    @Test fun comingBackFromAndroidsPermissionPageInstallsTheKeptReleaseWithoutAskingGitHub() {
        // The driver runs the suite with Install unknown apps allowed; a skip here would leave the permission-return path unguarded.
        check(app.packageManager.canRequestPackageInstalls()) { "Allow Install unknown apps for the isolated debug test installation" }
        keptReleaseInstallsWithoutAskingGitHub { it.resume(null) }
    }

    /**
     * 279, owner 22 Dec 2026, the whole signed-out journey on the real manager: the tap is answered with "Connect to Hermes to
     * update both" and downloads nothing, and the quiet app-only choice then runs the same update as far as these stand-in bytes go.
     */
    @Test fun withNoHermesTheTapSaysConnectToHermesAndTheAppOnlyChoiceStillReachesTheInstaller() = runBlocking {
        check(app.packageManager.canRequestPackageInstalls()) { "Allow Install unknown apps for the isolated debug test installation" }
        val sessions = sessionsBefore
        val github = FakeGitHub()
        val manager = manager(github)
        manager.backgroundCheck()
        manager.startUpdate(null)
        val refused = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.Failed } }
        assertEquals(UpdateFailure.NoHermes, refused.failure)
        assertEquals("a refusal downloads nothing", 0, github.requests(".apk"))
        assertEquals("no install is opened for it", sessions, sessionsBefore)
        manager.startUpdate(null, pluginAbsent = true, appOnly = true)
        val answered = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.Failed && it.failure != UpdateFailure.NoHermes } }
        assertEquals("the app-only choice downloads and is checked like any other", UpdateFailure.Verification, answered.failure)
        assertEquals(1, github.requests(".apk"))
    }

    /**
     * 279, Root 22 Dec 2026: with Install unknown apps off, the tap says so and opens Android's own page; it spends no download and
     * is never reported as a download failure. The rest of the suite runs with the permission on, so this one runs alone with the
     * appop the driver set: flipping that appop from inside the process makes Android kill the process the test runs in.
     */
    @Test fun withInstallUnknownAppsOffTheTapSaysSoAndOpensAndroidsPageInsteadOfDownloading() = runBlocking {
        assumeTrue("Run this alone with Install unknown apps off for the isolated debug test installation", !app.packageManager.canRequestPackageInstalls())
        val sessions = sessionsBefore
        val github = FakeGitHub()
        val manager = manager(github)
        manager.backgroundCheck()
        retainDownload(installedCode + 1)
        val opened = installerOpened.get()
        manager.startUpdate(null, appOnly = true)
        val waiting = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.NeedsPermission } }
        assertNull("the missing permission is asked for, not reported as a failure", waiting.failure)
        assertEquals("the return from Android's page still installs the app alone", "app", prefs.getString("after_permission", null))
        assertEquals("no byte of the release is downloaded", 0, github.requests(".apk"))
        assertEquals("Android's install window is not reached before the owner allows it", sessions, sessionsBefore)
        assertTrue(
            "the owner is sent to Android's page or told by a notice",
            installerOpened.get() > opened ||
                target.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == 4202 },
        )
    }

    /**
     * 279: on a phone whose Install unknown apps is off, the app-only tap asks for it before Android spends a byte, so a refusal
     * costs no data. A kept download (the test above) cannot show this: it is already on disk before the tap.
     */
    @Test fun theAppOnlyTapAsksForThePermissionBeforeItDownloads() = runBlocking {
        assumeTrue("Run this alone with Install unknown apps off for the isolated debug test installation", !app.packageManager.canRequestPackageInstalls())
        val github = FakeGitHub()
        val manager = manager(github)
        manager.startUpdate(null, appOnly = true)
        val settled = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.NeedsPermission || it.phase == UpdatePhase.Failed } }
        assertEquals("no byte of the release is downloaded before Android allows it", 0, github.requests(".apk"))
        assertEquals(UpdatePhase.NeedsPermission, settled.phase)
        assertNull("the missing permission is asked for, not reported as a failure", settled.failure)
        assertEquals("the return from Android's page still installs the app alone", "app", prefs.getString("after_permission", null))
    }

    /** 279: the pin is what makes the release's `.sig` mean anything, so a metadata file another key signed is refused before a byte of the APK is fetched. */
    @Test fun aReleaseSignedByAnotherKeyIsRefusedBeforeAnyDownload() = runBlocking {
        val github = FakeGitHub()
        val manager = manager(github)
        ReleaseSigner.key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public
        try {
            manager.startUpdate(null, appOnly = true)
            val refused = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.Failed } }
            assertEquals(UpdateFailure.NotSigned, refused.failure)
            assertEquals("a release Beacon's key did not sign is never downloaded", 0, github.requests(".apk"))
            assertFalse("and nothing is kept for a later tap", prefs.contains("pending_file"))
            assertEquals(0, installerOpened.get())
        } finally { ReleaseSigner.key = keys.public }
    }

    @Test fun aReplacedVersionOrAnotherSignerIsRefusedAndNeverAnnounced() = runBlocking {
        val github = FakeGitHub()
        val manager = manager(github)
        manager.backgroundCheck()
        assertEquals(UpdatePhase.Available, manager.state.value.phase)
        // The same version code with other bytes.
        github.digest = "c".repeat(64); github.etag = "\"v2\""
        dueAgain()
        manager.checkNow()
        assertEquals(UpdateFailure.CheckVerification, withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.Failed } }.failure)
        // Another signing certificate on a fresh version.
        val other = FakeGitHub(code = installedCode + 2, signer = "d".repeat(64)).also { it.etag = "\"v3\"" }
        val strict = manager(other)
        strict.checkNow()
        assertEquals(UpdateFailure.CheckVerification, withTimeout(20_000) { strict.state.first { it.phase == UpdatePhase.Failed } }.failure)
        assertEquals(installedCode + 1, prefs.getLong("seen_code", 0))
        assertEquals(0, installerOpened.get())
    }

    @Test fun previewAndCandidateBuildsNeverCheckNotifyOrInstall() = runBlocking {
        val github = FakeGitHub()
        val manager = manager(github, selfUpdates = false)
        manager.schedule()
        manager.backgroundCheck()
        manager.checkNow()
        manager.startUpdate(null)
        SystemClock.sleep(500)
        assertTrue(github.paths.isEmpty())
        assertFalse(manager.state.value.supported)
        assertEquals(0, installerOpened.get())
    }

    /**
     * 279: Hermes, as the app sees it, for the journeys after Android's install page: the plugin version route, Hermes' own install,
     * the gateway restart, and the status read a finished restart asks for. Each request joins GitHub's in one order, so a test can
     * say which of the two parts went first.
     */
    private inner class FakeHermes(private val log: MutableList<String>, private val answersVersions: Boolean = true, private val pluginMode: String = "present") : Interceptor {
        val paths = CopyOnWriteArrayList<String>()
        /** What the plugin reports before its install, and what it reports after it. */
        var before = "1.2.10"
        var after = "99.0.0"
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val path = request.url.encodedPath
            paths += path
            fun answer(status: Int, body: String = "{}") = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("canned")
                .body(body.toByteArray().toResponseBody("application/json".toMediaType())).build()
            if (!answersVersions) return answer(500, """{"detail": "Synthetic plugin read failure"}""")
            val versionMissing = pluginMode != "present" && before != after
            return when {
                path == "/api/plugins/beacon/mobile/plugin/version" -> if (versionMissing) answer(404)
                    else answer(200, JSONObject().put("running", before).put("installed", before).toString())
                path == "/api/plugins/beacon/mobile/bootstrap" -> when (pluginMode) {
                    "old" -> answer(200, JSONObject().put("contract_version", 2).put("backend", "hermes-dashboard")
                        .put("owner_id", "synthetic-owner").put("profile", "default")
                        .put("voice", JSONObject().put("available", false)).put("capabilities", JSONObject()).toString())
                    "absent" -> answer(404)
                    "error" -> answer(500, """{"detail": "Synthetic optional plugin failure"}""")
                    else -> answer(404)
                }
                path == "/api/dashboard/agent-plugins/install" -> { log += "hermes:install"; before = after; answer(200, """{"ok": true}""") }
                path == "/api/plugins/beacon/admin/plugin/restart" -> { log += "hermes:restart"; answer(200, """{"restart_started": true, "restart_pid": 4242}""") }
                path == "/api/plugins/beacon/admin/plugin/restart/status" -> answer(200, """{"pid": 4242, "completed": true}""")
                path == "/api/status" -> answer(200, """{"gateway_running": true, "gateway_state": "running"}""")
                else -> answer(404)
            }
        }
        fun requests(suffix: String) = paths.count { it.endsWith(suffix) }
    }

    /** The account an update saves its decision under: the profile is deliberately not part of it. */
    private fun account(client: BeaconClient) = pluginVersionAccount(client.scope).key

    private fun hermesClient(fake: FakeHermes, owner: String = "synthetic-owner") = BeaconClient(
        AuthContext("https://plugin-update.invalid", emptyList(), owner, "default", backend = "hermes-dashboard", nativeProvider = "fixture"),
        null, persistContext = false, configureHttp = { builder -> builder.addInterceptor(fake) })

    /** The manager with Android's two answers handed in, so a test can return from the permission page without touching an appop. */
    private fun manager(github: Interceptor, installAllowed: () -> Boolean, advancedProtection: Boolean = false) =
        UpdateManager(app, GitHubReleases(OkHttpClient.Builder().addInterceptor(github).build()), true, { advancedProtection }, installAllowed)

    /**
     * 279, Root 22 Dec 2026 (Must 1): the permission is asked before anything on Hermes changes, and the return from Android's page
     * updates the plugin first and the app second, in the same process. Before this fix the return updated the app alone and never
     * said so.
     */
    @Test fun givingThePermissionInTheSameProcessUpdatesThePluginBeforeTheApp() = runBlocking {
        val log = CopyOnWriteArrayList<String>()
        val hermes = FakeHermes(log)
        val client = hermesClient(hermes)
        val github = FakeGitHub(log = log)
        var allowed = false
        val manager = manager(github, installAllowed = { allowed })
        manager.backgroundCheck()
        assertEquals(UpdatePhase.Available, manager.state.value.phase)
        val opened = installerOpened.get()
        manager.startUpdate(client)
        val waiting = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.NeedsPermission } }
        assertNull("the missing permission is asked for, not reported as a failure", waiting.failure)
        assertTrue("the owner is sent to Android's page or told by a notice", installerOpened.get() > opened || posted(notifications()))
        assertEquals("the decision names the account it was for", account(client), prefs.getString("after_permission", null))
        assertEquals("nothing on Hermes has changed yet", 0, hermes.requests("/api/dashboard/agent-plugins/install"))
        assertEquals("and no byte of the app is downloaded yet", 0, github.requests(".apk"))
        // The tap's job posts its notice after publishing NeedsPermission; a return before it closes would be dropped by startUpdate.
        val job = UpdateManager::class.java.getDeclaredField("job").apply { isAccessible = true }
        withTimeout(20_000) { while ((job.get(manager) as? kotlinx.coroutines.Job)?.isActive == true) delay(10) }
        // The owner allows installs on Android's page and comes back: the same process, the same manager.
        allowed = true
        manager.resume(client, pluginAbsent = false)
        val settled = withTimeout(30_000) { manager.state.first { it.phase == UpdatePhase.Failed } }
        assertEquals("the stand-in bytes stop at the download's own check", UpdateFailure.Verification, settled.failure)
        assertEquals("the plugin is updated", 1, hermes.requests("/api/dashboard/agent-plugins/install"))
        assertEquals("and so is the app", 1, github.requests(".apk"))
        assertTrue("the plugin goes first and the app second: $log", log.indexOf("hermes:install") in 0 until log.indexOf("github:apk"))
    }

    /**
     * 279 (Must 1, after Android killed Beacon on its page): the decision is one string on disk, so a new UpdateManager waits for
     * Hermes and then updates both. Nothing starts while Hermes has not answered, and the page offers Update meanwhile.
     */
    @Test fun aNewManagerFinishesTheUpdateOnceHermesIsBack() = runBlocking {
        val log = CopyOnWriteArrayList<String>()
        val hermes = FakeHermes(log)
        val client = hermesClient(hermes)
        val github = FakeGitHub(log = log)
        val before = manager(github, installAllowed = { false })
        before.backgroundCheck()
        before.startUpdate(client)
        withTimeout(20_000) { before.state.first { it.phase == UpdatePhase.NeedsPermission } }
        assertEquals(account(client), prefs.getString("after_permission", null))
        // Android killed Beacon on its page: the next process reads the decision from disk, without Hermes yet.
        val after = manager(github, installAllowed = { true })
        after.resume(null, pluginAbsent = false)
        assertEquals("nothing starts while Hermes has not answered", 0, hermes.paths.size)
        assertEquals("and the page offers Update", UpdatePhase.Available, after.state.value.phase)
        after.resume(client, pluginAbsent = false)
        withTimeout(30_000) { after.state.first { it.phase == UpdatePhase.Failed } }
        assertEquals(1, hermes.requests("/api/dashboard/agent-plugins/install"))
        assertTrue("both parts, the plugin first: $log", log.indexOf("hermes:install") in 0 until log.indexOf("github:apk"))
    }

    /**
     * 279 (Must 2): with no app release there is nothing to install, so a Hermes restart the phone is waiting to do never asks
     * Android for the install permission and never opens its page. Before this fix that page was opened even here, and it could
     * not help.
     */
    @Test fun aHermesRestartWithoutAnAppReleaseNeverAsksForTheInstallPermission() = runBlocking {
        val log = CopyOnWriteArrayList<String>()
        val hermes = FakeHermes(log)
        hermes.before = "99.0.0"
        val client = hermesClient(hermes)
        val github = FakeGitHub(code = installedCode) // this app is the newest release: there is no app release to install
        val manager = manager(github, installAllowed = { false })
        manager.backgroundCheck()
        assertNull(manager.state.value.release)
        assertTrue(prefs.edit().putBoolean("plugin_restart_" + client.scope.copy(session = "").key, true).commit())
        val opened = installerOpened.get()
        manager.startUpdate(client)
        // The old code opens Android's page before asking Hermes; the new code asks Hermes for the restart and needs no page.
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (manager.state.value.phase != UpdatePhase.NeedsPermission && hermes.requests("/api/plugins/beacon/mobile/plugin/version") == 0 &&
            SystemClock.elapsedRealtime() < deadline) delay(20)
        assertTrue("Android's page is not opened for a restart without an app release: phase=${manager.state.value.phase}", manager.state.value.phase != UpdatePhase.NeedsPermission)
        assertTrue("the tap asks Hermes for the restart", hermes.requests("/api/plugins/beacon/mobile/plugin/version") > 0)
        // The tap's job can finish before a collector subscribes, so Hermes' own record says when the tap got as far as the check.
        withTimeout(30_000) { manager.state.first { it.phase == UpdatePhase.Idle && it.plugin.status == PluginStatus.Updated } }
        assertEquals("the restart Hermes was waiting to do went ahead", 1, hermes.requests("/api/plugins/beacon/admin/plugin/restart"))
        assertNull("Android's page is not opened for it", prefs.getString("after_permission", null))
        assertEquals("nor reached", opened, installerOpened.get())
        assertEquals("and no app byte is downloaded", 0, github.requests(".apk"))
    }

    /**
     * 279 (Must 3): a plugin check Hermes never answered is not a plugin that needs nothing. The tap says "Connect to Hermes to
     * update both" and downloads nothing, instead of installing the app alone and silently.
     */
    @Test fun aPluginCheckHermesNeverAnsweredStopsTheAppToo() = runBlocking {
        val log = CopyOnWriteArrayList<String>()
        val client = hermesClient(FakeHermes(log, answersVersions = false))
        val github = FakeGitHub(log = log)
        val manager = manager(github, installAllowed = { true })
        manager.backgroundCheck()
        val opened = installerOpened.get()
        manager.startUpdate(client)
        val failed = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.Failed } }
        assertEquals(UpdateFailure.NoHermes, failed.failure)
        assertEquals("the app does not install alone", 0, github.requests(".apk"))
        assertEquals("and nothing is opened on the phone", opened, installerOpened.get())
    }

    /**
     * 279 (Must 1, the account guard): a decision saved for one Hermes account starts nothing on another, so an update asked for on
     * one account never changes another one's plugin.
     */
    @Test fun aDecisionSavedForOneAccountDoesNotStartOnAnother() = runBlocking {
        val log = CopyOnWriteArrayList<String>()
        val hermes = FakeHermes(log)
        val first = hermesClient(hermes)
        val github = FakeGitHub(log = log)
        val before = manager(github, installAllowed = { false })
        before.backgroundCheck()
        before.startUpdate(first)
        withTimeout(20_000) { before.state.first { it.phase == UpdatePhase.NeedsPermission } }
        val saved = prefs.getString("after_permission", null)
        assertEquals(account(first), saved)
        val after = manager(github, installAllowed = { true })
        after.resume(hermesClient(hermes, owner = "another-owner"), pluginAbsent = false)
        assertEquals("nothing runs for the account that did not ask", 0, hermes.paths.size)
        assertEquals("the page offers Update", UpdatePhase.Available, after.state.value.phase)
        assertEquals("and the decision stays with the account that made it", saved, prefs.getString("after_permission", null))
    }

    /**
     * 279 (Must 4): with Advanced Protection on, Android's install page cannot allow anything, so the mode is named before that page
     * is opened. Turning it off and coming back offers Update again rather than a failure that can never clear.
     */
    @Test fun advancedProtectionIsSaidInsteadOfAPageThatCannotAllowIt() = runBlocking {
        val log = CopyOnWriteArrayList<String>()
        val client = hermesClient(FakeHermes(log))
        val github = FakeGitHub(log = log)
        val manager = manager(github, installAllowed = { false }, advancedProtection = true)
        manager.backgroundCheck()
        val opened = installerOpened.get()
        manager.startUpdate(client)
        val failed = withTimeout(20_000) { manager.state.first { it.phase == UpdatePhase.Failed } }
        assertEquals(UpdateFailure.AdvancedProtection, failed.failure)
        assertNull("Android's page is not opened for it", prefs.getString("after_permission", null))
        assertEquals("nor reached", opened, installerOpened.get())
        assertEquals("and nothing on Hermes changed", 0, log.size)
        manager.resume(null, pluginAbsent = false)
        assertNull("the page offers Update again once the mode is off", manager.state.value.failure)
    }

    /** Audit 189: Android's question waited in a notice; once that was swiped away, the page said "Installing…" with no button. */
    @Test fun aQuestionLeftInItsNoticeOpensWhenBeaconIsBack() = runBlocking {
        val before = sessionIds()
        val shade = notifications()
        try {
            val session = target.packageManager.packageInstaller.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
            val manager = UpdateManager(app, GitHubReleases(OkHttpClient.Builder().addInterceptor(FakeGitHub()).build()), true, { false }, { true }, { false })
            assertTrue(prefs.edit().putInt("pending_session_id", session).commit())
            manager.handleInstallResult(Intent().putExtra(PackageInstaller.EXTRA_SESSION_ID, session)
                .putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION).putExtra(Intent.EXTRA_INTENT, Intent("dev.hermes.android.test.INSTALL_QUESTION")))
            withTimeout(5_000) { while (!posted(shade)) delay(25) }
            assertEquals("nothing opens over another app", 0, installerOpened.get())
            cancelCard(shade)
            manager.resume(null)
            assertEquals(1, installerOpened.get())
            manager.resume(null)
            assertEquals("asked once for each return", 1, installerOpened.get())
        } finally {
            abandonSessionsNewerThan(before)
            prefs.edit().remove("pending_session_id").commit()
        }
    }

    /** 279, audit Should D: a return whose saved decision is still waiting for Hermes still checks for updates. */
    @Test fun aWaitingReturnStillChecksForUpdates() = runBlocking {
        val github = FakeGitHub()
        val manager = manager(github, installAllowed = { true })
        assertTrue(prefs.edit().putString("after_permission", "hermes:another-account").commit())
        manager.resume(null, pluginAbsent = false)
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (github.requests("/releases/latest") == 0 && SystemClock.elapsedRealtime() < deadline) delay(25)
        assertEquals("a waiting return still asks GitHub whether an update is due", 1, github.requests("/releases/latest"))
    }

    /** 279 (Must B): a Hermes that answers the version route 404 because it has no Beacon gets no plugin install unasked. */
    @Test fun aColdReturnOnAHermesWithoutBeaconSendsNoPluginInstall() = runBlocking {
        val log = CopyOnWriteArrayList<String>()
        val hermes = FakeHermes(log, pluginMode = "absent")
        val client = hermesClient(hermes)
        val github = FakeGitHub(log = log)
        val manager = manager(github, installAllowed = { true })
        manager.backgroundCheck()
        assertEquals(UpdatePhase.Available, manager.state.value.phase)
        assertTrue(prefs.edit().putString("after_permission", account(client)).commit())
        val before = sessionIds()
        try {
            manager.resume(client, pluginAbsent = false)
            val failed = withTimeout(30_000) { manager.state.first { it.phase == UpdatePhase.Failed } }
            assertEquals("the stand-in app bytes stop at verification", UpdateFailure.Verification, failed.failure)
            assertEquals("a Hermes without Beacon gets no plugin install unasked", 0, hermes.requests("/api/dashboard/agent-plugins/install"))
            assertEquals("the optional probe answers the version 404 once", 1, hermes.requests("/api/plugins/beacon/mobile/bootstrap"))
            assertEquals("the app still downloads alone", 1, github.requests(".apk"))
        } finally {
            abandonSessionsNewerThan(before)
        }
    }

    /** 279 (Must B): a failed optional plugin check is NoHermes and downloads nothing, never an install on a guess. */
    @Test fun aColdReturnWhenTheOptionalPluginQuestionFailsStopsWithNoHermes() = runBlocking {
        val log = CopyOnWriteArrayList<String>()
        val hermes = FakeHermes(log, pluginMode = "error")
        val client = hermesClient(hermes)
        val github = FakeGitHub(log = log)
        val manager = manager(github, installAllowed = { true })
        manager.backgroundCheck()
        assertEquals(UpdatePhase.Available, manager.state.value.phase)
        assertTrue(prefs.edit().putString("after_permission", account(client)).commit())
        val before = sessionIds()
        try {
            manager.resume(client, pluginAbsent = false)
            val failed = withTimeout(30_000) { manager.state.first { it.phase == UpdatePhase.Failed } }
            assertEquals(UpdateFailure.NoHermes, failed.failure)
            assertEquals("no plugin installs on an unanswered optional check", 0, hermes.requests("/api/dashboard/agent-plugins/install"))
            assertEquals("the optional question is asked once", 1, hermes.requests("/api/plugins/beacon/mobile/bootstrap"))
            assertEquals("nothing of the app is downloaded", 0, github.requests(".apk"))
        } finally {
            abandonSessionsNewerThan(before)
        }
    }

    /** 279 (Must B): an old plugin still updates when the optional bootstrap says Beacon is there after the version 404. */
    @Test fun aColdReturnOnAnOldPluginStillUpdatesItAfterThe404() = runBlocking {
        val log = CopyOnWriteArrayList<String>()
        val hermes = FakeHermes(log, pluginMode = "old")
        val client = hermesClient(hermes)
        val github = FakeGitHub(log = log)
        val manager = manager(github, installAllowed = { true })
        manager.backgroundCheck()
        assertEquals(UpdatePhase.Available, manager.state.value.phase)
        assertTrue(prefs.edit().putString("after_permission", account(client)).commit())
        val before = sessionIds()
        try {
            manager.resume(client, pluginAbsent = false)
            val failed = withTimeout(30_000) { manager.state.first { it.phase == UpdatePhase.Failed } }
            assertEquals("the stand-in app bytes stop at verification", UpdateFailure.Verification, failed.failure)
            assertEquals("the old plugin installs", 1, hermes.requests("/api/dashboard/agent-plugins/install"))
            assertEquals("the optional question follows the 404", 1, hermes.requests("/api/plugins/beacon/mobile/bootstrap"))
            val versionAt = hermes.paths.indexOf("/api/plugins/beacon/mobile/plugin/version")
            val bootstrapAt = hermes.paths.indexOf("/api/plugins/beacon/mobile/bootstrap")
            assertTrue("the version request comes before the optional probe: ${hermes.paths}", versionAt >= 0 && versionAt < bootstrapAt)
            assertEquals("the app downloads after the old plugin updates", 1, github.requests(".apk"))
        } finally {
            abandonSessionsNewerThan(before)
        }
    }

    /** 279 (Must A): a cold tap before Hermes' bootstrap answers still carries the connected client, not NoHermes. */
    @Test fun aColdNotificationTapWithALateHermesDoesNotEndInNoHermes() = runBlocking {
        // Keep the app-wide preference DataStore on the real installation before the isolated fixture model reads it.
        target.applicationContext.preferences.data.first()
        val log = CopyOnWriteArrayList<String>()
        val hermes = FakeHermes(log)
        val client = hermesClient(hermes)
        val github = FakeGitHub(log = log)
        val updates = UpdateManager(app, GitHubReleases(OkHttpClient.Builder().addInterceptor(github).build()), true,
            advancedProtection = { false }, installAllowed = { true })
        val token = "a".repeat(32)
        assertTrue(prefs.edit().putString("notification_token", token).putLong("notification_version", installedCode + 1).commit())
        replaceUpdates(app, updates)
        val store = ViewModelStore()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val model = ViewModelProvider(store, viewModelFactory {
                initializer { BeaconViewModel(app, SavedStateHandle()) }
            })[BeaconViewModel::class.java]
            setColdTapUi(model)
            BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(model, client)
            model.downloadAppUpdate(token)
        }
        try {
            val failed = withTimeout(30_000) { updates.state.first { it.phase == UpdatePhase.Failed } }
            assertTrue("a cold tap with a late Hermes must not end in NoHermes: ${failed.failure}", failed.failure != UpdateFailure.NoHermes)
            assertTrue("the plugin check is reached with the connected client", hermes.requests("/api/plugins/beacon/mobile/plugin/version") > 0)
            assertEquals("the plugin updates before the app download", 1, hermes.requests("/api/dashboard/agent-plugins/install"))
            assertEquals("the stand-in app bytes stop at verification", UpdateFailure.Verification, failed.failure)
        } finally {
            instrumentation.runOnMainSync { store.clear() }
        }
    }
}

/** Point the isolated app's lazy UpdateManager at this test's manager, without a real GitHub client. */
internal fun replaceUpdates(beaconApp: BeaconApplication, manager: UpdateManager) {
    val field = BeaconApplication::class.java.getDeclaredField("updates\$delegate").apply { isAccessible = true }
    val delegate = field.get(beaconApp)
    val replaced = runCatching {
        field.set(beaconApp, object : Lazy<UpdateManager> {
            override val value: UpdateManager get() = manager
            override fun isInitialized(): Boolean = true
        })
    }.isSuccess
    if (!replaced) {
        val value = delegate.javaClass.getDeclaredField("_value").apply { isAccessible = true }
        value.set(delegate, manager)
    }
    check(beaconApp.updates === manager) { "The fixture UpdateManager was not installed" }
}
