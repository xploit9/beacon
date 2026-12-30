package dev.hermes.android.voice

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections

class NativeCallTranscriptSyncTest {
    @Test(timeout = 8000) fun twoServiceLifetimesNeverReuseTheFirstDeliveryId() = runBlocking {
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ids = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            repeat(2) {
                val sync = NativeCallTranscriptSync({ path, _, body ->
                    if (path.endsWith("/events")) ids += body!!.getJSONArray("events").getJSONObject(0).getString("event_id")
                    JSONObject().put("stored", true).put("closed", true)
                }, "rejoin", worker, {})
                sync.event(dev.hermes.android.core.json("type" to "transcript", "event_id" to "rejoin:user:0", "turn_id" to "0",
                    "role" to "user", "text" to "Final words", "final" to true, "at_ms" to 100))
                assertTrue(sync.finish())
            }
            assertEquals(2, ids.distinct().size)
        } finally { worker.cancel() }
    }

    @Test(timeout=9000) fun anOfflineNetworkSampleRetainsItsIdUntilTheLinkReturns() = runBlocking {
        val worker = CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val attempts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val delivered = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val saved = CompletableDeferred<Unit>()
        val sync = NativeCallTranscriptSync({ path, _, body ->
            if (path.endsWith("/events")) {
                val event = body!!.getJSONArray("events").getJSONObject(0)
                val change = event.getInt("changes")
                if (change == 1) {
                    attempts += event.getString("event_id")
                    if (attempts.size <= 2) throw java.io.IOException("Synthetic offline interval")
                }
                delivered += change
                if (change == 1) saved.complete(Unit)
            }
            JSONObject().put("stored",true).put("closed",true)
        }, "network-recovery", worker, {})
        try {
            for (change in 0..2) {
                sync.event(networkStage(CallNetworkSample(change.toLong(),change,CallNetworkState(wifi=change!=1)))
                    .put("at_ms",change))
            }
            assertNotNull("The offline transition must arrive after recovery", withTimeoutOrNull(6000) { saved.await() })
            assertTrue(sync.finish())
            assertEquals(listOf(0,1,2), delivered.toList())
            assertEquals(1, attempts.distinct().size)
        } finally { worker.cancel() }
    }

    @Test(timeout = 23000) fun speechDiagnosticDrainSharesTheTextBudgetWithoutMarkingSavedWordsIncomplete() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val savedCaption = CompletableDeferred<Unit>()
        val attempts = java.util.concurrent.atomic.AtomicInteger(); var terminal: JSONObject? = null
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sync = NativeCallTranscriptSync({ path, _, body ->
            if (path.endsWith("events")) {
                if (body!!.getJSONArray("events").getJSONObject(0).optString("type") == "media_diagnostic") {
                    entered.complete(Unit); awaitCancellation()
                } else {
                    if (attempts.incrementAndGet() <= 2) { delay(2500); throw java.io.IOException("Synthetic text retry") }
                    savedCaption.complete(Unit)
                }
            } else terminal = JSONObject(body.toString())
            JSONObject().put("stored", true).put("closed", true).put("transcript_status", "saved")
        }, "speech-budget", worker, {})
        try {
            repeat(6) { index -> sync.event(JSONObject().put("event_id", "diagnostic-$index").put("turn_id", "speech-close")
                .put("stream", "assistant").put("type", "media_diagnostic").put("at_ms", index)) }
            withTimeout(2000) { entered.await() }
            sync.event(JSONObject().put("event_id", "caption").put("turn_id", "1").put("type", "transcript")
                .put("role", "assistant").put("text", "Saved fixture words").put("final", true).put("at_ms", 7))
            val started = System.nanoTime()
            assertTrue(withTimeout(20000) { sync.finish() })
            val elapsed = (System.nanoTime() - started) / 1_000_000
            assertTrue("Use the existing shared drain deadline: $elapsed ms", elapsed in 14000..18500)
            assertTrue(savedCaption.isCompleted); assertFalse(terminal!!.getBoolean("incomplete"))
        } finally { worker.cancel() }
    }

    @Test(timeout = 8000) fun hangupDrainsSpeechFailureWithoutBlockingTheFinalCaption() = runBlocking {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val caption = CompletableDeferred<Unit>()
        val diagnostic = CompletableDeferred<Unit>(); var terminal: JSONObject? = null
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sync = NativeCallTranscriptSync({ path, _, body ->
            if (path.endsWith("events")) {
                if (body!!.getJSONArray("events").getJSONObject(0).optString("type") == "media_diagnostic") {
                    entered.complete(Unit); release.await(); diagnostic.complete(Unit)
                } else caption.complete(Unit)
            } else terminal = JSONObject(body.toString())
            JSONObject().put("stored", true).put("closed", true).put("transcript_status", "saved")
        }, "speech-drain", worker, {})
        try {
            sync.event(JSONObject().put("event_id", "diagnostic").put("turn_id", "speech-close")
                .put("stream", "assistant").put("type", "media_diagnostic").put("stage", "provider_error").put("at_ms", 1))
            withTimeout(2000) { entered.await() }
            sync.event(JSONObject().put("event_id", "caption").put("turn_id", "1").put("type", "transcript")
                .put("role", "assistant").put("text", "Fixture answer").put("final", true).put("at_ms", 2))
            val closing = async { sync.finish() }
            withTimeout(2000) { caption.await() }; delay(100)
            assertFalse("Finalization must not overtake the accepted speech failure", closing.isCompleted)
            assertNull(terminal)
            release.complete(Unit)
            assertTrue(withTimeout(2000) { closing.await() }); assertTrue(diagnostic.isCompleted)
            assertFalse(terminal!!.getBoolean("incomplete"))
        } finally { release.complete(Unit); worker.cancel() }
    }

    @Test(timeout = 8000) fun lostSpeechFailureDoesNotMakeSavedWordsIncomplete() = runBlocking {
        val entered = CompletableDeferred<Unit>(); var terminal: JSONObject? = null
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sync = NativeCallTranscriptSync({ path, _, body ->
            if (path.endsWith("events") && body!!.getJSONArray("events").getJSONObject(0).optString("type") == "media_diagnostic") {
                attempts.incrementAndGet(); entered.complete(Unit); throw java.io.IOException("Synthetic lost diagnostic")
            }
            if (path.endsWith("finalize")) terminal = JSONObject(body.toString())
            JSONObject().put("stored", true).put("closed", true).put("transcript_status", "saved")
        }, "speech-lost", worker, {})
        try {
            sync.event(JSONObject().put("event_id", "diagnostic").put("turn_id", "speech-close")
                .put("stream", "assistant").put("type", "media_diagnostic").put("at_ms", 1))
            withTimeout(2000) { entered.await() }
            sync.event(JSONObject().put("event_id", "caption").put("turn_id", "1").put("type", "transcript")
                .put("role", "assistant").put("text", "Saved fixture words").put("final", true).put("at_ms", 2))
            assertTrue(withTimeout(3000) { sync.finish() })
            assertEquals(2, attempts.get()); assertFalse(terminal!!.getBoolean("incomplete"))
        } finally { worker.cancel() }
    }

    @Test fun aTransientCaptionUploadFailureRetriesTheSameEventBeforeFinalizing()=runBlocking {
        val attempts=mutableListOf<String>();var terminal:JSONObject?=null
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("events")) {
                attempts.add(body.toString())
                if(attempts.size<=2) throw java.io.IOException("Synthetic temporary disconnect")
            } else terminal=JSONObject(body.toString())
            JSONObject().put("stored",true).put("closed",true).put("transcript_status","saved")
        },"retry-caption",worker,{})
        try {
            sync.event(JSONObject().put("event_id","caption").put("turn_id","1").put("type","transcript")
                .put("role","user").put("text","Fixture words").put("final",true).put("at_ms",1))
            assertTrue(sync.finish())
            assertEquals(3,attempts.size);assertEquals(1,attempts.toSet().size)
            assertFalse(terminal!!.getBoolean("incomplete"))
        } finally { worker.cancel() }
    }

    @Test fun stalledDiagnosticsCannotDelaySavingTheFinalCaption()=runBlocking {
        val entered=CompletableDeferred<Unit>()
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("events")&&body!!.getJSONArray("events").getJSONObject(0).optString("type")=="media_diagnostic") {
                entered.complete(Unit);awaitCancellation()
            }
            JSONObject().put("stored",true).put("closed",true).put("transcript_status","saved")
        },"stalled-diagnostics",worker,{})
        try {
            sync.event(JSONObject().put("event_id","telemetry").put("turn_id","1").put("type","media_diagnostic").put("at_ms",1))
            entered.await()
            sync.event(JSONObject().put("event_id","caption").put("turn_id","1").put("type","transcript")
                .put("role","assistant").put("text","Fixture answer").put("final",true).put("at_ms",2))
            assertTrue(withTimeout(3000) { sync.finish() })
        } finally { worker.cancel() }
    }
    @Test fun cleanupReadsTheOwnedReceiptWhenTheCloseResponseWasLost()=runBlocking {
        val methods=mutableListOf<String>()
        assertTrue(confirmHostCallCleanup { method ->
            methods.add(method)
            if(method=="DELETE") throw java.io.IOException("Synthetic lost close receipt")
            JSONObject().put("closed",true)
        })
        assertEquals(listOf("DELETE","GET"),methods)
    }

    @Test fun cleanupDoesNotClaimAnActiveOrInaccessibleHostCallHasClosed()=runBlocking {
        assertFalse(confirmHostCallCleanup { method ->
            if(method=="DELETE") throw java.io.IOException("Synthetic offline host")
            JSONObject().put("closed",false).put("status","active")
        })
        assertFalse(confirmHostCallCleanup { throw dev.hermes.android.data.ApiFailure(403,"Synthetic foreign call",plugin=true) })
    }
    @Test fun lostMediaDiagnosticsDoNotClaimThatSavedWordsAreMissing()=runBlocking {
        var terminal:JSONObject?=null
        val statuses=Collections.synchronizedList(mutableListOf<String>())
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("events")&&body!!.getJSONArray("events").getJSONObject(0).optString("type")=="media_diagnostic")
                throw java.io.IOException("Synthetic diagnostic receipt lost")
            if(path.endsWith("finalize")) terminal=JSONObject(body.toString())
            JSONObject().put("stored",true).put("closed",true).put("transcript_status","saved")
        },"diagnostics",worker,{statuses.add(it)})
        try {
            sync.event(JSONObject().put("event_id","words").put("turn_id","1").put("type","transcript")
                .put("role","assistant").put("text","Saved fixture words").put("final",true).put("at_ms",1))
            sync.event(JSONObject().put("event_id","telemetry").put("turn_id","1").put("type","media_diagnostic").put("at_ms",2))
            assertTrue(sync.finish())
            assertFalse(terminal!!.getBoolean("incomplete"))
            assertFalse(statuses.contains("partial"))
            assertEquals("saved",statuses.last())
        } finally { worker.cancel() }
    }
    @Test fun neverConnectedFailureFinalizesAnEmptyArchiveAndRetriesTheSameSafeFlag()=runBlocking {
        val attempts=mutableListOf<String>()
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            assertTrue(path.endsWith("finalize"));attempts.add(body.toString())
            if(attempts.size==1) throw java.io.IOException("Synthetic lost receipt")
            JSONObject().put("closed",true).put("transcript_status","saved").put("failed",true)
        },"never-connected",worker,{})
        try {
            assertTrue(sync.finish(failed=true))
            assertTrue(sync.finish()) // A late normal cleanup cannot replace the first terminal disposition.
            assertEquals(2,attempts.size);assertEquals(attempts.first(),attempts.last())
            val receipt=JSONObject(attempts.first())
            assertTrue(receipt.optBoolean("failed"));assertFalse(receipt.getBoolean("incomplete"))
            assertEquals(setOf("failed","incomplete"),receipt.keys().asSequence().toSet())
        } finally { worker.cancel() }
    }

    @Test fun ordinaryCancellationAndInterruptedSpeechDoNotSetTerminalFailure()=runBlocking {
        var terminal:JSONObject?=null
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("finalize")) terminal=JSONObject(body.toString())
            JSONObject().put("stored",true).put("closed",true).put("transcript_status","saved")
        },"cancelled",worker,{})
        try {
            sync.event(JSONObject().put("event_id","caption").put("turn_id","1").put("type","transcript")
                .put("role","assistant").put("text","Interrupted fixture words").put("final",true)
                .put("interrupted",true).put("at_ms",1))
            assertTrue(sync.finish())
            assertFalse(terminal!!.optBoolean("failed"));assertFalse(terminal!!.getBoolean("incomplete"))
        } finally { worker.cancel() }
    }

    @Test fun actualLookupReceiptsKeepOnlyBoundedFailureEvidenceThroughSync()=runBlocking {
        for(code in listOf("memory_lookup_busy","memory_lookup_timeout","memory_lookup_failed")) {
            val requests=mutableListOf<JSONObject>()
            val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
            val sync=NativeCallTranscriptSync({path,_,body ->
                if(path.endsWith("events")) requests.add(body!!.getJSONArray("events").getJSONObject(0))
                JSONObject().put("stored",true).put("closed",true)
            },"memory",worker,{})
            try {
                val returned=JSONObject().put("status","unavailable").put("error_code",code)
                    .put("summary","Synthetic private lookup detail").put("sources",org.json.JSONArray())
                val produced=directLookupReceipt("lookup","hermes_memory",returned)
                // Match BeaconCallService's bounded receipt envelope at the sync boundary.
                val event=JSONObject().put("event_id","failure").put("turn_id","tools").put("type","tool_receipt").put("at_ms",1)
                for(key in listOf("request_id","tool_name","status","error_code")) event.put(key,produced.get(key))
                sync.event(event)
                assertTrue(sync.finish())
                val stored=requests.single()
                assertEquals("failed",stored.getString("status"));assertEquals(code,stored.getString("error_code"))
                assertFalse(stored.toString().contains("Synthetic private lookup detail"))
                assertFalse(stored.has("summary"));assertFalse(stored.has("sources"));assertFalse(stored.has("result_present"))
            } finally { worker.cancel() }
        }
    }

    // Same normalization and caption envelope as DirectVoice/BeaconCallService; no provider connection.
    private fun providerCaption(item:String,text:String,turn:String="3",at:Long=10,index:Int=0):JSONObject? =
        providerTranscript(JSONObject().put("type","transcript").put("role","user")
            .put("provider_item",item).put("content_index",index).put("text",text).put("final",true).put("turn_id",turn),"captions","session",at)

    private fun providerItem(wire:GrokWire,item:String,text:String,turn:String="3",at:Long=10):JSONObject? {
        wire.inbound(JSONObject().put("type","input_audio_buffer.speech_started").put("item_id",item))
        wire.inbound(JSONObject().put("type","input_audio_buffer.committed").put("item_id",item))
        val input=wire.inbound(JSONObject().put("type","conversation.item.input_audio_transcription.completed")
            .put("item_id",item).put("content_index",0).put("transcript",text).put("status","completed"))
            ?.getJSONObject("serverContent")?.getJSONObject("inputTranscription") ?: return null
        return providerCaption(input.getString("item_id"),input.getString("text"),turn,at,input.getInt("content_index"))
    }

    @Test fun distinctGrokItemsKeepDisplayIdentityWhileEveryVersionHasItsOwnReceipt()=runBlocking {
        val requests=Collections.synchronizedList(mutableListOf<JSONObject>())
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("events")) requests.add(JSONObject(body.toString()).getJSONArray("events").getJSONObject(0))
            JSONObject().put("stored",true).put("closed",true)
        },"captions",worker,{})
        try {
            val wire=GrokWire()
            val first=providerItem(wire,"one","yes")!!
            sync.event(first)
            assertNull(providerItem(wire,"one","yes"))
            val second=providerItem(wire,"two","yes",at=20)!!
            sync.event(second)
            // The sync layer also handles independently supplied caption revisions and content identities.
            val correction=providerCaption("one","yes please",turn="4",at=30)!!
            sync.event(correction)
            val nextContent=providerCaption("one","yes",at=40,index=1)!!
            sync.event(nextContent)
            assertTrue(sync.finish())
            assertEquals(listOf(first,second,correction,nextContent).map { it.getString("event_id") },requests.map { it.optString("display_event_id") })
            assertEquals(4,requests.map { it.getString("event_id") }.toSet().size)
            assertEquals(listOf("3","3","4","3"),requests.map { it.getString("turn_id") })
            assertEquals(listOf(10L,20L,30L,40L),requests.map { it.getLong("at_ms") })
            assertTrue(requests.all { !it.has("provider_item")&&!it.has("content_index") })
            assertTrue(requests.all { it.getString("event_id")!=it.getString("display_event_id") })
            assertEquals(first.getString("event_id"),correction.getString("event_id"))
            assertNotEquals(first.getString("event_id"),nextContent.getString("event_id"))
        } finally { worker.cancel() }
    }

    @Test fun oneFinalDoesNotConsumeOtherItemsPendingInTheSameNumericTurn()=runBlocking {
        val events=Collections.synchronizedList(mutableListOf<JSONObject>())
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("events")) events.add(body!!.getJSONArray("events").getJSONObject(0))
            JSONObject().put("stored",true).put("closed",true)
        },"captions",worker,{})
        try {
            val wire=GrokWire()
            val first=providerItem(wire,"one","first")!!.put("caption_at_ms",1_800_000_000_002L)
            val second=providerItem(wire,"two","unfinished",at=20)!!.put("caption_at_ms",1_800_000_000_002L)
            val third=providerItem(wire,"three","another unfinished",at=30)!!
            // Exercise the sync boundary's partial snapshots independently of Grok's completed flag.
            sync.event(JSONObject(first.toString()).put("final",false))
            sync.event(JSONObject(second.toString()).put("final",false))
            sync.event(JSONObject(second.toString()).put("text","unfinished correction").put("at_ms",40).put("final",false))
            sync.event(JSONObject(third.toString()).put("final",false))
            sync.event(JSONObject(first.toString()).put("at_ms",50).put("caption_at_ms",1_800_000_000_022L))
            assertTrue(sync.finish())
            assertEquals(3,events.size)
            val byItem=events.associateBy { it.getString("display_event_id") }
            assertTrue(byItem.getValue(first.getString("event_id")).getBoolean("final"))
            assertEquals(1_800_000_000_002L, byItem.getValue(first.getString("event_id")).getLong("caption_at_ms"))
            assertEquals(1L, byItem.getValue(first.getString("event_id")).getLong("caption_sequence"))
            assertEquals(2L, byItem.getValue(second.getString("event_id")).getLong("caption_sequence"))
            assertEquals("unfinished correction",byItem.getValue(second.getString("event_id")).getString("text"))
            assertFalse(byItem.getValue(second.getString("event_id")).getBoolean("final"))
            assertFalse(byItem.getValue(third.getString("event_id")).getBoolean("final"))
            assertEquals(listOf(10L,20L,30L),listOf(first,second,third).map { byItem.getValue(it.getString("event_id")).getLong("at_ms") })
        } finally { worker.cancel() }
    }

    @Test fun onlyOriginalCallAndRoleBoundTextIdentityIsForwarded()=runBlocking {
        val events=Collections.synchronizedList(mutableListOf<JSONObject>())
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("events")) events.add(body!!.getJSONArray("events").getJSONObject(0))
            JSONObject().put("stored",true).put("closed",true)
        },"captions",worker,{})
        try {
            val ids=listOf("another:user:one","captions:assistant:one","captions:user:","captions:user:bad:key",
                "captions:user:"+"x".repeat(257),"captions:user:\nkey","captions:user:عربي","legacy")
            for(id in ids) sync.event(JSONObject().put("type","transcript").put("role","user").put("turn_id","3")
                .put("event_id",id).put("display_event_id","captions:user:spoofed").put("text","kept").put("final",true).put("at_ms",10))
            val valid=directCaption(JSONObject().put("type","transcript").put("role","assistant").put("final",true),"captions","session",3,"reply").put("at_ms",20)
            sync.event(valid)
            assertTrue(sync.finish())
            assertEquals(ids.size+1,events.size)
            assertTrue(events.take(ids.size).all { !it.has("display_event_id") })
            assertEquals("captions:assistant:3",events.last().getString("display_event_id"))
        } finally { worker.cancel() }
    }

    @Test fun fortyFinishedLinesSurviveAnOutageInOrder() = runBlocking {
        val firstFailure = CompletableDeferred<Unit>()
        val online = java.util.concurrent.atomic.AtomicBoolean()
        val stored = mutableListOf<String>()
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        var incomplete = true
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sync = NativeCallTranscriptSync({ path, _, body ->
            if (path.endsWith("events")) {
                if (!online.get()) {
                    firstFailure.complete(Unit)
                    throw java.io.IOException("Hermes unavailable")
                }
                stored.add(body!!.getJSONArray("events").getJSONObject(0).getString("text"))
            } else {
                incomplete = requireNotNull(body).getBoolean("incomplete")
            }
            JSONObject().put("stored", true).put("closed", true)
        }, "captions", worker, statuses::add)
        try {
            val lines = (0 until 40).map { "Finished line $it" }
            val wire = GrokWire()
            sync.event(providerItem(wire, "item-0", lines.first())!!)
            withTimeout(3000) { firstFailure.await() }
            lines.drop(1).forEachIndexed { index, line ->
                sync.event(providerItem(wire, "item-${index + 1}", line)!!)
            }
            online.set(true)
            assertTrue(sync.finish())
            assertEquals(lines, stored)
            assertFalse(incomplete)
            assertFalse("partial" in statuses)
        } finally {
            worker.cancel()
        }
    }

    @Test fun retryReusesTheExactDeliveryIdentityAndItemMetadata()=runBlocking {
        val attempts=mutableListOf<String>()
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("events")) {
                attempts.add(body.toString())
                if(attempts.size==1) throw java.io.IOException("Lost event receipt")
            }
            JSONObject().put("stored",true).put("closed",true)
        },"captions",worker,{})
        try {
            val input=providerItem(GrokWire(),"one","yes")!!
            sync.event(input)
            assertTrue(sync.finish())
            assertEquals(2,attempts.size);assertEquals(attempts.first(),attempts.last())
            assertEquals(input.getString("event_id"),JSONObject(attempts.first()).getJSONArray("events").getJSONObject(0).getString("display_event_id"))
        } finally { worker.cancel() }
    }

    @Test fun distinctPartialBufferRemainsBoundedAndReportsEviction()=runBlocking {
        val events=Collections.synchronizedList(mutableListOf<JSONObject>())
        var terminal:JSONObject?=null
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("events")) events.add(body!!.getJSONArray("events").getJSONObject(0)) else terminal=body
            JSONObject().put("stored",true).put("closed",true)
        },"captions",worker,{})
        try {
            val wire=GrokWire()
            repeat(17) { sync.event(providerItem(wire,"item-$it","partial $it",at=it.toLong())!!.put("final",false)) }
            assertTrue(sync.finish())
            assertEquals(16,events.size)
            assertEquals((1..16).map { "partial $it" },events.map { it.getString("text") })
            assertTrue(terminal!!.getBoolean("incomplete"))
        } finally { worker.cancel() }
    }

    @Test fun textTruncationKeepsIdentityAndDoesNotSplitASurrogatePair()=runBlocking {
        var event:JSONObject?=null;var terminal:JSONObject?=null
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("events")) event=body!!.getJSONArray("events").getJSONObject(0) else terminal=body
            JSONObject().put("stored",true).put("closed",true)
        },"captions",worker,{})
        try {
            val input=providerItem(GrokWire(),"one","x".repeat(8191)+"😊tail")!!
            sync.event(input)
            assertTrue(sync.finish())
            assertEquals("x".repeat(8191),event!!.getString("text"))
            assertEquals(input.getString("event_id"),event!!.getString("display_event_id"))
            assertTrue(terminal!!.getBoolean("incomplete"))
        } finally { worker.cancel() }
    }

    @Test fun captionsSyncWithoutAnyAudioRequest()=runBlocking {
        val requests=Collections.synchronizedList(mutableListOf<Pair<String,JSONObject>>())
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body -> requests.add(path to JSONObject(body.toString()));JSONObject().put("stored",true).put("closed",true) },"captions",worker,{})
        try {
            val value=JSONObject().put("event_id","caption").put("turn_id","0").put("role","assistant").put("type","transcript").put("at_ms",0)
            repeat(10000) { sync.event(JSONObject(value.toString()).put("text","progress $it")) }
            sync.event(JSONObject(value.toString()).put("text","Final text").put("final",true))
            assertTrue(sync.finish())
            assertEquals(1,requests.count { it.first.endsWith("events") })
            assertTrue(requests.all { it.first.endsWith("events")||it.first.endsWith("finalize") })
            assertEquals("Final text",requests.first().second.getJSONArray("events").getJSONObject(0).getString("text"))
        } finally { worker.cancel() }
    }
    @Test fun unfinishedCaptionRetainedAtHangup()=runBlocking {
        val requests=mutableListOf<JSONObject>()
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body -> if(path.endsWith("events")) requests.add(body!!);JSONObject().put("stored",true).put("closed",true) },"captions",worker,{})
        try {
            sync.event(JSONObject().put("event_id","partial").put("turn_id","0").put("role","user").put("type","transcript").put("text","Unfinished").put("at_ms",0))
            assertTrue(sync.finish())
            assertEquals("Unfinished",requests.single().getJSONArray("events").getJSONObject(0).getString("text"))
        } finally { worker.cancel() }
    }
    @Test fun finalizeRetriesIdenticalIdempotentBodyAfterLostReceipt()=runBlocking {
        val attempts=mutableListOf<String>()
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            assertTrue(path.endsWith("finalize"));attempts.add(body.toString())
            if(attempts.size==1) throw java.io.IOException("Lost receipt after host finalized")
            JSONObject().put("closed",true).put("transcript_status","saved")
        },"retry",worker,{})
        try {
            assertTrue(sync.finish());assertTrue(sync.finish())
            assertEquals(2,attempts.size);assertEquals(attempts.first(),attempts.last())
        } finally { worker.cancel() }
    }
    @Test fun failedTextUploadStillFinalizesExplicitlyIncomplete()=runBlocking {
        var terminal:JSONObject?=null
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({path,_,body ->
            if(path.endsWith("events")) throw java.io.IOException("Events unavailable")
            terminal=JSONObject(body.toString());JSONObject().put("closed",true).put("transcript_status","partial")
        },"gap",worker,{})
        try {
            sync.event(JSONObject().put("event_id","text").put("turn_id","0").put("role","user").put("type","transcript").put("text","Lost text").put("final",true).put("at_ms",0))
            assertTrue(sync.finish(failed=true));assertTrue(terminal!!.getBoolean("incomplete"));assertTrue(terminal!!.getBoolean("failed"))
        } finally { worker.cancel() }
    }
    @Test fun cancelledFirstFinishDoesNotCancelIndependentWaiter()=runBlocking {
        val entered=CompletableDeferred<Unit>()
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({_,_,_ -> entered.complete(Unit);awaitCancellation() },"cancel",worker,{})
        try {
            val first=async { sync.finish() };entered.await()
            val second=async(start=CoroutineStart.UNDISPATCHED) { sync.finish() }
            first.cancelAndJoin()
            assertFalse(withTimeout(3000) { second.await() })
            assertTrue(second.isCompleted);assertFalse(second.isCancelled)
        } finally { worker.cancel() }
    }
    @Test fun concurrentFinishSharesOneSuccessfulFinalization()=runBlocking {
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();var attempts=0
        val worker=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val sync=NativeCallTranscriptSync({_,_,_ -> attempts++;entered.complete(Unit);release.await();JSONObject().put("closed",true) },"concurrent",worker,{})
        try {
            val first=async { sync.finish() };entered.await()
            val second=async(start=CoroutineStart.UNDISPATCHED) { sync.finish() }
            release.complete(Unit)
            assertTrue(first.await());assertTrue(second.await());assertEquals(1,attempts)
        } finally { worker.cancel() }
    }

    /** The call engine's tool receipt for a link state, as the contract's link-state fixture describes it. */
    private fun linkReceipt(name: String): JSONObject {
        val state = JSONObject(requireNotNull(javaClass.getResource("/calls_v3/$name")).readText())
        return JSONObject().put("type", "tool_receipt").put("request_id", state.getString("request_id")).put("tool_name", state.getString("tool"))
            .put("status", state.getString("status")).put("error_code", state.getString("detail"))
    }

    @Test fun linkStatesKeepTheTimelinesV2Values() {
        fun mapped(name: String) = requireNotNull(timelineToolReceipt(linkReceipt(name)))
        mapped("link_state_still_running.json").let { assertEquals("running", it.getString("status")); assertFalse(it.has("error_code")) }
        mapped("link_state_hermes_unreachable.json").let { assertEquals("unavailable", it.getString("status")); assertEquals("network", it.getString("error_code")) }
        mapped("link_state_lost_result.json").let { assertEquals("uncertain", it.getString("status")); assertEquals("timeout", it.getString("error_code")) }
        mapped("link_state_failed.json").let { assertEquals("failed", it.getString("status")); assertFalse("connection_lost is not a timeline code", it.has("error_code")) }
        mapped("link_state_failed.json").let { assertEquals(setOf("type", "request_id", "tool_name", "status"), it.keys().asSequence().toSet()) }
    }

    @Test fun aReceiptAPluginWouldRefuseIsNeverQueued() {
        val ok = JSONObject().put("type", "tool_receipt").put("request_id", "req-synthetic").put("tool_name", "notes_search")
        assertNull(timelineToolReceipt(JSONObject(ok.toString()).put("status", "invented")))
        assertNull(timelineToolReceipt(JSONObject(ok.toString()).put("status", "running").put("request_id", "bad id")))
        assertNull(timelineToolReceipt(JSONObject(ok.toString()).put("status", "running").put("tool_name", "x".repeat(201))))
        assertNull(timelineToolReceipt(JSONObject(ok.toString()).put("status", "running").put("tool_name", "")))
        val kept = requireNotNull(timelineToolReceipt(JSONObject(ok.toString()).put("status", "failed").put("error_code", "tool_http_failure").put("result", "private words")))
        assertEquals("tool_http_failure", kept.getString("error_code")); assertFalse(kept.has("result"))
        assertFalse(requireNotNull(timelineToolReceipt(JSONObject(ok.toString()).put("status", "failed").put("error_code", "tool_unknown"))).has("error_code"))
    }

    @Test fun aCompletedReceiptKeepsWhetherAResultArrivedWithoutKeepingItsContents() {
        val ok = JSONObject().put("type", "tool_receipt").put("request_id", "req-synthetic").put("tool_name", "notes_search")
        val withResult = requireNotNull(timelineToolReceipt(JSONObject(ok.toString()).put("status", "completed").put("result", JSONObject().put("text", "private words"))))
        assertTrue(withResult.getBoolean("result_present")); assertFalse(withResult.has("result"))
        val fixedRead = requireNotNull(timelineToolReceipt(JSONObject(ok.toString()).put("status", "completed").put("result_present", true)))
        assertTrue(fixedRead.getBoolean("result_present"))
        val noResult = requireNotNull(timelineToolReceipt(JSONObject(ok.toString()).put("status", "completed")))
        assertFalse(noResult.getBoolean("result_present"))
        val running = requireNotNull(timelineToolReceipt(JSONObject(ok.toString()).put("status", "running")))
        assertFalse(running.has("result_present"))
    }

    /**
     * LINK-121: what lost the link goes to Hermes on the receipt, as the plugin's category, and only to a plugin whose call contract says it
     * takes it (call_capabilities.tool_receipt_cause): an older plugin refuses the whole batch on a cause_class it does not take.
     */
    @Test fun aLostLinksCauseGoesOnlyToAPluginThatTakesIt() {
        val takes = JSONObject(requireNotNull(javaClass.getResource("/calls_v3/context_v3.json")).readText())
        val older = JSONObject(takes.toString()).apply { getJSONObject("call_capabilities").remove("tool_receipt_cause") }
        assertTrue("the contract fixture is a plugin that takes it", takesToolReceiptCause(takes))
        assertFalse(takesToolReceiptCause(older))
        assertFalse("a v2 plugin never", takesToolReceiptCause(JSONObject(takes.toString()).put("call_contract", 2)))
        assertFalse("no context yet, no cause", takesToolReceiptCause(null))
        val lost = linkReceipt("link_state_hermes_unreachable.json").put("cause_class", "StreamResetException")
        fun cause(value: JSONObject, context: JSONObject?) = requireNotNull(timelineToolReceipt(value, takesToolReceiptCause(context))).opt("cause_class")
        assertNull("an older plugin gets the receipt without it", cause(lost, older))
        assertNull(cause(lost, null))
        assertFalse(requireNotNull(timelineToolReceipt(lost)).has("cause_class"))
        assertEquals("io", cause(lost, takes))
        val timedOut = linkReceipt("link_state_lost_result.json")
        assertEquals("socket_timeout", cause(timedOut.put("cause_class", "CallRequestTimeout"), takes))
        assertEquals("connect", cause(timedOut.put("cause_class", "ConnectException"), takes))
        assertEquals("dns", cause(timedOut.put("cause_class", "UnknownHostException"), takes))
        assertEquals("ssl_handshake", cause(timedOut.put("cause_class", "SSLHandshakeException"), takes))
        assertEquals("a category already is kept", "eof", cause(timedOut.put("cause_class", "eof"), takes))
        assertNull("nothing to name, nothing sent", cause(timedOut.put("cause_class", ""), takes))
        assertNull("never anything but a class name", cause(timedOut.put("cause_class", "io: private detail"), takes))
        assertNull(cause(timedOut.put("cause_class", "x".repeat(81)), takes))
        val kept = requireNotNull(timelineToolReceipt(lost, true))
        assertEquals(setOf("type", "request_id", "tool_name", "status", "error_code", "cause_class"), kept.keys().asSequence().toSet())
    }
}
