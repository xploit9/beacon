package dev.hermes.android

import android.app.Instrumentation
import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.NativePairing
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.data.ProjectionDb
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.voice.LockScreenAccess
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

class UpgradeFrom1210DeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefix = "upgrade-1210-${UUID.randomUUID()}"
    private val dbName = "hermes-projections.db"

    private data class OldRow(val scope: Scope, val kind: String, val raw: String, val protected: Boolean = true)

    private fun withV1(rows: List<OldRow>, extraRows: Int = 0, verify: suspend (BeaconApplication, File) -> Unit) = runBlocking {
        check(BuildConfig.DEBUG && target.packageName.endsWith(".debug"))
        val dbPath = File(target.cacheDir, "$prefix.db")
        var made: Context? = null
        val context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = made ?: this
            override fun getNoBackupFilesDir(): File = File(target.cacheDir, "$prefix-no-backup")
            override fun getDatabasePath(name: String): File = when (name) {
                dbName -> dbPath
                dbPath.path -> dbPath
                else -> error("Unexpected database $name")
            }
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: android.database.DatabaseErrorHandler?) =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path, factory, errorHandler)
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("$prefix-$name", mode)
        }
        // UpdateMigrationDeviceTest: attach an isolated Application without starting real push, updates or jobs.
        val app = Instrumentation.newApplication(BeaconApplication::class.java, context) as BeaconApplication
        made = app
        try {
            SQLiteDatabase.openOrCreateDatabase(dbPath, null).use { v1 ->
                // b9c1ae99e data/ProjectionDb.kt:15–16,68: Room v1 schema; no account column.
                v1.execSQL("CREATE TABLE projections (`key` TEXT NOT NULL, scope TEXT NOT NULL, encrypted BLOB NOT NULL, updated INTEGER NOT NULL, protected INTEGER NOT NULL, bytes INTEGER NOT NULL, PRIMARY KEY(`key`))")
                v1.execSQL("CREATE INDEX index_projections_scope ON projections(scope)")
                v1.execSQL("CREATE INDEX index_projections_updated ON projections(updated)")
                v1.version = 1
                val now = System.currentTimeMillis()
                for (row in rows) {
                    // b9c1ae99e data/ProjectionDb.kt:116,243–247: same key/AAD; the unchanged AppCipher only seals the literal.
                    val scopeKey = v1ScopeKey(row.scope)
                    val key = "$scopeKey:${v1Digest(row.kind)}"
                    val bytes = app.cipher.encrypt(row.raw.toByteArray(), key)
                    v1.execSQL("INSERT INTO projections VALUES (?, ?, ?, ?, ?, ?)",
                        arrayOf(key, scopeKey, bytes, now, if (row.protected) 1 else 0, bytes.size))
                }
                if (extraRows != 0) v1.execSQL("""WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i < ?)
                    INSERT INTO projections SELECT 'unknown-' || i, 'opaque', X'00', ?, 1, 1 FROM n""", arrayOf<Any>(extraRows, now))
            }
            verify(app, dbPath)
        } finally {
            val db = ProjectionCache::class.java.getDeclaredField("db").apply { isAccessible = true }.get(app.cache) as ProjectionDb
            db.close()
            SQLiteDatabase.deleteDatabase(dbPath)
        }
    }

    // b9c1ae99e core/Protocol.kt:15,24,26–28: the v1 key must not use today's scope encoder.
    private fun v1Digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun v1ScopeKey(scope: Scope) = v1Digest(if (scope.nativeProvider.isEmpty())
        listOf(scope.origin, scope.owner, scope.profile, scope.session).joinToString("\u0000")
        else JSONArray(listOf(scope.origin, scope.nativeProvider, scope.owner, scope.profile, scope.session)).toString())

    @Test(timeout = 120_000) fun emptyAndTwentyThousandRowV1OpenAndKeepUnknownKinds() = runBlocking {
        for (count in listOf(0, 20_000)) withV1(emptyList(), count) { app, path ->
            val owner = Scope("https://upgrade.example.com", "synthetic-owner", "default")
            assertEquals(emptyMap<String, String>(), app.cache.readMany(owner, listOf("draft")))
            SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READONLY).use { upgraded ->
                assertEquals(2, upgraded.version)
                upgraded.rawQuery("SELECT count(*), min(account), max(account) FROM projections", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(count, it.getInt(0))
                    if (count > 0) { assertEquals("", it.getString(1)); assertEquals("", it.getString(2)) }
                }
                upgraded.rawQuery("PRAGMA index_list(projections)", null).use { indices ->
                    val names = buildSet { while (indices.moveToNext()) add(indices.getString(1)) }
                    assertTrue(names.containsAll(setOf("index_projections_scope", "index_projections_updated", "index_projections_account")))
                }
            }
        }
    }

    @Test(timeout = 240_000) fun queuedWordsNotSentDraftAndSavedCallOpenInTheirOwnChat() {
        val fixture = NativeExperienceFixture(prefix).apply { canonicalAuthority = true }
        val owner = fixture.scope
        val a = owner.session("chat-a")
        val b = owner.session("chat-b")
        val attachmentId = "b4086200-3998-4aa0-9ac5-04c044f195af"
        val attachment = File(requireNotNull(ChatAttachmentStore.dir), "$attachmentId.${v1ScopeKey(owner.copy(profile = ""))}")
        // b9c1ae99e core/Protocol.kt:84–90,113; data/ChatAttachmentStore.kt:27–35,60–66; QueueBox.kt:43,55–57.
        val box = """{"text":"Draft with file","start":5,"end":5,"attachments":[{"id":"$attachmentId","state":"ready","scope_key":"${v1ScopeKey(a)}","name":"fixture.txt","mime":"text/plain","size":4,"staged_file":true,"inline_receipt_bytes":8}],"queue":[{"text":"First queued words","attachments":[],"model":"","provider":"","id":"first-1210","created_at":1,"state":"queued","kind":"queue","row_id":"","admission_id":"","outcome":"","submission_id":"first-1210","after_row_id":null,"admission_status":"","sent_at":0,"held":"Waiting"},{"text":"Second not sent words","attachments":[],"model":"","provider":"","id":"second-1210","created_at":2,"state":"settled","kind":"queue","row_id":"","admission_id":"","outcome":"cancelled","submission_id":"second-1210","after_row_id":null,"admission_status":"","sent_at":0}],"anchor":0,"anchor_offset":0,"anchor_id":""}"""
        // b9c1ae99e BeaconViewModel.kt:9465–9466,9480 and voice/CallTranscript.kt:29–40: call events in the session JSON.
        val call = """{"session_id":"chat-b","profile":"default","title":"Saved call chat","messages":[],"voice_transcripts":[{"call_id":"call-1210","event_id":"call-1210:user:1","session_id":"chat-b","turn_id":"1","role":"user","text":"Saved spoken question","final":true},{"call_id":"call-1210","event_id":"call-1210:assistant:1","session_id":"chat-b","turn_id":"1","role":"assistant","text":"Saved spoken answer","final":true}]}"""
        // b9c1ae99e BeaconViewModel.kt:8774,10375,13503; data/OutboxStore.kt:98; data/ThreadMarks.kt (persist).
        val records = listOf(OldRow(a, "draft", box), OldRow(b, "session", call, false),
            OldRow(owner, "selected-session", "chat-a"), OldRow(owner, "queued-outbox", """["chat-a"]"""),
            OldRow(owner, "thread-marks", """["chat-b"]"""))
        withV1(records) { app, _ ->
            for (record in records) assertEquals(record.kind, record.raw, app.cache.read(record.scope, record.kind))
            attachment.parentFile!!.mkdirs()
            check(!attachment.exists())
            attachment.writeText("seed")
            val prior = app.preferences.data.first()
            val prefs = app.getSharedPreferences("beacon_lock_screen", Context.MODE_PRIVATE)
            val authPrefs = app.getSharedPreferences("auth-private", Context.MODE_PRIVATE)
            val pairing = app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE)
            val keep = app.getSharedPreferences("keep-connected", Context.MODE_PRIVATE)
            val store = ViewModelStore()
            var opened: BeaconClient? = null
            try {
                // b9c1ae99e BeaconViewModel.kt:6346–6359,5382; voice/CallTrust.kt:97–98.
                app.preferences.edit {
                    it[stringPreferencesKey("origin")] = "" // do not reconnect except through the fixture
                    it[booleanPreferencesKey("setup_complete")] = true
                    it[stringPreferencesKey("assistant_name")] = "Fixture Beacon"
                    it[stringPreferencesKey("assistant_model")] = "fixture-model"
                    it[stringPreferencesKey("assistant_provider")] = "fixture-provider"
                    it[stringPreferencesKey("busy_send_action")] = "queue"
                }
                assertTrue(prefs.edit().putBoolean("personal_while_locked", true).commit())
                // b9c1ae99e data/NativePairing.kt:146; push/KeepConnectedService.kt:1427–1429.
                assertTrue(pairing.edit().putString("device:${v1ScopeKey(owner.copy(profile = ""))}", "linked-1210").commit())
                assertTrue(keep.edit().putBoolean("enabled", true).putString("origin", owner.origin)
                    .putString("owner", owner.owner).putString("native_provider", "fixture").commit())
                assertEquals("linked-1210", NativePairing.deviceId(app, owner))
                assertTrue(KeepConnectedService.isEnabledFor(app, owner))
                saveV1SignIn(app, authPrefs, owner)
                val restored = app.auth.read(owner.origin)
                assertEquals(owner, restored.scope())
                assertNotNull(restored.bearer)
                val client = fixture.freshClientFor(restored, app.auth)
                opened = client
                val vm = compose.runOnUiThread { ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
                compose.waitUntil(10_000) { !vm.ui.value.restoringSession && vm.preferences.value.assistantName == "Fixture Beacon" }
                assertEquals("fixture-model", vm.preferences.value.assistantModel)
                assertEquals("fixture-provider", vm.preferences.value.assistantProvider)
                assertEquals("queue", vm.preferences.value.busySendAction)
                assertTrue(LockScreenAccess.allowed(app))
                compose.runOnUiThread {
                    field("client").set(vm, client)
                    @Suppress("UNCHECKED_CAST")
                    val ui = field("_ui").get(vm) as MutableStateFlow<AppState>
                    ui.value = ui.value.copy(origin = owner.origin, owner = owner.owner, profile = owner.profile, tab = "Chat", authenticated = true, connected = true, setupWizard = false)
                    fixture.holdEveryHistoryFor = "chat-b"
                    vm.selectSession("chat-b", sendQueued = false)
                }
                try {
                    compose.waitUntil(9_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.callMessages.size == 2 }
                    assertEquals(listOf("Saved spoken question", "Saved spoken answer"), vm.chat.value.callMessages.map { it.text })
                } finally {
                    fixture.holdEveryHistoryFor = null
                    fixture.releaseHeldHistory.countDown()
                }
                compose.runOnUiThread { vm.selectSession("chat-a", sendQueued = false) }
                compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && !vm.chat.value.reading && vm.composer.value.text == "Draft with file" }
                assertEquals(listOf("first-1210", "second-1210"), vm.chat.value.queued.map { it.id })
                assertEquals(listOf(false, true), vm.chat.value.queued.map(::queueBoxSaysNotSent))
                assertEquals(5, vm.composer.value.selection.start)
                assertEquals("seed", ChatAttachmentStore.file(vm.attachments.value.single(), a)?.readText())
                fun submits() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
                assertTrue(submits().isEmpty())
                fun sentOnce(index: Int, text: String) {
                    compose.waitUntil(20_000) { submits().size > index && fixture.executingAdmission != null && fixture.activeRuntimeForTest() != null }
                    // Hermes' own @file: line follows the words of a message with a file.
                    assertEquals(text, submits()[index].string("text").substringBefore("\n@file:"))
                    fixture.endOwnTurn("chat-a", submits()[index].string("text"), "Synthetic confirmation $index")
                    compose.waitUntil(20_000) { vm.chat.value.messages.any { it.text == "Synthetic confirmation $index" } && !vm.chat.value.reading && vm.chat.value.streamId.isBlank() }
                }
                compose.runOnUiThread { assertNotNull(vm.retryQueued("first-1210")) }
                sentOnce(0, "First queued words")
                assertEquals("first-1210", submits().single().string("submission_id"))
                compose.runOnUiThread { assertNotNull(vm.retryQueued("second-1210")) }
                sentOnce(1, "Second not sent words")
                compose.runOnUiThread { vm.send() }
                sentOnce(2, "Draft with file")
                assertTrue(submits()[2].string("text").endsWith("fixture.txt`"))
                compose.runOnUiThread { vm.selectSession("chat-b", sendQueued = false) }
                compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && !vm.chat.value.reading }
                compose.runOnUiThread { vm.selectSession("chat-a") }
                compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && !vm.chat.value.reading }
                assertEquals(listOf("First queued words", "Second not sent words", "Draft with file"), submits().map { it.string("text").substringBefore("\n@file:") })
                assertTrue(submits().all { it.string("session_id") == "chat-a" || it.string("session_id") == "runtime-chat-a" })
                val saved = app.cache.read(a, "draft")?.let(Draft::decode)
                assertTrue(saved?.text.orEmpty().isEmpty())
                assertFalse(saved?.queued.orEmpty().any { it.state == "queued" || it.notSent() })
            } finally {
                compose.runOnUiThread { store.clear(); opened?.closeNative(); fixture.client.closeNative() }
                app.preferences.updateData { prior }
                target.deleteSharedPreferences("$prefix-beacon_lock_screen")
                target.deleteSharedPreferences("$prefix-auth-private")
                target.deleteSharedPreferences("$prefix-native-pairing")
                target.deleteSharedPreferences("$prefix-keep-connected")
                attachment.delete()
            }
        }
    }

    @Test(timeout = 60_000) fun v1ChoicesAndRecoveryRowsStayReadable() {
        val owner = Scope("https://upgrade.example.com", "synthetic-owner", "default")
        val account = owner.copy(profile = "")
        val chat = owner.session("chat-1210")
        val rows = listOf(
            // b9c1ae99e BeaconViewModel.kt:3430–3435,5699–5700,6661,7001–7023,8194–8212.
            OldRow(owner, "chat-preferences", """{"render_user_markdown":true,"send_key":"ctrl_enter","show_thinking":false,"auto_scroll_follow":false,"animate_background":false}"""),
            OldRow(owner, "initial-draft", """{"text":"First page words","start":0,"end":0,"attachments":[],"queue":[],"anchor":0,"anchor_offset":0,"anchor_id":""}"""),
            OldRow(owner, "beacon-draft-transfer", """{"text":"Words to carry","start":0,"end":0,"attachments":[],"queue":[],"anchor":0,"anchor_offset":0,"anchor_id":"","from":"chat-1210","transfer_id":"transfer-1210"}"""),
            OldRow(owner, "bot-mode-return", """{"origin":"https://upgrade.example.com","owner":"synthetic-owner","profile":"default","session":"chat-1210","tab":"Chat","page":"","query":"","archived":false,"threads":false}"""),
            OldRow(owner, "beacon-session", "beacon-1210"), OldRow(owner, "beacon-opening", "request:beacon-1210"),
            OldRow(owner, "new-chat-attempt", "a20fc33d-a10c-4bfd-8a1f-5bd152851000"), OldRow(owner, "new-chat-shell", "chat-1210"),
            OldRow(chat, "client-created-shell", "apart"),
            // b9c1ae99e data/OutboxStore.kt:76–85; ui/HistoryFilters.kt:190–215; data/DeletedHistory.kt:47–51.
            OldRow(owner, "offline-outbox", """["chat-1210"]"""),
            OldRow(owner, "chat-glances", """{"has_base":true,"base":1760000000000,"rows":{"chat-1210":{"s":1760000000001,"p":"Last words","r":"user","a":1760000000001}}}"""),
            OldRow(account, "chat-glance-profiles", """["default"]"""),
            OldRow(owner, "deleted-history", """{"chats":[{"session_id":"other-chat","title":"Deleted fixture chat","device_id":"linked-1210"}]}"""),
            // b9c1ae99e BeaconViewModel.kt:1308,2475–2476,9659,10948,12273,13364,13893.
            OldRow(chat, "live-turn", """{"stream_id":"stream-1210","submission_id":"submit-1210","user_row_id":"12"}""", false),
            // b9c1ae99e BeaconViewModel.kt:12342–12349; the frame is separate from its turn pointer.
            OldRow(chat, "live:stream-1210", """{"cursor":"stream-1210:1","text":"Part of the answer","reasoning":"","tools":[],"sealed":[],"sealed_at":[],"ordinal":0,"base":0,"base_prompt":"","error":"","terminal":false,"wait":"","submission_id":"submit-1210","approval":null,"clarification":null,"waiting_approvals":[],"waiting_clarifications":[]}""", false),
            OldRow(chat, "running-turn", "submit-1210", false), OldRow(chat, "stopped-turn", "admission-1210", false),
            OldRow(chat, "attachments-pending:sub:submit-1210", """{"attachments":[],"display_text":"Shown words","submission_id":"submit-1210"}""", false),
            OldRow(chat, "attachments:12", """{"attachments":[],"display_text":"Shown words","submission_id":"submit-1210"}""", false),
            OldRow(chat, "message-time:submission:submit-1210", "1760000000000", false),
            OldRow(chat, "message-time:user:12", "1760000000000", false),
            OldRow(chat, "message-time:assistant:13", "1760000000001", false),
            OldRow(chat, "read-invalidated-at", "1760000000002", false),
            OldRow(chat, "side-question", """{"question":"Side words","session_id":"side-1210","stream_id":"stream-1210","text":"Side answer","status":"Complete","cursor":"","error":""}""", false),
            // b9c1ae99e BeaconViewModel.kt:481,3295–3296,3417,14289; LearningNotes.kt:42–44; SessionPlan.kt:61–64.
            OldRow(chat, "alerts", """[{"notice_id":"alert-1210","text":"Alert words","source":"test","created_at":1760000000,"expires_at":4102444800,"verdict":"important"}]"""),
            OldRow(chat, "learning-notes", """[{"id":"note-1210","text":"Learning words","at":1760000000000,"kind":""}]"""),
            OldRow(chat, "chat-plan", """{"goal":{"title":"Plan words","status":"active","turns_used":1,"max_turns":3},"control_revision":"1"}"""),
            OldRow(owner, "schedule-form:/api/crons/create:new", """{"name":"Schedule words","prompt":"A reminder"}"""),
            OldRow(owner, "reading-checklist:fixture-doc", """{"first":true}""", false),
            OldRow(owner, "editor:fixture.txt", """{"text":"Edited words","start":2,"end":5}"""),
            // b9c1ae99e BeaconViewModel.kt:4482–4485,7485; data/ScreenCache.kt:301–302; ui/KanbanScreen.kt:268–277.
            OldRow(owner, "conversation-index", """{"sessions":[{"session_id":"chat-1210","profile":"default","title":"Pinned fixture chat","pinned":true}]}""", false),
            OldRow(owner, "kanban-draft:default", """{"new":{"id":"","key":"create-1210","title":"Board words"}}"""),
            OldRow(owner, "phone-editors", """{"scope":"${v1ScopeKey(owner)}","memory":{"target":"memory","draft":"Memory words","base":"Previous words","revision":"r1"}}"""),
            OldRow(account, "screens", """{"v":1,"e":[{"p":"default","k":"call-history","r":"","a":1760000000000,"d":{"calls":[{"id":"call-1210","conversation_id":"chat-1210","state":"completed"}]}}]}""", false),
            // b9c1ae99e BeaconViewModel.kt:13719; data/NativeBotMode.kt:338–340; agentphone/AgentPhoneLogActivity.kt:196–198.
            OldRow(owner, "profile-settings", """{"render_user_markdown":true,"send_key":"ctrl_enter"}""", false),
            OldRow(owner, "space-history:space-1210", """{"events":[{"id":"event-1210","speaker":"Synthetic assistant","text":"Space words","failed":false,"at":1760000000000}],"earlier":false}""", false),
            OldRow(owner, "agent-phone-log", """{"activity":[{"seq":1,"at":1760000000,"label":"Synthetic activity","app":"Synthetic reader","action":"Read","outcome":"done"}]}""", false),
        )
        withV1(rows) { app, _ ->
            for ((scope, expected) in rows.groupBy { it.scope }) {
                assertEquals(expected.associate { it.kind to it.raw }, app.cache.readMany(scope, expected.map { it.kind }))
            }
        }
    }

    @Test(timeout = 60_000) fun unconfirmedSendStillNamesItsExactChatAndSubmission() {
        val chat = Scope("https://upgrade.example.com", "synthetic-owner", "default", "chat-1210")
        // b9c1ae99e core/Protocol.kt:113,155–162: draft is a JSON string, not a nested object.
        val pending = """{"id":"old-pending","draft":"{\"text\":\"Unconfirmed words\",\"start\":0,\"end\":0,\"attachments\":[],\"queue\":[],\"anchor\":0,\"anchor_offset\":0,\"anchor_id\":\"\"}","state":"uncertain","created_at":3,"model":"","provider":"","queued":false,"row_id":"","admission_id":"","submission_id":"old-submission","after_row_id":"12","sent_at":4}"""
        withV1(listOf(OldRow(chat, "pending", pending))) { app, _ ->
            val actual = PendingSend.decode(chat, requireNotNull(app.cache.read(chat, "pending")))
            assertEquals(chat, actual.scope)
            assertEquals("old-submission", actual.submissionId)
            assertEquals("12", actual.afterRowId)
            assertEquals("Unconfirmed words", actual.draft.text)
            assertEquals("uncertain", actual.state)
            assertEquals(null, app.cache.read(chat.session("another-chat"), "pending"))
        }
    }

    @Test(timeout = 120_000) fun signingOutOneOldAccountLeavesTheOtherAccountsWordsAndSignIn() {
        val fixture = NativeExperienceFixture("$prefix-first", "https://upgrade-first.example.com").apply { canonicalAuthority = true }
        val first = fixture.scope
        val other = Scope("https://upgrade-other.example.com", "$prefix-other", "default", nativeProvider = "fixture")
        // b9c1ae99e core/Protocol.kt:84–90,113; data/OutboxStore.kt:84–85.
        val box = """{"text":"Other account draft","start":0,"end":0,"attachments":[],"queue":[{"text":"Other waiting words","attachments":[],"model":"","provider":"","id":"other-waiting","created_at":1,"state":"queued","kind":"queue","row_id":"","admission_id":"","outcome":"","submission_id":"other-waiting","after_row_id":null,"admission_status":"","sent_at":0}],"anchor":0,"anchor_offset":0,"anchor_id":""}"""
        val chat = other.session("chat-a")
        // b9c1ae99e BeaconViewModel.kt:3849,9331,8774: first account has its own disposable transcript of the same chat ID.
        val rows = listOf(OldRow(first, "selected-session", "chat-a"),
            OldRow(first.session("chat-a"), "session", """{"session_id":"chat-a","profile":"default","title":"First account chat","messages":[{"role":"user","text":"First account words","row_id":12}]}""", false),
            OldRow(chat, "draft", box), OldRow(other, "queued-outbox", """["chat-a"]"""))
        withV1(rows) { app, _ ->
            withSavedPhone(app, fixture, other) { vm ->
                assertEquals(first, vm.client?.scope)
                val signOut = compose.runOnUiThread { vm.logout().also { it.start() } }
                withTimeout(30_000) { signOut.join() }
                compose.waitUntil(10_000) { vm.client == null && !vm.ui.value.authenticated }
                assertTrue(app.auth.read(first.origin).owner.isBlank())
                val saved = app.auth.read(other.origin)
                assertEquals(other, saved.scope())
                assertNotNull(saved.bearer)
                val after = Draft.decodeStored(requireNotNull(app.cache.read(chat, "draft")))
                assertEquals("Other account draft", after.text)
                assertEquals("Other waiting words", after.queued.single().text)
                assertEquals("other-waiting", after.queued.single().submissionId)
                assertEquals("queued", after.queued.single().state)
                assertEquals("""["chat-a"]""", app.cache.read(other, "queued-outbox"))
                assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
            }
        }
    }

    @Test(timeout = 120_000) fun alreadyEndedOldTurnShowsBothRowsOnceWithoutResending() {
        val fixture = NativeExperienceFixture("$prefix-ended", "https://upgrade-ended.example.com").apply { canonicalAuthority = true }
        val owner = fixture.scope
        val chat = owner.session("chat-a")
        val prompt = "Synthetic old prompt"
        val reply = "Synthetic reply after the update began"
        val submission = "ended-1210"
        // b9c1ae99e core/Protocol.kt:113,155–162; BeaconViewModel.kt:10948,11064 (same submission in the marker).
        val pending = """{"id":"$submission","draft":"{\"text\":\"$prompt\",\"start\":0,\"end\":0,\"attachments\":[],\"queue\":[],\"anchor\":0,\"anchor_offset\":0,\"anchor_id\":\"\"}","state":"canonical","created_at":1760000000000,"model":"","provider":"","queued":false,"row_id":"","admission_id":"admission-1210","submission_id":"$submission","after_row_id":"11","sent_at":1760000000000}"""
        fixture.sessions.getValue("chat-a").put("messages", JSONArray("""[{"role":"user","row_id":12,"text":"$prompt","display_metadata":{"submission_id":"$submission"}},{"role":"assistant","row_id":13,"text":"$reply"}]"""))
        withV1(listOf(OldRow(owner, "selected-session", "chat-a"), OldRow(chat, "running-turn", submission, false), OldRow(chat, "pending", pending))) { app, _ ->
            assertEquals(pending, app.cache.read(chat, "pending"))
            assertEquals(submission, app.cache.read(chat, "running-turn"))
            withSavedPhone(app, fixture) { vm ->
                compose.runOnUiThread { vm.selectSession("chat-a") }
                compose.waitUntil(25_000) {
                    vm.chat.value.let { it.sessionId == "chat-a" && it.projectionReady && !it.reading && it.uncertain.isBlank() && it.messages.any { row -> row.text == reply } } &&
                        runBlocking { app.cache.read(chat, "pending") } == null
                }
                compose.runOnUiThread { vm.selectSession("chat-b") }
                compose.waitUntil(15_000) { vm.chat.value.let { it.sessionId == "chat-b" && it.projectionReady && !it.reading } }
                compose.runOnUiThread { vm.selectSession("chat-a") }
                compose.waitUntil(15_000) { vm.chat.value.let { it.sessionId == "chat-a" && it.projectionReady && !it.reading && it.messages.any { row -> row.text == reply } } }
                val shown = vm.chat.value
                assertEquals(listOf(prompt, reply), chatTimelineMessages(shown.messages, shown.queued).map { it.text }.filter { it in setOf(prompt, reply) })
                assertTrue(shown.uncertain.isBlank())
                assertFalse(shown.queued.any { it.outcome == UNCONFIRMED_OUTCOME })
                assertEquals(null, app.cache.read(chat, "pending"))
                assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" || it.string("path") == "/api/chat/start" })
            }
        }
    }

    private fun saveV1SignIn(app: BeaconApplication, prefs: android.content.SharedPreferences, owner: Scope) {
        // b9c1ae99e data/AuthStore.kt:466–483. Only synthetic credential material, read by today's store.
        val auth = """{"cookies":[],"owner":"${owner.owner}","profile":"default","csrf":"","backend":"hermes-dashboard","native_provider":"fixture","incident_admission":"incident-1210","sign_in_admission":"sign-in-1210","bearer":{"access_token":"fixture-access","refresh_token":"fixture-refresh","expires_at":4102444800,"origin":"${owner.origin}","owner":"${owner.owner}","profile":"default","provider":"fixture","issued_at":200}}"""
        assertTrue(prefs.edit().putString(v1Digest(owner.origin), Base64.getEncoder().encodeToString(app.cipher.encrypt(auth.toByteArray(), owner.origin))).commit())
    }

    private suspend fun withSavedPhone(app: BeaconApplication, fixture: NativeExperienceFixture, extra: Scope? = null, verify: suspend (BeaconViewModel) -> Unit) {
        val prior = app.preferences.data.first()
        val auth = app.getSharedPreferences("auth-private", Context.MODE_PRIVATE)
        val store = ViewModelStore()
        try {
            app.preferences.edit {
                it[stringPreferencesKey("origin")] = ""
                it[booleanPreferencesKey("setup_complete")] = true
                it[booleanPreferencesKey("setup_active")] = false
            }
            saveV1SignIn(app, auth, fixture.scope)
            if (extra != null) saveV1SignIn(app, auth, extra)
            val vm = compose.runOnUiThread {
                ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle(mapOf("tab" to "Chat"))) } })[BeaconViewModel::class.java].apply {
                    profileSwitchClientFactoryForTest = { fixture.freshClientFor(it, app.auth) }
                }
            }
            compose.waitUntil(10_000) { !vm.ui.value.restoringSession }
            compose.runOnUiThread { vm.connect(fixture.scope.origin) }
            compose.waitUntil(30_000) { vm.ui.value.authenticated && vm.ui.value.connected && !vm.ui.value.loading }
            try { verify(vm) }
            finally { compose.runOnUiThread { vm.client?.closeNative() } }
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            app.preferences.updateData { prior }
            target.deleteSharedPreferences("$prefix-auth-private")
        }
    }

    private fun field(name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Test(timeout = 60_000) fun oldVoiceDefaultMeansNewestButAnotherModelStaysPicked() = withV1(emptyList()) { app, _ ->
        val prefs = app.getSharedPreferences("voice-private", Context.MODE_PRIVATE)
        try {
            // b9c1ae99e data/VoiceKeyStore.kt:17–26,135–142: v1 has no separate explicit marker.
            assertTrue(prefs.edit().putString("provider", "gemini").putString("model.gemini", "models/gemini-3.8-live")
                .putString("voice.gemini", "Aoede").putString("personality.gemini", "warm").commit())
            val choice = VoiceKeyStore(app).settings("default")
            assertEquals("gemini", choice.provider)
            assertEquals("Aoede", choice.voice)
            assertEquals("warm", choice.personality)
            assertEquals("${'@'}automatic", choice.model)
            assertTrue(prefs.edit().putString("model.gemini", "models/gemini-2.5-flash-native-audio-preview-12-2025").commit())
            assertEquals("models/gemini-2.5-flash-native-audio-preview-12-2025", VoiceKeyStore(app).settings("default").model)
        } finally { target.deleteSharedPreferences("$prefix-voice-private") }
    }
}
