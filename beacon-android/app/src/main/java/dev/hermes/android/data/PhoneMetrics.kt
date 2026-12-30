package dev.hermes.android.data

import android.app.ActivityManager
import android.app.ApplicationStartInfo
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 204: "Beacon measures itself on your phone". Every battery and startup number used to need adb on a cable, and an agent may not
 * touch the owner's phone; so the phone keeps its own week of what it spent. It extends 139's connection diary: the diary answers
 * whether the link failed, this answers what the radio, the bytes and the launches cost while it worked.
 *
 * The day is the unit because that is the question the owner asks ("radio today"), and seven of them are kept because that is the
 * longest stretch the diary beside it shows. Nothing here leaves the phone, and nothing is sent to Hermes.
 */
internal const val MEASURED_DAYS_KEPT = 7

/** One cold start of this phone: [at] identifies the launch (its monotonic stamp, so a launch is counted once), [millis] how long it took. */
internal data class ColdStart(val at: Long, val millis: Long)

/** One launch of this phone, resolved from a platform start record: the launch as the store keeps it, and the wall clock it began at. */
internal class Launch(val start: ColdStart, val at: Long)

/**
 * 204: one day as this phone measured it: the radio time, its modem tail included, the bytes, the time Beacon held the phone awake,
 * its background jobs and its launches. [countedBytes] is Android's own counter when the day was last written, so the next write adds
 * only what moved since.
 */
internal data class DayMeasure(
    val day: String,
    val radioMillis: Long = 0L,
    val coldStarts: List<ColdStart> = emptyList(),
    val bytes: Long = 0L,
    val awakeMillis: Long = 0L,
    val jobs: Int = 0,
    val countedBytes: Long = 0L,
)

/** How many launches one day keeps: the platform remembers 20, and a day of launches is a measurement, not a log. */
internal const val COLD_STARTS_PER_DAY = 20

/** The modem keeps its radio up for a few seconds after the last byte, so one stretch of radio includes that tail. */
internal const val RADIO_TAIL_MILLIS = 5_000L

/** One stretch the radio was up for: from the first word to the last, plus the tail. */
internal class RadioWindow(val from: Long, val to: Long) {
    val millis: Long get() = (to - from).coerceAtLeast(0L)
}

/**
 * 204: the radio's own clock. The modem does not hand an app its radio-active time, so the phone measures the stretch it kept the
 * radio up for itself: from a socket's first word to its last, plus [tailMillis]. A silence longer than that tail ends the stretch,
 * because the modem has gone back to sleep by then and the next word wakes it again.
 */
internal class RadioSpans(private val tailMillis: Long = RADIO_TAIL_MILLIS) {
    private var beganAt = 0L
    private var lastSpokeAt = 0L

    /** A socket spoke at [at]: the stretch this one ended, when the radio had gone quiet first, or null. */
    fun spoke(at: Long): RadioWindow? {
        if (beganAt == 0L) { beganAt = at; lastSpokeAt = at; return null }
        if (at - lastSpokeAt > tailMillis) {
            val ended = RadioWindow(beganAt, lastSpokeAt + tailMillis)
            beganAt = at
            lastSpokeAt = at
            return ended
        }
        lastSpokeAt = maxOf(lastSpokeAt, at)
        return null
    }

    /** Ends the stretch the radio is in at [now], its tail included; null when nothing was open. */
    fun close(now: Long): RadioWindow? {
        if (beganAt == 0L) return null
        val window = RadioWindow(beganAt, maxOf(lastSpokeAt, minOf(now, lastSpokeAt + tailMillis)))
        beganAt = 0L
        lastSpokeAt = 0L
        return window
    }
}

/** 204: the figures Logs shows. The cold starts and their median are the kept week; the others are today's, [radioMillis] the modem's. */
internal class PhoneMeasurement(
    val radioMillis: Long, val coldStarts: Int, val medianStartMillis: Long,
    val bytes: Long = 0L, val awakeMillis: Long = 0L, val jobs: Int = 0,
) {
    val empty: Boolean get() = radioMillis <= 0L && coldStarts == 0 && bytes <= 0L && awakeMillis <= 0L && jobs == 0
}

/**
 * What moved since the kept days were last written, by Android's counter, which starts again at zero with the phone. A week that never
 * counted has nothing to compare with: the counter then holds days that are not today.
 */
internal fun movedBytes(days: List<DayMeasure>, counted: Long): Long {
    val last = days.lastOrNull()?.countedBytes ?: 0L
    return if (last <= 0L) 0L else if (counted < last) counted else counted - last
}

/** The middle of [values], the lower one for an even count, 0 for none: one number that a week of launches reads as. */
internal fun medianOf(values: List<Long>): Long = values.sorted().let { if (it.isEmpty()) 0L else it[(it.size - 1) / 2] }

