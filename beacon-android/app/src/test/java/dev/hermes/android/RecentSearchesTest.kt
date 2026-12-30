package dev.hermes.android

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 107: what one account searched for is on this phone until it signs out or another account takes its place. */
class RecentSearchesTest {
    /** In memory: Android's own file store can't replace its file in a unit test on Windows. NativeAuthLifetimeTest runs the real one. */
    private val store = object : DataStore<Preferences> {
        private val lock = Mutex()
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            lock.withLock { transform(data.value).also { data.value = it } }
    }

    /** What an app opened now reads from the phone. */
    private fun reopened(): List<String> = runBlocking {
        val work = CoroutineScope(coroutineContext + Job())
        val searches = RecentSearches(store, work)
        searches.load()
        work.coroutineContext.job.children.toList().joinAll()
        searches.shown.value.also { work.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun searchesAreKeptThenGoneWithTheAccountAndStayGone() = runBlocking {
        val work = CoroutineScope(coroutineContext + Job())
        val searches = RecentSearches(store, work)
        searches.load()
        searches.record("dentist")
        searches.record("passport renewal")
        work.coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf("passport renewal", "dentist"), searches.shown.value)
        assertEquals("kept for the next start", listOf("passport renewal", "dentist"), reopened())

        searches.clear()
        assertEquals(emptyList<String>(), searches.shown.value)
        searches.load()
        work.coroutineContext.job.children.toList().joinAll()
        assertEquals("opening the list again brings nothing back", emptyList<String>(), searches.shown.value)
        assertEquals("nor does a restart", emptyList<String>(), reopened())

        searches.record("flights")
        work.coroutineContext.job.children.toList().joinAll()
        assertEquals("the next account starts its own", listOf("flights"), reopened())
        work.coroutineContext.job.cancelAndJoin()
    }

    /** The sign-out lands while the last search is still being saved and the list is still being read. */
    @Test fun aSaveOrAReadStillOnItsWayDoesNotBringThemBack() = runBlocking {
        val work = CoroutineScope(coroutineContext + Dispatchers.Unconfined + Job())
        RecentSearches(store, work).apply { record("dentist") }
        val searches = RecentSearches(store, work)
        searches.load()
        searches.record("passport renewal")
        launch(start = CoroutineStart.UNDISPATCHED) { searches.clear() }.join()
        work.coroutineContext.job.children.toList().joinAll()
        assertEquals(emptyList<String>(), searches.shown.value)
        assertEquals(emptyList<String>(), reopened())
        work.coroutineContext.job.cancelAndJoin()
    }

    /** Sign-out, an account change and a phone removed on the computer all go through forgetScreens; the sign-out itself is run by NativeAuthLifetimeTest. */
    @Test fun everyWayAnAccountLeavesForgetsThem() {
        val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        val vm = File(module, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
        val forget = vm.substringAfter("    private suspend fun forgetScreens(", "").substringBefore("\n    }\n")
        assertTrue(forget.contains("searches.clear()"))
        assertTrue("an account change", vm.contains("previousAccount?.takeIf { !it.sameAccount(next.scope) }?.let { dropNotSentYet(); forgetScreens(it, chats = false) }"))
    }
}
