package dev.hermes.android.voice

internal class VoiceReconnects(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    @Volatile var failures=0
        private set
    @Volatile private var connectedAt: Long? = null
    private var offlineSince: Long? = null
    private var offlineTries = 0
    val offlineLeft get() = offlineSince?.let { (60_000 - (clock() - it)).coerceAtLeast(0) }
    val exhausted get() = failures > 4 || offlineLeft == 0L
    val retryDelay get() = if (offlineTries > 0) GeminiWire.delay(offlineTries - 1)
        else if (failures > 0) GeminiWire.delay(failures - 1) else 0L
    fun failed(offline: Boolean = false) {
        val now = clock()
        if (connectedAt?.let { now - it >= 30_000 } == true) failures = 0
        connectedAt = null
        if (offline) {
            if (offlineSince == null) offlineSince = now
            offlineTries++
        } else {
            offlineTries = 0; failures++
        }
    }
    fun admitted() { connectedAt = clock(); offlineSince = null; offlineTries = 0 }
}

internal fun voiceTransportCause(error:Throwable):String = when(error) {
    is javax.net.ssl.SSLHandshakeException -> "ssl_handshake"
    is javax.net.ssl.SSLPeerUnverifiedException -> "ssl_peer"
    is javax.net.ssl.SSLProtocolException -> "ssl_protocol"
    is javax.net.ssl.SSLException -> "ssl_transport"
    is java.net.SocketTimeoutException -> "socket_timeout"
    is java.net.UnknownHostException -> "dns"
    is java.net.ConnectException -> "connect"
    is java.io.EOFException -> "eof"
    is java.io.IOException -> "io"
    else -> "other"
}

internal fun voiceNeedsNativeEvents(status:String)=status in setOf("working","needs_input")

internal fun voiceProviderCurrent(generation:Long,current:Long,stopped:Boolean,ended:Boolean)=
    generation==current&&!stopped&&!ended


internal class VoiceProviderRejected(message:String):IllegalStateException(message)

/**
 * Backlog 81 (CHAT-121 follow-up 11): the provider refuses for money. Its own reason names credits, billing or a prepaid plan, whatever the close
 * code (Gemini Live closes 1011 "Your prepayment credits are depleted…"), so trying again
 * cannot help until the owner adds credits. A used-up quota that also mentions billing is the limit ([providerRefusal]).
 */
private val PROVIDER_MONEY_WORDS = Regex("""(?i)\b(credits?|billing|prepay(ment|ed)?|payment required|insufficient (funds|balance))\b|\bcredit_balance""")
/** [providerRejectionMessage]'s reason for a refusal for money. */
internal const val PROVIDER_MONEY_REFUSAL = "credits"

/** Row 222: the provider names a used-up quota, or a spend or usage limit. "Check quota", "slow down" (a rate limit) and a session's own time limit are not this: that call tries again. */
private val PROVIDER_LIMIT_WORDS = Regex("""(?i)\bcurrent quota\b|\bquota[ _]exceeded\b|(spend|usage)[ _-]?limit""")
/** Google's "RESOURCE_EXHAUSTED" alone does not say what ran out: it is tried again, and names the limit only when every try ended with it. */
internal fun providerExhausted(reason:String):Boolean = PROVIDER_EXHAUSTED_WORDS.containsMatchIn(reason)
private val PROVIDER_EXHAUSTED_WORDS = Regex("""(?i)\bresource[ _](has been )?exhausted\b""")
/** [providerRejectionMessage]'s reason for a used-up limit. */
internal const val PROVIDER_LIMIT_REFUSAL = "limit"
/**
 * What the provider's own words refuse for when another try cannot help; null when it can. A named voice is read first so its name is never
 * mistaken for a billing word. The limit is read before money: Google's line for a used-up quota ends with "please check your plan and billing details",
 * and that owner has a limit to wait out, not credits to buy.
 */
internal fun providerRefusal(words:String):String? = when {
    providerVoiceRefused(words) -> null
    PROVIDER_LIMIT_WORDS.containsMatchIn(words) -> PROVIDER_LIMIT_REFUSAL
    PROVIDER_MONEY_WORDS.containsMatchIn(words) -> PROVIDER_MONEY_REFUSAL
    else -> null
}

internal fun providerModelRefused(reason: String): Boolean {
    val words = reason.lowercase()
    if (providerVoiceRefused(words) || "region" in words) return false
    return ("model" in words && ("not found" in words || "not supported" in words || "unsupported" in words)) ||
        ("bidigeneratecontent" in words && "not supported" in words)
}

// Grok's model names hold the word: "grok-voice-latest not found" is about the model.
private val PROVIDER_VOICE_REFUSED = Regex("""(?i)\bno matching speaker voice found\b|(?<![\w-])voices?(?![\w-])(?! model).*\b(?:not found|not supported)\b""")
internal fun providerVoiceRefused(reason: String): Boolean =
    PROVIDER_VOICE_REFUSED.containsMatchIn(reason)

/** A provider refused the call setup (close 1007/1008 before the greeting), or for money or a limit at any time: say which part to fix. */
internal fun providerRejectionMessage(provider:String,reason:String):String {
    val name=when(provider) { "grok" -> "Grok";"openai" -> "OpenAI";else -> "Gemini" }
    val refusal = if (reason == "voice" || providerVoiceRefused(reason)) "voice" else providerRefusal(reason) ?: reason
    if(refusal == PROVIDER_MONEY_REFUSAL) return "Your $name credits ran out."
    if(refusal == PROVIDER_LIMIT_REFUSAL) return "$name's voice limit is used up for now."
    if (refusal == "voice") return "$name couldn't start the call. Choose another voice in Settings › Voice & calls."
    if(refusal.contains("key",ignoreCase=true)) return "$name didn't accept the API key. Check it in Settings › Voice & calls."
    return if (refusal == "model" || providerModelRefused(refusal)) "$name couldn't start the call. Choose another model in Settings › Voice & calls."
    else "$name couldn't start the call. Try again."
}

/** Provider lines whose recovery action opens Voice settings. */
internal val ProviderRejectionLines = listOf("gemini","grok","openai").flatMap { provider ->
    listOf(PROVIDER_MONEY_REFUSAL,PROVIDER_LIMIT_REFUSAL,"key","model","voice").map { providerRejectionMessage(provider,it) }
}

internal fun classifyVoiceProviderClose(code:Int,reason:String):VoiceProviderTestResult =
    if(code in setOf(1007,1008)&&reason.contains("key",ignoreCase=true)) VoiceProviderTestResult.KeyRejected else VoiceProviderTestResult.ProviderError