/** 204: what Logs reads out of the kept days. Days are whole dates, so "today" is a lookup rather than arithmetic. */
internal fun measuredPhone(days: List<DayMeasure>, today: String, counted: Long? = null): PhoneMeasurement {
    val starts = days.flatMap(DayMeasure::coldStarts).distinctBy(ColdStart::at)
    val row = days.firstOrNull { it.day == today } ?: DayMeasure(today)
    return PhoneMeasurement(
        radioMillis = row.radioMillis,
        coldStarts = starts.size,
        medianStartMillis = medianOf(starts.map(ColdStart::millis)),
        bytes = row.bytes + if (counted == null) 0L else movedBytes(days, counted),
        awakeMillis = row.awakeMillis,
        jobs = row.jobs,
    )
}

/** The day [at] belongs to, as the phone's own clock and zone name it. */
internal fun dayKey(at: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(at))

/**
 * 204 (Must 4 of the S3 review): one platform start record, in the milliseconds the store keeps. `ApplicationStartInfo`'s timestamps
 * are clock-monotonic **nanoseconds**, so a start's length and the wall clock it began at are both divided once, here: a 0.9 s start
 * is 900 ms, never 900,000,000, and a launch dated by [nowNanos] lands on the day it happened on rather than decades ahead.
 * Null when the record names no frame after the start.
 */
internal fun launchOf(beganNanos: Long, drawnNanos: Long, nowMillis: Long, nowNanos: Long): Launch? {
    if (drawnNanos <= beganNanos) return null
    val sinceBegan = ((nowNanos - beganNanos) / 1_000_000L).coerceAtLeast(0L)
    return Launch(ColdStart(beganNanos, (drawnNanos - beganNanos) / 1_000_000L), nowMillis - sinceBegan)
}

/**
 * 204: the seven days, one row per day, in a small file on this phone. The store is the only thing that trims: writing a new day
 * drops anything beyond the seven kept, so the file cannot grow past a week however long the app is installed. A file that cannot
 * be read is no measurement at all, never a wrong number, and a day dated after today is dropped rather than kept as a week of the
 * future that pushes today's row out (Must 4: a launch dated wrongly once made "Radio today" read 0).
 */
internal class DayStore(private val file: File) {

    /** The kept days, oldest first, and never one later than [today]. */
    fun read(today: String = dayKey(System.currentTimeMillis())): List<DayMeasure> = runCatching {
        val rows = JSONObject(file.readText()).optJSONArray(DAYS) ?: JSONArray()
        (0 until rows.length()).mapNotNull { index -> decode(rows.optJSONObject(index)) }
    }.getOrDefault(emptyList()).filter { it.day <= today }.let(::kept)

    /** The days as the store keeps them: [MEASURED_DAYS_KEPT] at most, oldest first. */
    internal fun kept(days: List<DayMeasure>): List<DayMeasure> = days.sortedBy(DayMeasure::day).takeLast(MEASURED_DAYS_KEPT)

    /** Replaces the file with [days]. Called from one writer thread only ([DayLedger]), never from a screen. */
    fun write(days: List<DayMeasure>) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, file.name + ".part")
        temporary.writeText(JSONObject().put(DAYS, JSONArray(kept(days).map(::encode))).toString())
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun encode(day: DayMeasure): JSONObject = JSONObject()
        .put(DAY, day.day)
        .put(RADIO, day.radioMillis)
        .put(BYTES, day.bytes)
        .put(AWAKE, day.awakeMillis)
        .put(JOBS, day.jobs)
        .put(COUNTED_BYTES, day.countedBytes)
        .put(COLD_STARTS, JSONArray(day.coldStarts.map { start -> JSONArray().put(start.at).put(start.millis) }))

    private fun decode(row: JSONObject?): DayMeasure? {
        val day = row?.optString(DAY).orEmpty()
        if (day.isEmpty()) return null
        val starts = row?.optJSONArray(COLD_STARTS) ?: JSONArray()
        return DayMeasure(
            day = day,
            radioMillis = row?.optLong(RADIO, 0L) ?: 0L,
            coldStarts = (0 until starts.length()).mapNotNull { index ->
                starts.optJSONArray(index)?.takeIf { it.length() == 2 }?.let { start -> ColdStart(start.optLong(0), start.optLong(1)) }
            },
            bytes = row?.optLong(BYTES, 0L) ?: 0L,
            awakeMillis = row?.optLong(AWAKE, 0L) ?: 0L,
            jobs = row?.optInt(JOBS, 0) ?: 0,
            countedBytes = row?.optLong(COUNTED_BYTES, 0L) ?: 0L,
        )
    }

    private companion object {
        const val DAYS = "days"
        const val DAY = "day"
        const val RADIO = "radio"
        const val COLD_STARTS = "cold_starts"
        const val BYTES = "bytes"
        const val AWAKE = "awake"
        const val JOBS = "jobs"
        const val COUNTED_BYTES = "counted_bytes"
    }
}

