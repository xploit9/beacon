package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeBoardCard
import dev.hermes.android.data.NativeBoardChoice
import dev.hermes.android.data.NativeBoards
import dev.hermes.android.data.NativeOperationPolicy
import dev.hermes.android.data.nativeBoardCard
import dev.hermes.android.data.nativeBoardChoices
import dev.hermes.android.data.nativeTriageOutcome
import dev.hermes.android.data.sanitizePrivateScreenValue
import dev.hermes.android.data.screenReadCacheable
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Lists batch 5: project hub, Kanban gestures/detail, chat mute UI helpers and thumbnail cache keys. */
class Batch5ListsJvmTest {
    @Test fun kanbanDetailRoutesAreAllowedOnlyForTheirMethods() {
        assertTrue(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/log", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/comments", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/specify", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/decompose", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/plugins/kanban/runs/42/terminate", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/log", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/comments", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/specify", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/decompose", "PUT"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/runs/0/terminate", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/runs/42/terminate", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/runs/abc/terminate", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/log/extra", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/comments/extra", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/tasks/t_1/reclaim", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/kanban/runs/42/terminate/x", "POST"))
    }

    @Test fun kanbanDetailRequestsCarryBoardAndParseResponses() = runBlocking<Unit> {
        val sent = mutableListOf<Request>()
        var reply = JSONObject()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), owner = "owner", profile = "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                sent += chain.request()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(reply.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val boards = NativeBoards(client)
        reply = json(
            "task" to json("id" to "t_1", "title" to "Pack the bags", "body" to "Two bags", "status" to "running", "assignee" to "default",
                "priority" to 2, "latest_summary" to "Almost done", "result" to "Packed", "project_id" to "p_project_a", "session_id" to "chat-a"),
            "comments" to JSONArray(listOf(json("id" to 7, "task_id" to "t_1", "author" to "owner", "body" to "First comment", "created_at" to 1_700_000_000))),
            "runs" to JSONArray(listOf(
                json("id" to 41, "profile" to "default", "started_at" to 1_700_000_000, "ended_at" to 1_700_000_100),
                json("id" to 42, "profile" to "default", "started_at" to 1_700_000_200, "ended_at" to JSONObject.NULL),
            )),
        )
        val detail = boards.taskDetail("default", "t_1")
        assertEquals("t_1", detail.task.id)
        assertEquals("running", detail.task.status)
        assertEquals("p_project_a", detail.task.projectId)
        assertEquals("chat-a", detail.task.sessionId)
        assertEquals("Packed", detail.result)
        assertEquals("First comment", detail.comments.single().body)
        assertEquals("owner", detail.comments.single().author)
        assertEquals(listOf(41L, 42L), detail.runs.map { it.id })
        assertFalse(detail.runs.first().active)
        assertEquals(42L, detail.activeRun!!.id)
        val detailRequest = sent.last()
        assertEquals("/api/plugins/kanban/tasks/t_1", detailRequest.url.encodedPath)
        assertEquals("GET", detailRequest.method)
        assertEquals("default", detailRequest.url.queryParameter("board"))

        reply = json("exists" to true, "content" to "worker line")
        val log = boards.log("default", "t_1", tail = 2048)
        assertTrue(log.exists)
        assertEquals("worker line", log.content)
        assertEquals("/api/plugins/kanban/tasks/t_1/log", sent.last().url.encodedPath)
        assertEquals("GET", sent.last().method)
        assertEquals("2048", sent.last().url.queryParameter("tail"))
        assertEquals("default", sent.last().url.queryParameter("board"))

        reply = json("ok" to true)
        assertTrue(boards.addComment("default", "t_1", "  Looks good  "))
        val commentRequest = sent.last()
        assertEquals("/api/plugins/kanban/tasks/t_1/comments", commentRequest.url.encodedPath)
        assertEquals("POST", commentRequest.method)
        assertEquals("default", commentRequest.url.queryParameter("board"))
        val commentBody = JSONObject(okio.Buffer().also { commentRequest.body!!.writeTo(it) }.readUtf8())
        assertEquals(setOf("body"), commentBody.keys().asSequence().toSet())
        assertEquals("Looks good", commentBody.getString("body"))
        val beforeRefused = sent.size
        assertTrue(runCatching { boards.addComment("default", "t_1", "  ") }.isFailure)
        assertEquals(beforeRefused, sent.size)

        reply = json("ok" to true, "reason" to "")
        val specified = boards.specify("default", "t_1")
        assertTrue(specified.ok)
        assertEquals("/api/plugins/kanban/tasks/t_1/specify", sent.last().url.encodedPath)
        assertEquals("POST", sent.last().method)
        assertEquals("{}", okio.Buffer().also { sent.last().body!!.writeTo(it) }.readUtf8())

        reply = json("ok" to true, "reason" to "Split into 2 tasks")
        val decomposed = boards.decompose("default", "t_1")
        assertTrue(decomposed.ok)
        assertEquals("Split into 2 tasks", decomposed.reason)
        assertEquals("/api/plugins/kanban/tasks/t_1/decompose", sent.last().url.encodedPath)
        assertEquals("POST", sent.last().method)
        val refused = nativeTriageOutcome(json("ok" to false, "reason" to "Not enough detail"))
        assertFalse(refused.ok)
        assertEquals("Not enough detail", refused.reason)

        reply = json("ok" to true, "run_id" to 42, "task_id" to "t_1")
        val beforeTerminate = sent.size
        assertTrue(boards.terminateRun("default", 42L))
        assertEquals("/api/plugins/kanban/runs/42/terminate", sent.last().url.encodedPath)
        assertEquals("POST", sent.last().method)
        assertEquals("default", sent.last().url.queryParameter("board"))
        assertEquals("{}", okio.Buffer().also { sent.last().body!!.writeTo(it) }.readUtf8())
        assertTrue(runCatching { boards.terminateRun("default", 0L) }.isFailure)
        assertEquals(beforeTerminate + 1, sent.size)

        reply = json("ok" to true, "run_id" to 42, "task_id" to "t_1")
        boards.terminateRun("default", 42L, "Stop the worker")
        val reasonBody = JSONObject(okio.Buffer().also { sent.last().body!!.writeTo(it) }.readUtf8())
        assertEquals(setOf("reason"), reasonBody.keys().asSequence().toSet())
        assertEquals("Stop the worker", reasonBody.getString("reason"))
    }

    @Test fun kanbanDropOutcomeCoversMenuAndDragRules() {
        for (target in listOf("todo", "ready", "done", "blocked")) assertEquals(KanbanDropOutcome.RefuseRunning, kanbanDropOutcome("running", target))
        assertEquals(KanbanDropOutcome.Move, kanbanDropOutcome("todo", "ready"))
        assertEquals(KanbanDropOutcome.Confirm, kanbanDropOutcome("todo", "done"))
        assertEquals(KanbanDropOutcome.Move, kanbanDropOutcome("review", "ready"))
        assertEquals(KanbanDropOutcome.RefuseRunning, kanbanDropOutcome("todo", "running"))
        assertEquals(KanbanDropOutcome.RefuseRunning, kanbanDropOutcome("ready", "running"))
        assertEquals(KanbanDropOutcome.Move, kanbanDropOutcome("todo", "blocked"))
        assertEquals(KanbanDropOutcome.Move, kanbanDropOutcome("triage", "todo"))
        assertEquals(KanbanDropOutcome.None, kanbanDropOutcome("todo", "todo"))
        assertEquals(KanbanDropOutcome.None, kanbanDropOutcome("running", "running"))
        assertEquals(KanbanDropOutcome.None, kanbanDropOutcome("todo", "imagined"))
        assertEquals(KanbanDropOutcome.None, kanbanDropOutcome("imagined", "todo"))

        val card = nativeBoardCard(json("id" to "t_9", "title" to "Task", "status" to "todo", "project_id" to "p_project_a", "session_id" to "chat-a", "created_by" to "coder"))
        assertEquals("p_project_a", card.projectId)
        assertEquals("chat-a", card.sessionId)
        assertEquals("coder", card.createdBy)
        val choices = nativeBoardChoices(json(
            "boards" to JSONArray(listOf(json("slug" to "work", "name" to "Work", "project_id" to "p_project_a", "counts" to json("todo" to 2, "done" to 0)))),
            "current" to "work",
        ))
        assertEquals("p_project_a", choices.first.single().projectId)
        assertEquals(mapOf("todo" to 2), choices.first.single().counts)
        assertEquals("work", choices.second)
    }

    @Test fun projectHubJoinsBoardsTasksAndFolders() {
        val project = json("id" to "p_1", "board_slug" to "work", "folders" to JSONArray().put(json("path" to "C:/Work/Project")).put(json("path" to "/home/owner/repo")))
        val cardsWork = listOf(
            NativeBoardCard("t_1", "Explicit", "", "todo", "", 0, projectId = "p_1"),
            NativeBoardCard("t_2", "Inherited", "", "ready", "", 0),
            NativeBoardCard("t_3", "Other project", "", "todo", "", 0, projectId = "p_2"),
        )
        val cardsShared = listOf(
            NativeBoardCard("t_4", "Explicit on shared", "", "done", "", 0, projectId = "p_1"),
            NativeBoardCard("t_5", "No project", "", "todo", "", 0),
            NativeBoardCard("t_1", "Duplicate", "", "todo", "", 0, projectId = "p_1"),
        )
        val boards = listOf(
            ProjectBoardCards(NativeBoardChoice("work", "Work", projectId = "p_1"), cardsWork),
            ProjectBoardCards(NativeBoardChoice("shared", "Shared"), cardsShared),
            ProjectBoardCards(NativeBoardChoice("other", "Other", projectId = "p_2"), listOf(
                NativeBoardCard("t_7", "Unscoped", "", "todo", "", 0),
                NativeBoardCard("t_8", "Explicit on another board", "", "todo", "", 0, projectId = "p_1"),
            )),
        )
        val rows = projectTaskRows("p_1", boards)
        assertEquals(listOf("t_1", "t_2", "t_4", "t_8"), rows.map { it.card.id })
        assertEquals(listOf("work", "work", "shared", "other"), rows.map { it.board })
        assertTrue(projectTaskRows("", boards).isEmpty())

        val jobs = listOf(
            json("id" to "j_1", "workdir" to "C:\\WORK\\project\\sub"),
            json("id" to "j_2", "workdir" to "c:/work/project"),
            json("id" to "j_3", "workdir" to "C:/work/project2"),
            json("id" to "j_4", "workdir" to "/home/owner/repo/tools"),
            json("id" to "j_5", "workdir" to "/home/owner/repository"),
            json("id" to "j_6", "workdir" to ""),
            json("id" to "j_7"),
            json("id" to "j_8", "workdir" to "/HOME/owner/repo"),
        )
        assertEquals(listOf("j_1", "j_2", "j_4"), projectSchedules(project, jobs).map { it.get("id") })
        assertTrue(folderContainsPath("C:/", "C:/anything/here"))
        assertTrue(folderContainsPath("C:\\Work\\Project\\", "c:/work/project/sub/file"))
        assertFalse(folderContainsPath("C:/work", ""))
        assertFalse(folderContainsPath("", "C:/x"))
        assertTrue(folderContainsPath("\\\\Server\\Share", "//server/share/Sub"))
        assertFalse(folderContainsPath("//server/share", "//server/share2/Sub"))
        assertFalse(folderContainsPath("/home/owner/repo", "/home/owner/repository"))
        assertTrue(projectSchedules(json("id" to "p_1"), jobs).isEmpty())
    }

    @Test fun conversationMuteParsingReceiptsAndDurations() {
        assertEquals("/api/plugins/beacon/mobile/chats/mute", CHAT_MUTE_PATH)
        assertEquals(listOf("1h", "8h", "until_on"), chatMuteDurations)
        val parsed = chatMutes(json("mutes" to JSONArray(listOf(
            json("conversation_id" to "chat-a", "expires_at" to 1_700_000_000),
            json("conversation_id" to "chat-b", "expires_at" to JSONObject.NULL),
            json("conversation_id" to "  "),
            json("conversation_id" to "chat-c"),
        ))))
        assertEquals(listOf("chat-a", "chat-b", "chat-c"), parsed.map { it.conversationId })
        assertEquals(1_700_000_000L, parsed[0].expiresAt)
        assertNull(parsed[1].expiresAt)
        assertTrue(chatMuteActive(null, 1_000))
        assertTrue(chatMuteActive(1_001, 1_000))
        assertFalse(chatMuteActive(1_000, 1_000))
        assertEquals("chat-a", activeChatMute(parsed, "chat-a", 1_600_000_000)!!.conversationId)
        assertEquals("chat-b", activeChatMute(parsed, "chat-b", 9_999_999_999)!!.conversationId)
        assertNull(activeChatMute(parsed, "chat-a", 9_999_999_999))
        assertNull(activeChatMute(parsed, "chat-missing", 1_000))

        val afterOn = chatMuteAfter(parsed, "chat-a", json("conversation_id" to "chat-a", "muted" to true, "expires_at" to JSONObject.NULL))
        assertNull(afterOn.single { it.conversationId == "chat-a" }.expiresAt)
        val afterOff = chatMuteAfter(afterOn, "chat-a", json("conversation_id" to "chat-a", "muted" to false))
        assertTrue(afterOff.none { it.conversationId == "chat-a" })
        assertEquals(2, afterOff.size)
        assertEquals(ChatMute("chat-d", 1_900_000_000L), chatMuteAfter(emptyList(), "chat-d", json("muted" to true, "expires_at" to 1_900_000_000)).single())
        assertEquals(parsed, chatMuteAfter(parsed, "chat-z", json("muted" to false)))
    }

    /** Row 116: the menu's first frame reads the kept list, so it must come back as it was, without a private chat's id. */
    @Test fun theMuteListIsKeptWithTheScreensButNeverAPrivateChatsRow() {
        val mutes = listOf(ChatMute("chat-a", 1_700_000_000L), ChatMute("chat-private", null), ChatMute("chat-b", null))
        val kept = chatMutesRecord(mutes)
        assertEquals(mutes, chatMutes(kept))
        assertTrue(screenReadCacheable(CHAT_MUTE_PATH, emptyMap(), "default"))
        assertEquals(listOf(mutes[0], mutes[2]), chatMutes(sanitizePrivateScreenValue(CHAT_MUTES_KEY, kept, setOf("chat-private"))))
    }

    @Test fun sameSizeThumbnailChangesWithinOneSecond() {
        val row = json("name" to "photo.png", "size" to 1024, "mtime" to 1_761_897_600.125)
        val before = fileThumbnailVersion(row)
        row.put("mtime", 1_761_897_600.625)
        assertNotEquals(before, fileThumbnailVersion(row))
    }

    @Test fun thumbnailKeysFollowListingSizeAndModifiedTime() {
        val scope = Scope("https://fixture.invalid", "owner-a", "default")
        val v1 = fileThumbnailVersion(json("name" to "photo.png", "path" to "/synthetic/photo.png", "size" to 1024, "mtime" to 1_700_000_000))
        val v2 = fileThumbnailVersion(json("name" to "photo.png", "path" to "/synthetic/photo.png", "size" to 2048, "mtime" to 1_700_000_000))
        val v3 = fileThumbnailVersion(json("name" to "photo.png", "path" to "/synthetic/photo.png", "size" to 1024, "mtime" to 1_700_000_001))
        assertEquals("1024:1700000000000", v1)
        assertNotEquals(v1, v2)
        assertNotEquals(v1, v3)
        assertEquals("0:0", fileThumbnailVersion(json("name" to "photo.png")))
        val base = fileThumbnailKey(scope, "/synthetic/photo.png", 120, 99, v1)
        assertEquals(base, fileThumbnailKey(scope, "/synthetic/photo.png", 120, 99, v1))
        assertNotEquals(base, fileThumbnailKey(scope, "/synthetic/photo.png", 120, 99, v2))
        assertNotEquals(base, fileThumbnailKey(scope, "/synthetic/photo.png", 120, 99))
        assertNotEquals(base, fileThumbnailKey(scope.copy(profile = "work"), "/synthetic/photo.png", 120, 99, v1))
        assertNotEquals(base, fileThumbnailKey(scope, "/synthetic/two.png", 120, 99, v1))
        assertNotEquals(base, fileThumbnailKey(scope, "/synthetic/photo.png", 121, 99, v1))
    }
}
