package dev.hermes.android.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.R
import dev.hermes.android.agentphone.questionReadTransient
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.core.trustedOrigin
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.push.noticeBadgeIcon
import dev.hermes.android.push.BEACON_NOTICE_GOLD
import dev.hermes.android.push.boundedNotificationText
import dev.hermes.android.push.ensureActivityChannels
import dev.hermes.android.push.postQuestionReadNotice
import dev.hermes.android.push.promptNotificationChannel
import dev.hermes.android.push.promptTextAllowed
import dev.hermes.android.push.quietly
import dev.hermes.android.push.serviceText
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.voice.UNSAFE_SHOWN_CHARS
import dev.hermes.android.voice.CallApprovalNotice
import dev.hermes.android.voice.mayAllowFromTheShade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/*
 * Hermes asks this phone to use phone access (calendar, alarms, contacts, calls, messages). The plugin queues each request and the
 * phone decides: a write or action waits for the owner's tap on a card that shows what it will do unless "Ask before Hermes acts" is
 * off, a read waits too unless "Ask before Hermes reads" is off, and nothing runs while Hermes access or that capability is switched
 * off. With asking off a change still waits for the tap while the phone is locked, and one that opens another app's screen while Beacon
 * is not in front; a call to a saved contact counts down on a card the owner can cancel. A request runs at most once and never after
 * its two minutes; the result goes back only to the plugin that asked.
 */

internal const val PHONE_REQUEST_SECONDS = 120L
internal const val PHONE_OPEN_REQUESTS = 8
internal const val PHONE_REQUEST_ACTION_ALLOW = "dev.hermes.android.phone.ALLOW_ONCE"
internal const val PHONE_REQUEST_ACTION_DENY = "dev.hermes.android.phone.DENY"
internal const val PHONE_REQUEST_EXTRA_ID = "dev.hermes.android.phone.REQUEST_ID"

/** The two answers a phone request's notification offers. */
internal enum class PhoneRequestAction { AllowOnce, Deny }

/** The shade offers Allow once only for a whole request of one line (at most [SHADE_ALLOW_MAX] characters) that opens no other app. */
internal fun phoneRequestMayAllowFromShade(text: String, launchesApp: Boolean): Boolean {
    val lines = if (text.isNotBlank()) text.lines() else emptyList()
    // The phone card's own bidi isolates are invisible and safe; every other format or control character needs Review request.
    val safe = UNSAFE_SHOWN_CHARS.findAll(text).all { it.value == "\u2068" || it.value == "\u2069" }
    return mayAllowFromTheShade(CallApprovalNotice("", lines, complete = safe), launchesApp)
}

/** An answer that no longer has a live request leaves nothing for the phone to approve. */
internal fun phoneRequestHasEnded(outcome: PhoneOutcome?): Boolean = outcome != null && outcome in setOf(
    PhoneOutcome.Expired, PhoneOutcome.Gone, PhoneOutcome.Handled, PhoneOutcome.Off,
)

/** What a shade tap says when the card is gone or the request ended; null when the kept notification speaks for itself. */
internal fun phoneRequestActionLine(outcome: PhoneOutcome?): String? = when {
    outcome == null -> "Open Beacon to answer."
    phoneRequestHasEnded(outcome) -> "This request has ended."
    else -> null
}
private const val PHONE_REQUEST_BYTES = 8192
private const val PHONE_RESULT_BYTES = 16000
private const val HANDLED_KEEP_MILLIS = 3_600_000L
private const val HANDLED_LIMIT = 200
private val requestIdPattern = Regex("[0-9a-f]{32}")

/**
 * One tool call Hermes asked of this phone. [deadline] is on the phone's own clock (elapsed millis), set when the request was read.
 * [privateChat]: a private chat asks, so the activity list keeps none of its words.
 */
internal data class HermesPhoneRequest(val id: String, val tool: String, val args: JSONObject, val deadline: Long, val privateChat: Boolean = false) {
    companion object {
        /** The request in [row], or null when anything about it is off: the phone never trusts what the plugin already checked. */
        fun parse(row: JSONObject, now: Long, known: Set<String>): HermesPhoneRequest? {
            val id = row.optString("id")
            val tool = row.optString("tool")
            val args = row.optJSONObject("args")
            val seconds = row.optLong("expires_in_seconds", -1)
            if (!requestIdPattern.matches(id) || tool !in known || args == null || args.toString().length > PHONE_REQUEST_BYTES) return null
            if (seconds !in 1..PHONE_REQUEST_SECONDS) return null
            return HermesPhoneRequest(id, tool, args, now + seconds * 1000, row.optBoolean("private"))
        }

        fun parseAll(page: JSONObject, now: Long, known: Set<String>): List<HermesPhoneRequest> {
            val rows = page.optJSONArray("requests") ?: return emptyList()
            return (0 until minOf(rows.length(), PHONE_OPEN_REQUESTS)).mapNotNull { rows.optJSONObject(it) }
                .mapNotNull { parse(it, now, known) }.distinctBy { it.id }
        }
    }
}