/** The shortest gap between two writes the ledger makes on its own; [DayLedger.flush] writes at once. */
internal const val DAY_WRITE_GAP_MILLIS = 60_000L

/**
 * One background thread loads the file, applies changes in order, and saves a batch at most once per [gapMillis].
 * Readers see the latest immutable snapshot.
 */
internal class DayLedger(
    private val store: DayStore,
    private val gapMillis: Long = DAY_WRITE_GAP_MILLIS,
    private val clock: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val writer: ScheduledExecutorService = writerThread(),
) {
    @Volatile private var days = emptyList<DayMeasure>()
    private var dirty = false
    private var writtenAt: Long? = null
    private var pending: ScheduledFuture<*>? = null

    @Volatile internal var writes = 0
        private set

    init { writer.execute { days = store.read() } }

    fun read(): List<DayMeasure> = days

    fun record(at: Long, change: (DayMeasure, List<DayMeasure>) -> DayMeasure?) {
        writer.execute {
            val day = dayKey(at)
            val previous = days.firstOrNull { it.day == day }
            val next = change(previous ?: DayMeasure(day), days) ?: return@execute
            if (next != previous) {
                days = store.kept(days.filter { it.day != next.day } + next)
                dirty = true
                schedule()
            }
        }
    }

    fun flush() = writer.submit {
        pending?.cancel(false)
        writeNow()
    }

    fun initializeStarts(load: () -> Unit, ready: () -> Unit) {
        writer.execute {
            load()
            writer.execute { ready() }
            flush()
        }
    }

    private fun schedule() {
        if (pending != null) return
        val wait = writtenAt?.let { (it + gapMillis - clock()).coerceAtLeast(0L) } ?: gapMillis
        pending = writer.schedule({ writeNow() }, wait, TimeUnit.MILLISECONDS)
    }

    private fun writeNow() {
        pending = null
        if (!dirty) return
        writtenAt = clock()
        try {
            store.write(days)
            dirty = false
            writes++
        } catch (_: IOException) {
            schedule()
        }
    }

    private companion object {
        fun writerThread(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "beacon-day-store").apply { isDaemon = true } }
    }
}

/**
 * 204: what the phone counts, and over what. A socket counts as radio time only while the network the app talks over is the modem
 * ([mobileRadio]): the phone's own "Mobile radio active" is the modem's time, and a socket on Wi-Fi is not it, so counting Wi-Fi
 * would make the app's figure larger than the phone's for the same day (Should 6 of the S3 review). Every count lands in [ledger]'s
 * memory; the file catches up there.
 */
internal class PhoneMeter(
    private val ledger: DayLedger,
    private val mobileRadio: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    /** This app's whole traffic since the phone started, or null when the phone does not count it. */
    private val countedBytes: () -> Long? = { null },
    private val spans: RadioSpans = RadioSpans(),
) {
    private val spanLock = Any()

    /** A socket spoke: the radio stretch this one ended, when the modem had gone quiet first. Wi-Fi is never radio time. */
    fun socket() {
        val ended = synchronized(spanLock) {
            if (mobileRadio()) spans.spoke(clock()) else spans.close(clock())
        } ?: return
        addRadio(ended.millis, ended.to)
    }

    /**
     * The app stops being on screen: the stretch the radio is in ends here and the week reaches the file now, so a morning of use is
     * on the phone that evening rather than whenever the background writer next runs.
     */
    fun stop(): Future<*> {
        val ended = synchronized(spanLock) { spans.close(clock()) }
        // Wi-Fi is no radio time, but its bytes count too, so the day is written also when no stretch ended.
        if (ended != null) addRadio(ended.millis, ended.to) else update(clock()) { row, _ -> row }
        return ledger.flush()
    }

    fun jobRan() = update(clock()) { row, _ -> row.copy(jobs = row.jobs + 1) }

    fun awake(millis: Long) = update(clock()) { row, _ -> row.copy(awakeMillis = row.awakeMillis + millis) }

    /** One launch the platform remembered, folded into the day it happened on, once. */
    fun launch(start: ColdStart, at: Long) = update(at) { row, kept ->
        if (kept.any { day -> day.coldStarts.any { it.at == start.at } }) null
        else row.copy(coldStarts = (row.coldStarts + start).takeLast(COLD_STARTS_PER_DAY))
    }

    fun measurement(now: Long = clock()): PhoneMeasurement = measuredPhone(ledger.read(), dayKey(now), countedBytes())

    private fun addRadio(millis: Long, at: Long) = update(at) { row, _ -> row.copy(radioMillis = row.radioMillis + millis) }

    /** One change to [at]'s day, with the bytes that moved since the last one; a launch dated back to an earlier day takes none. */
    private fun update(at: Long, change: (DayMeasure, List<DayMeasure>) -> DayMeasure?) = ledger.record(at) { row, kept ->
        val changed = change(row, kept) ?: return@record null
        val counted = countedBytes()
        if (counted == null || kept.any { it.day > row.day }) changed
        else changed.copy(bytes = row.bytes + movedBytes(kept, counted), countedBytes = counted)
    }
}

