package dev.hermes.android.push

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** 501: the looks that follow a post Android may have dropped. */
@OptIn(ExperimentalCoroutinesApi::class)
class NoticeRepostTest {
    /** How many looks there were and when they ended, when the looks numbered in [dirty] had something to post. */
    private suspend fun TestScope.follow(vararg dirty: Int): Pair<Int, Long> {
        var looks = 0
        untilShown(this) { looks++ in dirty }?.join()
        return looks to currentTime
    }

    @Test fun nothingToPostStartsNothing() = runTest { assertEquals(1 to 0L, follow()) }

    @Test fun twoCleanLooksEndIt() = runTest { assertEquals(3 to 500L, follow(0)) }

    @Test fun aDirtyLookStartsTheCountAgain() = runTest { assertEquals(5 to 1_000L, follow(0, 2)) }

    @Test fun itEndsAtEightSeconds() = runTest { assertEquals(33 to 8_000L, follow(*IntArray(100) { it })) }
}