/** What this phone's phone-access tools offer, so the engine can be tested without Android. */
internal interface PhoneToolPort {
    val names: Set<String>
    fun isWrite(name: String): Boolean
    fun enabled(): Set<String>
    fun hermesAccess(): Boolean
    fun askBeforeReads(): Boolean
    /** Whether the request must wait for the owner's tap: the engine's one rule, from the owner's settings. */
    fun needsApproval(name: String): Boolean
    /** Running [name] opens another app's screen, so it can only run while Beacon is in front. */
    fun launchesApp(name: String): Boolean
    /** Whether running [name] currently waits on the system contact picker (row 259); the request's own deadline then ends the wait. */
    fun picksContact(name: String): Boolean = false
    /** Seconds the card of [name] counts down before it runs by itself (a call to a saved contact once asking is off), else 0. */
    fun countdownSeconds(name: String, savedContact: Boolean): Int
    /** The card for a request, with its names looked up, exactly as a live call builds it; throws [PhoneFailure] when the phone would refuse the request. */
    suspend fun prepare(name: String, args: JSONObject): PhonePrepared
    suspend fun run(name: String, args: JSONObject, decision: PhoneDecision?): JSONObject
    /** Runs exactly what [prepared], the card the owner tapped on, showed. */
    suspend fun runPrepared(prepared: PhonePrepared, decision: PhoneDecision?): JSONObject
    /** Puts what happened to a request the phone never ran (said no, expired, switched off, refused) in the activity list. */
    fun record(name: String, line: PhoneLine, outcome: String)
    /** The line for a request that has no card. */
    fun plainLine(name: String): PhoneLine
    /** The same tools for a request of a private chat, whose words the activity list does not keep. */
    fun forPrivateChat(): PhoneToolPort = this
}

internal class RealPhoneTools(private val context: Context, private val privateChat: Boolean = false) : PhoneToolPort {
    override val names: Set<String> get() = PhoneTools.names
    override fun isWrite(name: String) = PhoneTools.isWrite(name)
    override fun enabled() = PhoneTools.enabledTools(context) + PhoneTools.pickTools(context)
    override fun hermesAccess() = PhoneTools.hermesAccess(context)
    override fun askBeforeReads() = PhoneTools.askBeforeHermesReads(context)
    override fun needsApproval(name: String) = PhoneTools.needsApproval(context, name, PhoneOrigin.Hermes)
    override fun launchesApp(name: String) = PhoneTools.launchesApp(name)
    override fun picksContact(name: String) = PhoneTools.picksContact(context, name)
    /** A call asked for while the phone is locked waits for the tap, also when its card is first seen after the unlock. */
    override fun countdownSeconds(name: String, savedContact: Boolean) = if (deviceLockedNow(context)) 0 else PhoneTools.hermesCountdownSeconds(context, name, savedContact)
    override suspend fun prepare(name: String, args: JSONObject) = PhoneTools.prepare(context, name, args, PhoneOrigin.Hermes)
    override suspend fun run(name: String, args: JSONObject, decision: PhoneDecision?) =
        PhoneTools.run(context, name, args, PhoneOrigin.Hermes, decision, privateChat)
    override suspend fun runPrepared(prepared: PhonePrepared, decision: PhoneDecision?) =
        PhoneTools.runPrepared(context, prepared, PhoneOrigin.Hermes, decision, privateChat)
    override fun record(name: String, line: PhoneLine, outcome: String) = PhoneTools.record(context, name, line, PhoneOrigin.Hermes, outcome, privateChat)
    override fun plainLine(name: String) = PhoneTools.plainLine(name)
    override fun forPrivateChat() = RealPhoneTools(context, privateChat = true)
}

/** The request is no longer open: it expired, or another phone already took it. */
internal class PhoneRequestGone(val expired: Boolean) : Exception()

/** The plugin's phone endpoints for one signed-in profile. */
internal interface PhoneLink {
    suspend fun pending(): JSONObject
    /** Approving claims the request for this phone; throws [PhoneRequestGone] when it can no longer be claimed or denied. */
    suspend fun decide(id: String, approved: Boolean)
    suspend fun result(id: String, result: JSONObject)
    suspend fun state(state: JSONObject)
}

private class ClientLink(private val client: BeaconClient) : PhoneLink {
    override suspend fun pending() = client.phoneRequests()
    override suspend fun decide(id: String, approved: Boolean) {
        try { client.phoneDecision(id, approved) }
        catch (e: ApiFailure) {
            if (e.plugin && e.status in setOf(404, 409)) throw PhoneRequestGone(expired = e.message == "expired")
            throw e
        }
    }
    override suspend fun result(id: String, result: JSONObject) { client.phoneResult(id, result) }
    override suspend fun state(state: JSONObject) { client.phoneState(state) }
}