/**
 * 204: the phone's own recorder. A socket Beacon opens is timed here against the day it happened in, and a launch is folded in once
 * from the platform's own start records; a background job and the time Keep connected holds the phone awake are counted where they
 * run. The week lives in memory and one background thread writes it, so no screen and no request
 * waits on a disk.
 */
internal object PhoneMetrics {
    private const val FILE = "phone-metrics.json"

    @Volatile private var meter: PhoneMeter? = null
    private val firstMeasurement = CompletableDeferred<PhoneMeter>()
    /** Whether the app's sockets currently use the modem, including when no activity is open. */
    @Volatile private var mobileRadio = false

    /** Reads the week once, folds in the launches the platform remembers, and counts this one — one write, in the background. */
    fun attach(context: Context) {
        if (meter != null) return
        val ledger = DayLedger(DayStore(File(context.applicationContext.filesDir, FILE)))
        val started = PhoneMeter(ledger, mobileRadio = { mobileRadio }, countedBytes = ::countedBytes)
        refreshTransport(context)
        context.getSystemService(ConnectivityManager::class.java)?.let { manager ->
            runCatching {
                manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                        if (manager.boundNetworkForProcess == null) {
                            mobileRadio = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                        }
                    }

                    override fun onLost(network: Network) {
                        if (manager.boundNetworkForProcess == null) mobileRadio = false
                    }
                })
            }
        }
        ledger.initializeStarts(load = {
            for (launch in platformStarts(context)) started.launch(launch.start, launch.at)
        }, ready = { firstMeasurement.complete(started) })
        meter = started
    }

    /** Reads the network this app's sockets use once: the process's own network when it is bound to one, else the phone's default. */
    fun refreshTransport(context: Context) { mobileRadio = modemInUse(context) }

    fun socket() = meter?.socket()

    fun flush() = meter?.stop()

    fun jobRan() = meter?.jobRan()

    /** Beacon held the phone awake for [millis]. */
    fun awake(millis: Long) = meter?.awake(millis)

    /** Today's figures, from memory: a screen reads this while it composes and never waits on the file. */
    suspend fun measurement(): PhoneMeasurement = firstMeasurement.await().measurement()

    private fun countedBytes(): Long? {
        val uid = android.os.Process.myUid()
        val received = android.net.TrafficStats.getUidRxBytes(uid)
        val sent = android.net.TrafficStats.getUidTxBytes(uid)
        return if (received < 0L || sent < 0L) null else received + sent
    }

    /** Whether the network the app talks over is the mobile one, which is the only time a socket costs mobile radio time. */
    private fun modemInUse(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val network = manager.boundNetworkForProcess ?: manager.activeNetwork ?: return@runCatching false
        manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
    }.getOrDefault(false)

    /**
     * 204: Android's own start records, folded into the day each launch happened on. A launch is identified by its own monotonic
     * stamp, so the platform history this phone reads again on the next start adds nothing twice; a cold start is measured from the
     * app's first code to the first frame it drew, in milliseconds (Must 4: the platform's own numbers are nanoseconds).
     */
    private fun platformStarts(context: Context): List<Launch> =
        if (Build.VERSION.SDK_INT >= 36) coldStarts(context) else emptyList()

    @RequiresApi(36)
    private fun coldStarts(context: Context): List<Launch> = runCatching {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val nowMillis = System.currentTimeMillis()
        // The same clock the platform's timestamps come from: System.nanoTime() is clock-monotonic on Android, as they are.
        val nowNanos = System.nanoTime()
        manager.getHistoricalProcessStartReasons(COLD_STARTS_PER_DAY).mapNotNull { info ->
            if (info.startType != ApplicationStartInfo.START_TYPE_COLD) return@mapNotNull null
            val began = info.startupTimestamps[ApplicationStartInfo.START_TIMESTAMP_APPLICATION_ONCREATE]
                ?: info.startupTimestamps[ApplicationStartInfo.START_TIMESTAMP_LAUNCH]
            val drawn = info.startupTimestamps[ApplicationStartInfo.START_TIMESTAMP_FIRST_FRAME]
                ?: info.startupTimestamps[ApplicationStartInfo.START_TIMESTAMP_FULLY_DRAWN]
            if (began == null || drawn == null) null else launchOf(began, drawn, nowMillis, nowNanos)
        }
    }.getOrDefault(emptyList())
}
