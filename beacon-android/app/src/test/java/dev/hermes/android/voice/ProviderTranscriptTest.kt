package dev.hermes.android.voice

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProviderTranscriptTest {
    @Test fun typingKeepsSpeechAlreadyOnScreenAndFollowsItAsWordsSettle() {
        val speech = CallTranscript("call:user:1", "user", "First words", final = false, at = 1000, turnId = "1")
        val reply = CallTranscript("call:assistant:1", "assistant", "An answer", final = false, at = 2000, turnId = "1")
        val local = org.json.JSONObject().put("role", "user").put("text", "Typed next")
            .put("provider_item", "typed:fixture").put("turn_id", "1").put("created_at", 3)
        val live = listOf(speech, reply).acceptTranscript(requireNotNull(CallTranscript.from(
            requireNotNull(providerTranscript(local, "call", "stored", 0)), "stored", "call")))
        assertEquals(listOf("First words", "An answer", "Typed next"), live.map { it.text })
        val finished = live.acceptTranscript(speech.copy(final = true, at = 4000))
        assertEquals(listOf("First words", "An answer", "Typed next"), orderCallTranscriptLines(finished).map { it.text })
        assertEquals(listOf("An answer", "Typed next"), dev.hermes.android.assist.liveCaptions(finished).map { it.text })
    }

    @Test fun laterTypedTurnCannotReorderGeminiSpeechOrItsTitle() {
        val answer = CallTranscript("call:assistant:7", "assistant", "Reply", at = 1, turnId = "7")
        val question = CallTranscript("call:user:7", "user", "Original", at = 4, turnId = "7")
        val typed = CallTranscript("call:user:typed-later", "user", "Later", at = 3, turnId = "9")
        val spoken = listOf(answer, question).fold(emptyList<CallTranscript>()) { lines, event -> lines.acceptTranscript(event) }
        assertEquals(listOf(question, answer), spoken)
        val live = spoken.acceptTranscript(typed)
        assertEquals(listOf(question, answer, typed), live)
        assertEquals("Original", deriveCallEndTitle("", live, "Beacon", locale = java.util.Locale.US))
    }

    @Test fun sameTurnTypedLinesKeepTheirTimeAndArrivalOrder() {
        val answer = CallTranscript("call:assistant:7", "assistant", "Reply", at = 2, turnId = "7")
        val question = CallTranscript("call:user:7", "user", "Original", at = 5, turnId = "7")
        val early = CallTranscript("call:user:typed-early", "user", "Early", at = 1, turnId = "7")
        val during = early.copy(eventId = "call:user:typed-during", at = 2)
        val after = early.copy(eventId = "call:user:typed-after", at = 3)
        val lines = listOf(early, answer, during, after, question)
        assertEquals(listOf(question, early, answer, during, after),
            lines.fold(emptyList<CallTranscript>()) { ordered, event -> ordered.acceptTranscript(event) })
    }

    @Test fun missingTimesRetainArrivalOrder() {
        val answer = CallTranscript("call:assistant:7", "assistant", "Reply", turnId = "7")
        val typed = CallTranscript("call:user:typed-old", "user", "Typed", at = 3, turnId = "7")
        val question = CallTranscript("call:user:7", "user", "Original", at = 5, turnId = "7")
        val arrivals = listOf(answer, typed, question)
        val expected = listOf(question, answer, typed)
        assertEquals(expected, orderCallTranscriptLines(arrivals))
        assertEquals(expected, arrivals.fold(emptyList<CallTranscript>()) { lines, event -> lines.acceptTranscript(event) })
    }

    /** Beacon 1.2.10 and an older Hermes send nothing beside the line's id to say that it was spoken. */
    @Test fun aSpokenItemOfAnOlderCallStandsBeforeItsAnswer() {
        val answer = CallTranscript("call:assistant:7", "assistant", "Reply", at = 1, turnId = "7")
        val question = CallTranscript("call:user:provider-old", "user", "Question", at = 5, turnId = "7")
        assertEquals(listOf(question, answer), orderCallTranscriptLines(listOf(answer, question)))
        assertEquals("Question", deriveCallEndTitle("", listOf(answer, question), "Beacon", locale = java.util.Locale.US))
    }

    private fun item(id:String,text:String):CallTranscript {
        val wire=GrokWire()
        wire.inbound(JSONObject().put("type","input_audio_buffer.speech_started").put("item_id",id))
        wire.inbound(JSONObject().put("type","input_audio_buffer.committed").put("item_id",id))
        val normalized=wire.inbound(JSONObject().put("type","conversation.item.input_audio_transcription.completed")
            .put("event_id",java.util.UUID.randomUUID().toString()).put("item_id",id).put("content_index",0).put("transcript",text).put("status","completed"))!!
            .getJSONObject("serverContent").getJSONObject("inputTranscription")
        val event=JSONObject().put("type","transcript").put("role","user").put("provider_item",normalized.getString("item_id"))
            .put("content_index",normalized.getInt("content_index")).put("text",normalized.getString("text"))
        return CallTranscript.from(providerTranscript(event,"call","session",100)!!,"session","call")!!
    }
    @Test fun cumulativeCorrectionsReplaceOneItemAndAnIdenticalSnapshotIsNotShownTwice() {
        val wire=GrokWire()
        fun event(type:String,item:String)=JSONObject().put("type",type).put("item_id",item)
        fun frame(item:String,text:String,status:String)=event("conversation.item.input_audio_transcription.completed",item)
            .put("content_index",0).put("transcript",text).put("status",status)
        wire.inbound(event("input_audio_buffer.speech_started","one"))
        val first=wire.inbound(frame("one","yes","in_progress"))!!.getJSONObject("serverContent").getJSONObject("inputTranscription")
        val correction=wire.inbound(frame("one","yes please","in_progress"))!!.getJSONObject("serverContent").getJSONObject("inputTranscription")
        assertEquals("yes",first.getString("text"));assertEquals("yes please",correction.getString("text"))
        assertEquals("One item keeps one identity",first.getString("item_id"),correction.getString("item_id"))
        assertNull(wire.inbound(frame("one","yes please","completed")))
        wire.inbound(event("input_audio_buffer.speech_started","two"))
        assertNotNull(wire.inbound(frame("two","yes please","completed")))
    }
    @Test fun replayAndCumulativeCorrectionsReplaceOneItem() {
        var rows=emptyList<CallTranscript>()
        for(text in listOf("turn", "turn", "turn left", "turn right")) rows=rows.acceptTranscript(item("one",text))
        assertEquals(1,rows.size);assertEquals("turn right",rows.single().text);assertTrue(rows.single().final)
    }
    @Test fun genuineRepeatedSpeechAndDifferentItemsArePreserved() {
        val rows=emptyList<CallTranscript>().acceptTranscript(item("one","yes yes yes")).acceptTranscript(item("two","yes yes yes"))
        assertEquals(2,rows.size);assertTrue(rows.all { it.text=="yes yes yes" });assertNotEquals(rows[0].eventId,rows[1].eventId)
    }
    @Test fun malformedProviderItemsAreIgnoredWithoutInterruptingTheCall() {
        for (event in listOf(JSONObject().put("role", "assistant").put("provider_item", "item"),
            JSONObject().put("role", "user").put("provider_item", "x".repeat(201)))) {
            assertNull(providerTranscript(event, "call", "session", 0))
        }
        assertNotNull(item("valid", "The next valid item still works"))
    }
    @Test fun providerSnapshotDoesNotEnterGeminiCaptionAccumulator() {
        assertNull(providerTranscript(JSONObject().put("role","user").put("text","hello"),"call","session",0))
        val captions=mutableMapOf("assistant" to "hello")
        item("late-user","late completion")
        val final=mutableListOf<JSONObject>()
        finishDirectTranscriptTurn("call","session",2,captions,200,deliver={final+=it})
        assertEquals(listOf("assistant"),final.map { it.getString("role") })
    }
}