/** The ids this phone already acted on, kept for an hour: a request is run once even if the app restarts between asking and answering. */
internal class HandledRequests(
    private val seen: MutableMap<String, Long>,
    private val save: (Map<String, Long>) -> Boolean,
    private val clock: () -> Long,
) {
    @Synchronized fun has(id: String): Boolean = id in seen

    /** Gives [id] back after the plugin could not be reached, so the owner can tap again; the plugin itself still claims a request once. */
    @Synchronized fun forget(id: String) { if (seen.remove(id) != null) save(seen) }

    /** True the first time an id is taken, and only if that could be recorded; a request that cannot be recorded is never run. */
    @Synchronized fun take(id: String): Boolean {
        val now = clock()
        seen.entries.removeAll { now - it.value > HANDLED_KEEP_MILLIS || it.value > now }
        if (id in seen) return false
        while (seen.size >= HANDLED_LIMIT) seen.remove(seen.minByOrNull { it.value }?.key ?: break)
        seen[id] = now
        if (!save(seen)) { seen.remove(id); return false }
        return true
    }
}

/** [Retry]: the plugin could not be reached, so nothing was claimed and the card stays for another tap. */
internal enum class PhoneOutcome { Ran, Denied, Off, Expired, Gone, Locked, Handled, Retry }

/** What "cancel" did, and how many open calls were left unchosen. */
internal data class PhoneCancel(val cancelled: Boolean, val waiting: Int = 0)

/**
 * Answers what Hermes asks of this phone. Everything that touches the phone's data or storage (the card's lookups, the handled ids, the
 * activity list) runs on [io], never on the thread of the screen that asked.
 */
