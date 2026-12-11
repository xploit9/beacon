package dev.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.Scope
import dev.hermes.android.data.AppCipher
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.AuthStore
import dev.hermes.android.data.DataLockTiming
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.data.ProjectionDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Debug timing probe for the two app locks. It drives the real cache and the real encrypted auth store at the app's own
 * streaming cadence and prints medians/maxima to logcat (tag PAR_DATA_TIMING). It is a contention model, never owner data.
 */
class ParDataTimingDeviceTest {
    private fun scope(chat: String) = Scope("https://timing.example", "synthetic-owner", "default", chat, "fixture")

    @Test(timeout = 180_000) fun lockWaitAndHoldAtStreamingDraftAndColdStartLoad() = runBlocking<Unit> {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, ProjectionDb::class.java).build()
        try {
            val cache = ProjectionCache(db, AppCipher())
            val chats = (0 until 12).map { scope("chat-$it") }
            for (chat in chats) { cache.write(chat, "session", "{\"messages\":[]}"); cache.write(chat, "draft", "draft words", true) }
            val stream = scope("streaming-chat")
            cache.write(stream, "session", "{\"messages\":[]}")

            DataLockTiming.reset()
            val stop = AtomicBoolean(false)
            val frames = launch(Dispatchers.IO) {
                for (index in 0 until 300) {
                    cache.write(stream, "live:$index", "{\"cursor\":\"$index\",\"text\":\"streamed words $index\"}")
                    cache.write(stream, "draft", "draft $index", true)
                    delay(200)
                }
            }
            val opens = launch(Dispatchers.IO) {
                while (!stop.get()) {
                    chats.forEach { chat -> cache.readMany(chat, listOf("session", "draft")) }
                    delay(20)
                }
            }
            frames.join()
            stop.set(true); opens.cancelAndJoin()
            val streamStats = DataLockTiming.snapshot()
            Log.i("PAR_DATA_TIMING", "stream=$streamStats")

            DataLockTiming.reset()
            val cold = ProjectionCache(db, AppCipher())
            chats.map { chat -> async(Dispatchers.IO) { cold.readMany(chat, listOf("session", "draft")) } }.awaitAll()
            Log.i("PAR_DATA_TIMING", "cold=" + DataLockTiming.snapshot())

            DataLockTiming.reset()
            val name = "timing-auth-${UUID.randomUUID()}"
            val context = object : ContextWrapper(app) { override fun getSharedPreferences(ignored: String, mode: Int) = app.getSharedPreferences(name, mode) }
            val store = AuthStore(context, AppCipher())
            val origin = "https://timing-auth.example"
            val auth = AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard",
                bearer = NativeBearerRecord("timing-access", "timing-refresh", 4_000_000_000L, origin, "owner", "default", "basic"))
            store.write(auth)
            repeat(200) { assertTrue(store.incidentAdmission(auth.scope()) != null) }
            Log.i("PAR_DATA_TIMING", "auth=" + DataLockTiming.snapshot())
            assertTrue("the probe collected cache samples", streamStats.getJSONObject("cache").getInt("n") > 0)
            store.clear(origin)
            assertTrue(app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
        } finally { db.close() }
    }
}