internal class HermesPhoneEngine(
    private val tools: PhoneToolPort,
    private val link: PhoneLink,
    private val handled: HandledRequests,
    private val now: () -> Long,
    private val unlocked: () -> Boolean,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Beacon is on screen, in front. */
    private val inFront: () -> Boolean = { false },
    /** The process scope that owns a contact-picker wait, so leaving the screen cannot cancel the pick. */
    private val pickScope: CoroutineScope? = null,
) {
    /**
     * A request waiting for the owner's tap, with what it will do ([prepared], the card a live call shows for the same request). The
     * tap runs exactly [prepared], never the request's raw arguments again. [countdown] seconds run the call by themselves unless the
     * owner cancels, as long as Hermes asked ([askedAt], on the phone's elapsed clock) a moment ago; 0 means the owner must tap.
     */
    data class Card(val request: HermesPhoneRequest, val prepared: PhonePrepared, val countdown: Int = 0, val askedAt: Long = 0) {
        val card: PhoneCard get() = prepared.card
    }

    /** The headline of each carded request, for the activity list when it ends without running. */
    private val lines = ConcurrentHashMap<String, PhoneLine>()
    /** Puts how [request] ended without running in the activity list. */
    private fun record(request: HermesPhoneRequest, outcome: String) =
        toolsOf(request).record(request.tool, lines[request.id] ?: tools.plainLine(request.tool), outcome)
    private fun toolsOf(request: HermesPhoneRequest) = if (request.privateChat) tools.forPrivateChat() else tools

    /**
     * Reads what Hermes is waiting on. A request for something switched off is answered "off"; a request the phone would refuse is
     * answered with that error and gets no card; a request the owner's settings let run without a tap runs at once ([runsWithoutTap]);
     * everything else comes back as a card for the owner to allow or deny. [have] gives the card already made for a request, so it is
     * looked up once.
     */
    suspend fun refresh(have: (String) -> PhonePrepared? = { null }): List<Card> = withContext(io) {
        val cards = mutableListOf<Card>()
        for (request in HermesPhoneRequest.parseAll(link.pending(), now(), tools.names)) {
            try {
                when {
                    !tools.hermesAccess() || request.tool !in tools.enabled() -> answerOff(request)
                    runsWithoutTap(request.tool) -> execute(request, null)
                    handled.has(request.id) -> Unit
                    else -> (have(request.id) ?: prepare(request))?.let { prepared ->
                        lines[request.id] = prepared.card.lines.first()
                        cards += Card(request, prepared, tools.countdownSeconds(request.tool, prepared.card.savedContact), request.deadline - PHONE_REQUEST_SECONDS * 1000)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* One request that cannot be read or answered must not hide the others; it expires on its own. */ }
        }
        cards
    }

    /**
     * The owner's settings let [tool] run now with no tap. A read follows its switch. A change also needs an unlocked phone and, when
     * it opens another app's screen (an alarm, a timer, a message draft), Beacon in front, as the tap itself would: otherwise it waits
     * for the tap like any other request.
     */
    private fun runsWithoutTap(tool: String): Boolean {
        if (tools.needsApproval(tool)) return false
        // A read that opens the system picker (row 259) also waits for Beacon to be in front, like the screen-opening writes do:
        // the picker must never pop up over another app or mid-call.
        if (tools.picksContact(tool)) return inFront()
        return !tools.isWrite(tool) || (unlocked() && (!tools.launchesApp(tool) || inFront()))
    }

    /** What [request] will do, or null after answering it with the error the phone gave. */
    private suspend fun prepare(request: HermesPhoneRequest): PhonePrepared? = try { tools.prepare(request.tool, request.args) }
        catch (refused: PhoneFailure) { answer(request, refused.toJson(), PhoneOutcome.Gone, refused.logged); null }

    /** The owner tapped Allow on [card]. Needs the phone unlocked; a request that expired or is gone is never run. */
    suspend fun approve(card: Card): PhoneOutcome = withContext(io) {
        if (!unlocked()) PhoneOutcome.Locked else execute(card.request, PhoneDecision(true), card.prepared)
    }

    suspend fun deny(request: HermesPhoneRequest): PhoneOutcome = withContext(io) {
        claim(request, false) ?: run { record(request, "denied"); PhoneOutcome.Denied }
    }

    /** A card ended without an answer because its time ran out: the activity list says so, once. */
    suspend fun expired(request: HermesPhoneRequest) {
        withContext(io) { if (!handled.has(request.id)) record(request, "expired") }
        lines.remove(request.id)
    }

    /**
     * Takes [request] for this phone and tells the plugin; null when that worked, else the outcome to give. When the plugin cannot be
     * reached the request is given back, so the owner can tap again: the plugin lets a request be claimed only once.
     */
    private suspend fun claim(request: HermesPhoneRequest, approved: Boolean): PhoneOutcome? {
        if (!handled.take(request.id)) return PhoneOutcome.Handled
        try { link.decide(request.id, approved); return null }
        catch (e: PhoneRequestGone) {
            // The plugin ran out of time for it first: the id stays taken, so this is the one place that says so in the activity list.
            if (e.expired) record(request, "expired")
            return if (e.expired) PhoneOutcome.Expired else PhoneOutcome.Gone
        }
        catch (e: CancellationException) { handled.forget(request.id); throw e }
        catch (_: Exception) { handled.forget(request.id); return PhoneOutcome.Retry }
    }

    /** [prepared] is the card the owner tapped on; a read that runs without a tap has none and runs its arguments. */
    private suspend fun execute(request: HermesPhoneRequest, decision: PhoneDecision?, prepared: PhonePrepared? = null): PhoneOutcome {
        if (now() >= request.deadline) return PhoneOutcome.Expired
        // The switches are read again at the moment of running: the owner may have turned one off since the card appeared.
        if (!tools.hermesAccess() || request.tool !in tools.enabled()) return answerOff(request)
        claim(request, true)?.let { return it }
        val picks = tools.picksContact(request.tool) && (prepared?.usesPicker ?: true)
        if (picks && pickScope != null) {
            pickScope.launch { finish(request, decision, prepared, picks) }
            return PhoneOutcome.Ran
        }
        return finish(request, decision, prepared, picks)
    }

    private suspend fun finish(request: HermesPhoneRequest, decision: PhoneDecision?, prepared: PhonePrepared?, picks: Boolean): PhoneOutcome {
        val result = try {
            val run: suspend () -> JSONObject = { toolsOf(request).let { if (prepared != null) it.runPrepared(prepared, decision) else it.run(request.tool, request.args, decision) } }
            // A picker wait ends at the request's own deadline and answers once with the existing short error (row 259).
            if (picks) withTimeout((request.deadline - now()).coerceAtLeast(1)) { run() } else run()
        }
        catch (e: TimeoutCancellationException) {
            record(request, "expired")
            report(request.id, failure("off", "Contacts is turned off in Phone access."))
            return PhoneOutcome.Expired
        }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failure("unavailable", "The phone could not do that.") }
        report(request.id, result)
        return PhoneOutcome.Ran
    }

    private suspend fun answerOff(request: HermesPhoneRequest): PhoneOutcome =
        answer(request, failure("off", "This is switched off in Beacon on the phone."), PhoneOutcome.Off, "off")

    /** Claims [request], puts [logged] in the activity list and sends Hermes [error]; the claim's own outcome when that fails. */
    private suspend fun answer(request: HermesPhoneRequest, error: JSONObject, done: PhoneOutcome, logged: String): PhoneOutcome {
        claim(request, true)?.let { return it }
        record(request, logged)
        report(request.id, error)
        return done
    }

    private fun failure(code: String, message: String) = json("error" to code, "message" to message)

    private fun refusedForSize(e: Exception) = e is ApiFailure && (e.status == 413 || e.status == 400 && e.message == "Invalid phone result")

    private suspend fun report(id: String, result: JSONObject) {
        fun fitting(size: (String) -> Int) = bounded(result, PHONE_RESULT_BYTES, size) ?: failure("unavailable", "The answer was too long to send.")
        var answer = fitting(String::length)
        for (attempt in 0..1) {
            try { link.result(id, answer); return }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // Beacon 1.2.10 on Hermes counts every character outside ASCII as six.
                if (attempt == 0) { if (refusedForSize(e)) answer = fitting { it.length + 5 * it.count { c -> c !in ' '..'~' } } else pause(500) }
            }
        }
    }

    /** What this phone allows Hermes, as the plugin stores it. */
    fun stateSnapshot(): JSONObject = json(
        "hermes_access" to tools.hermesAccess(), "ask_reads" to tools.askBeforeReads(),
        "tools" to JSONArray(tools.enabled().filter { it in tools.names }.sorted()),
    )

    /**
     * Tells the plugin when what this phone allows changed. Returns what was last sent: nothing is sent for a phone that never turned
     * Hermes access on, and nothing again while it is unchanged.
     */
    suspend fun syncState(last: String?): String? {
        val snapshot = stateSnapshot()
        val text = snapshot.toString()
        if (text == last || last == null && !snapshot.getBoolean("hermes_access")) return last
        link.state(snapshot)
        return text
    }
}

/** A request waiting for the owner, as the approval card shows it; [scope] is the signed-in profile it came from. */
internal class HermesPhoneCard(val scope: Scope, val held: HermesPhoneEngine.Card, val engine: HermesPhoneEngine) {
    val request: HermesPhoneRequest get() = held.request
    val prepared: PhonePrepared get() = held.prepared
    val card: PhoneCard get() = held.card

    data class VoiceDeny(val outcome: PhoneOutcome? = null)
    private val _voiceDeny = MutableStateFlow<VoiceDeny?>(null)
    val voiceDeny = _voiceDeny.asStateFlow()
    private var countdownShown = false
    /** This card, with or without a countdown, is drawn on the phone's screen. */
    @Volatile var onScreen = false
    @Volatile var countdownAnswered = false
        private set

    @Synchronized fun showCountdown(shown: Boolean) { countdownShown = shown }

    /** True while a countdown of this card is drawn on the phone's screen. */
    @Synchronized fun countdownOnScreen(): Boolean = countdownShown && held.countdown > 0

    // The timer and speech choose once, even before the host sees the updated state.
    @Synchronized fun answerCountdown(): Boolean {
        if (countdownAnswered) return false
        countdownAnswered = true
        return true
    }

    /** True: a running countdown was stopped. Null: its timer or a button was first. */
    @Synchronized fun beginVoiceDeny(): Boolean? {
        val running = countdownOnScreen()
        if (!answerCountdown() && running) return null
        _voiceDeny.value = VoiceDeny()
        return running
    }

    fun finishVoiceDeny(outcome: PhoneOutcome) { _voiceDeny.value = VoiceDeny(outcome) }
}

internal fun List<HermesPhoneCard>.firstForAccount(account: Scope): HermesPhoneCard? =
    firstOrNull { it.scope.sameAccount(account) }

object HermesPhoneRequests {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + dev.hermes.android.storageFailures)
    private val lock = Mutex()
    private val cardsLock = Any()
    private val _cards = MutableStateFlow<List<HermesPhoneCard>>(emptyList())
    internal val cards: StateFlow<List<HermesPhoneCard>> = _cards.asStateFlow()
    private var handledRequests: HandledRequests? = null
    /** Ids the owner refused. When the no did not reach Hermes the request can come back as a new card, and that one never counts down. */
    private val refused = ConcurrentHashMap.newKeySet<String>()

    private fun elapsed() = SystemClock.elapsedRealtime()
    /** Beacon is on screen, in front; the approval card's screen says so. */
    @Volatile private var front = false
    internal fun setFront(on: Boolean) { front = on }

    // The phone's one lock source, the same the engine checks before it runs a change.
    private fun isLocked(context: Context) = deviceLockedNow(context)
    internal fun locked(context: Context) = isLocked(context)

    @Synchronized private fun handled(context: Context): HandledRequests = handledRequests ?: run {
        val prefs = context.applicationContext.getSharedPreferences("hermes-phone-requests", Context.MODE_PRIVATE)
        val seen = HashMap<String, Long>()
        prefs.all.forEach { (key, value) -> if (value is Long) seen[key] = value }
        HandledRequests(seen, { map ->
            val edit = prefs.edit().clear()
            map.forEach { (key, value) -> edit.putLong(key, value) }
            edit.commit()
        }, System::currentTimeMillis).also { handledRequests = it }
    }

    private fun stateStore(context: Context) = context.applicationContext.getSharedPreferences("hermes-phone-requests-state", Context.MODE_PRIVATE)

    private fun engine(context: Context, client: BeaconClient) = HermesPhoneEngine(
        RealPhoneTools(context.applicationContext), ClientLink(client), handled(context), ::elapsed, { !dev.hermes.android.voice.heldBackWhileLocked(isLocked(context), dev.hermes.android.voice.LockScreenAccess.allowed(context)) }, inFront = { front }, pickScope = scope,
    )

    /** A push said Hermes has a phone request: read what is waiting and show it. */
    fun onPush(context: Context, source: String) {
        val app = context.applicationContext as BeaconApplication
        scope.launch {
            try {
                withTimeout(20_000) {
                    val binding = app.push.binding(source) ?: return@withTimeout
                    val bound = Scope(trustedOrigin(binding.getString("origin")), binding.getString("owner"), binding.getString("profile"), nativeProvider = binding.string("native_provider"))
                    if (!app.push.permitsIncoming(source)) return@withTimeout
                    val client = app.push.clientFor(binding)
                    client.bootstrap()
                    if (client.scope != bound || !app.push.permitsIncoming(source)) return@withTimeout
                    refresh(app, client)
                }
            } catch (_: TimeoutCancellationException) {
                showUnread(app, source)
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (questionReadTransient(e)) showUnread(app, source)
            }
        }
    }

    /**
     * Reads what Hermes is waiting on for this signed-in profile and shows what needs the owner. Everything here, the cards' lookups
     * included, runs off the main thread whoever calls.
     */
    internal suspend fun refresh(context: Context, client: BeaconClient) = withContext(Dispatchers.IO) { lock.withLock {
        val profile = client.scope
        val engine = engine(context, client)
        val shown = synchronized(cardsLock) { _cards.value.filter { it.scope == profile }.associate { it.request.id to it.prepared } }
        val found = engine.refresh { shown[it] }
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(UNREAD_TAG, NOTIFICATION_ID) }
        val now = elapsed()
        val live = found.filter { it.request.deadline > now }
        val gone: List<HermesPhoneCard>
        val fresh: List<HermesPhoneEngine.Card>
        synchronized(cardsLock) {
            val kept = _cards.value
            fresh = live.filter { card -> kept.none { it.scope == profile && it.request.id == card.request.id } }
            gone = kept.filter { it.scope == profile && live.none { card -> card.request.id == it.request.id } }
            _cards.value = kept - gone.toSet() + fresh.map { HermesPhoneCard(profile, it, engine).also { card -> if (card.request.id in refused) card.answerCountdown() } }
        }
        gone.forEach { cancelNotification(context, it.request.id); it.engine.expired(it.request) }
        fresh.forEach { notify(context, it.request, it.card) }
    } }

    /** Keeps the plugin told what this phone allows, and reads what is waiting while Hermes may use the phone. */
    internal suspend fun keepCurrent(context: Context, client: BeaconClient) = withContext(Dispatchers.IO) {
        val engine = engine(context, client)
        val key = client.scope.key
        try {
            val store = stateStore(context)
            val before = store.getString(key, null)
            val sent = engine.syncState(before)
            if (sent != before) store.edit().putString(key, sent).apply()
            if (engine.stateSnapshot().getBoolean("hermes_access")) refresh(context, client)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Offline or an older plugin: the next pass tries again. */ }
    }

    /** The owner tapped Allow on [card]. A card stays on screen while the phone is locked, the plugin could not be reached, or the request ended unfinished. */
    internal suspend fun approve(context: Context, card: HermesPhoneCard): PhoneOutcome = withContext(Dispatchers.IO) {
        // M1: Beacon's own lock refuses Allow wherever the tap came from, a dialog or pop-up included; the card stays for the unlock.
        if (LockLeaveStore.dueNow(context)) return@withContext PhoneOutcome.Locked
        val outcome = try { card.engine.approve(card.held) } catch (e: CancellationException) { throw e } catch (_: Exception) { PhoneOutcome.Gone }
        if (outcome !in setOf(PhoneOutcome.Locked, PhoneOutcome.Retry, PhoneOutcome.Expired, PhoneOutcome.Gone)) dismiss(context, card)
        outcome
    }

    internal suspend fun deny(context: Context, card: HermesPhoneCard): PhoneOutcome {
        card.answerCountdown()
        refused += card.request.id
        return withContext(Dispatchers.IO) {
            val outcome = try { card.engine.deny(card.request) } catch (e: CancellationException) { throw e } catch (_: Exception) { PhoneOutcome.Gone }
            if (outcome !in setOf(PhoneOutcome.Retry, PhoneOutcome.Expired, PhoneOutcome.Gone)) dismiss(context, card)
            outcome
        }
    }

    /** Runs the owner's tap on the app's own scope, so the answer outlives the card that took it. */
    internal fun launchDecision(block: suspend () -> Unit) {
        scope.launch(Dispatchers.Main.immediate) { block() }
    }

    /** "cancel" in a live call: deny the visible or only waiting [phone_call] of [account]; several hidden calls are left for the owner. */
    internal suspend fun cancelCall(
        context: Context, account: Scope, now: () -> Long = ::elapsed,
        locked: () -> Boolean = { isLocked(context) }, pending: StateFlow<List<HermesPhoneCard>> = cards,
        countdownOnly: Boolean = false,
    ): PhoneCancel {
        if (locked()) return PhoneCancel(false)
        val waiting = pending.value.filter { it.scope.sameAccount(account) && it.request.tool == "phone_call" && it.request.deadline > now() }
        // After "cancel" no waiting call starts its own countdown when it is drawn later. One that is counting now is ended below.
        waiting.forEach { if (!it.countdownOnScreen()) it.answerCountdown() }
        val open = if (countdownOnly) waiting.filter { it.countdownOnScreen() } else waiting
        val card = open.singleOrNull { it.onScreen } ?: open.singleOrNull() ?: return PhoneCancel(false, open.size)
        val stopped = card.beginVoiceDeny() ?: return PhoneCancel(false)
        var outcome = PhoneOutcome.Retry
        try {
            // A refresh must not drop the card while the deny claim is in flight and recreate its timer after a retry.
            outcome = lock.withLock {
                when {
                    card !in pending.value -> PhoneOutcome.Gone
                    now() >= card.request.deadline -> PhoneOutcome.Expired
                    else -> deny(context, card)
                }
            }
        } finally {
            card.finishVoiceDeny(outcome)
        }
        return PhoneCancel(outcome == PhoneOutcome.Denied || (outcome == PhoneOutcome.Retry && stopped))
    }

    /**
     * Allow once or Deny from the notification shade. Approving requires the phone to be unlocked right now, whatever the
     * app's "personal info when locked" setting says; the card stays on screen while locked, so the owner can try again.
     */
    internal suspend fun answerFromNotification(context: Context, id: String, action: PhoneRequestAction, locked: Boolean = deviceLockedNow(context)): PhoneOutcome? {
        if (!requestIdPattern.matches(id)) return null
        // Taken first: an ended request cancels its own notice before it can say what happened to the tap.
        val posted = postedNotice(context, id)
        val outcome = decideFromNotification(context, id, action, locked)
        val line = phoneRequestActionLine(outcome) ?: return outcome
        // An ended request's line goes by itself; one Beacon cannot answer here stays for its tap to open Beacon.
        posted?.let { notice ->
            // A builder given no buttons keeps those of the notice it starts from.
            notice.actions = null
            say(context, id, notice, line) {
                // The ended notice was just cancelled, so this is a new post: a silent one, as the tap needs no sound.
                if (outcome != null) setTimeoutAfter(ENDED_LINE_MILLIS).quietly()
            }
        }
        return outcome
    }

    private suspend fun decideFromNotification(context: Context, id: String, action: PhoneRequestAction, locked: Boolean): PhoneOutcome? {
        val card = synchronized(cardsLock) { _cards.value.firstOrNull { it.request.id == id } } ?: return null
        val appLocked = LockLeaveStore.dueNow(context)
        if (action == PhoneRequestAction.AllowOnce && opensAnotherApp(context, card.request.tool)) return null
        if (appLocked) {
            runCatching { notify(context, card.request, card.card) }.onFailure { dev.hermes.android.reportLocalFailure(it, announce = false) }
            return PhoneOutcome.Locked
        }
        if (action == PhoneRequestAction.AllowOnce && locked) {
            showActionOutcome(context, card, PhoneOutcome.Locked)
            return PhoneOutcome.Locked
        }
        val outcome = if (action == PhoneRequestAction.AllowOnce) approve(context, card) else deny(context, card)
        when (outcome) {
            PhoneOutcome.Retry, PhoneOutcome.Locked -> showActionOutcome(context, card, outcome)
            PhoneOutcome.Expired, PhoneOutcome.Gone, PhoneOutcome.Handled, PhoneOutcome.Off -> dismiss(context, card)
            PhoneOutcome.Ran, PhoneOutcome.Denied -> Unit
        }
        return outcome
    }

    /** A tap that did not end the request says why in the kept notification; an ended one is dismissed with its card. */
    private fun showActionOutcome(context: Context, card: HermesPhoneCard, outcome: PhoneOutcome) {
        val line = when (outcome) {
            PhoneOutcome.Retry -> "Hermes didn't answer. Try again."
            PhoneOutcome.Locked -> "Unlock your phone to allow this."
            else -> return
        }
        postedNotice(context, card.request.id)?.let { say(context, card.request.id, it, line) }
    }

    private fun postedNotice(context: Context, id: String): Notification? = runCatching {
        context.getSystemService(NotificationManager::class.java)
            ?.activeNotifications?.firstOrNull { it.tag == tag(id) && it.id == NOTIFICATION_ID }?.notification
    }.getOrNull()

    private fun say(context: Context, id: String, posted: Notification, line: String, change: Notification.Builder.() -> Unit = {}) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            val updated = Notification.Builder.recoverBuilder(context, posted).setContentTitle(serviceText(context, line)).setOnlyAlertOnce(true).apply(change).build()
            manager.notify(tag(id), NOTIFICATION_ID, updated)
        }.onFailure { dev.hermes.android.reportLocalFailure(it, announce = false) }
    }

    internal fun dismiss(context: Context, card: HermesPhoneCard) {
        synchronized(cardsLock) { _cards.value = _cards.value.filter { it.request.id != card.request.id || it.scope != card.scope } }
        cancelNotification(context, card.request.id)
    }

    /** Nothing left to approve, for example after the phone is removed from Hermes. */
    fun clear(context: Context) {
        val dropped = synchronized(cardsLock) { _cards.value.also { _cards.value = emptyList() } }
        dropped.forEach { cancelNotification(context, it.request.id) }
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(UNREAD_TAG, NOTIFICATION_ID) }
    }

    private fun showUnread(context: Context, source: String) {
        val app = context.applicationContext as BeaconApplication
        if (front || !app.push.permitsIncoming(source)) return
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, BeaconActivity::class.java).setData(android.net.Uri.parse("hermes://phone/unread"))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        postQuestionReadNotice(context, UNREAD_TAG, NOTIFICATION_ID, "prompt", "Phone request", "Open Beacon to review this request.", open)
    }

    internal fun tag(id: String) = "phone:$id"

    /** Apps and a contact picker both leave Beacon, so their request can only be allowed on the card, not in the shade. */
    private fun opensAnotherApp(context: Context, tool: String): Boolean =
        PhoneTools.launchesApp(tool) || PhoneTools.picksContact(context, tool)

    internal fun cancelNotification(context: Context, id: String) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(tag(id), NOTIFICATION_ID) }
    }

    /** What the card says, in the phone's language and whole, as lines: the headline, who or where, the details and the notes or message. */
    private fun cardText(context: Context, card: PhoneCard): String =
        (listOf(PhoneTools.render(context, card.headline), card.target) + card.details().map { PhoneTools.render(context, it) } + card.preview)
            .filter { it.isNotBlank() }.joinToString("\n")

    internal fun notify(context: Context, request: HermesPhoneRequest, card: PhoneCard) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureActivityChannels(manager, context)
        val channel = promptNotificationChannel(manager, context)
        val open = PendingIntent.getActivity(
            context, request.id.hashCode(),
            Intent(context, BeaconActivity::class.java).setData(android.net.Uri.parse("hermes://phone/${request.id}"))
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = serviceText(context, "Phone request")
        val cardText = cardText(context, card)
        val text = boundedNotificationText(cardText, 640, preserveWhitespace = true)
        val publicText = serviceText(context, "Open Beacon to review this request.")
        // The lock, or "Show message text" switched off: the shade says no more than that something waits.
        val covered = LockLeaveStore.dueNow(context) || promptTextAllowed == false
        val shownText = if (covered) publicText else text
        val launchesApp = opensAnotherApp(context, request.tool)
        val public = NotificationCompat.Builder(context, channel).setSmallIcon(noticeBadgeIcon("prompt")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(title).setContentText(publicText).build()
        val builder = NotificationCompat.Builder(context, channel).setSmallIcon(noticeBadgeIcon("prompt")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(title).setContentText(shownText).setStyle(NotificationCompat.BigTextStyle().bigText(shownText))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(public).setCategory(NotificationCompat.CATEGORY_STATUS)
            // Should 1: the same request posted again when the lock falls due must not sound a second time.
            .setAutoCancel(true).setContentIntent(open).setTimeoutAfter((request.deadline - elapsed()).coerceAtLeast(1)).setOnlyAlertOnce(true).quietly(false)
        fun choice(code: String, path: String, label: String, asksUnlock: Boolean): NotificationCompat.Action {
            val intent = Intent(context, PhoneRequestActionReceiver::class.java).setAction(code)
                .setData(android.net.Uri.parse("hermes://phone/${request.id}/$path"))
                .putExtra(PHONE_REQUEST_EXTRA_ID, request.id)
            val pending = PendingIntent.getBroadcast(context, (request.id + code).hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val button = NotificationCompat.Action.Builder(R.drawable.ic_beacon_logo, serviceText(context, label), pending).setShowsUserInterface(false)
            if (asksUnlock && Build.VERSION.SDK_INT >= 31) button.setAuthenticationRequired(true)
            return button.build()
        }
        fun openAction(label: String): NotificationCompat.Action {
            val button = NotificationCompat.Action.Builder(R.drawable.ic_beacon_logo, serviceText(context, label), open).setShowsUserInterface(true)
            if (Build.VERSION.SDK_INT >= 31) button.setAuthenticationRequired(true)
            return button.build()
        }
        builder.addAction(when {
            covered -> openAction("Review request")
            launchesApp -> openAction("Open")
            phoneRequestMayAllowFromShade(cardText, launchesApp) -> choice(PHONE_REQUEST_ACTION_ALLOW, "allow", "Allow once", asksUnlock = true)
            // A heads-up shows one cut line: what the owner cannot read there is reviewed in Beacon before it can be allowed.
            else -> openAction("Review request")
        })
        if (!covered) builder.addAction(choice(PHONE_REQUEST_ACTION_DENY, "deny", "Deny", asksUnlock = false))
        val notification = builder.build()
        try { manager.notify(tag(request.id), NOTIFICATION_ID, notification) } catch (_: SecurityException) { /* Notification permission was revoked. */ }
    }

    private const val NOTIFICATION_ID = 6
    private const val ENDED_LINE_MILLIS = 10_000L
    private const val UNREAD_TAG = "phone:unread"
}
