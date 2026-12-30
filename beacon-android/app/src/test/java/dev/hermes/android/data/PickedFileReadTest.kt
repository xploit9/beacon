package dev.hermes.android.data

import org.junit.Assert.*
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** UX-REVIEW2-129 P2-6 (Root msg_4a122c35de3a): a picked file the phone can't read says so; it never blames Hermes or the connection. */
class PickedFileReadTest {
    @Test fun aSharedDocumentUsesABoundedCopyBeforeAdoption() {
        val share = java.io.File("src/main/java/dev/hermes/android/share/SharedContent.kt").readText().substringAfter("private suspend fun keepShareFile")
        assertTrue("an untrusted provider size cannot authorize an unlimited cache write",
            "copyPickedUri(" in share.substringBefore("ChatAttachmentStore.picked("))
    }

    @Test fun aLyingOrUnknownProviderSizeStopsOnTheFirstExcessByte() = kotlinx.coroutines.runBlocking {
        val cap = 32 * 1024L + 2
        for (length in listOf(cap - 1, cap, cap + 30)) {
            val input = java.io.ByteArrayInputStream(ByteArray(length.toInt()))
            val output = java.io.ByteArrayOutputStream()
            val failure = runCatching {
                dev.hermes.android.share.copyPickedFile(input, output, cap)
            }.exceptionOrNull()
            if (length > cap) {
                assertEquals(cap, (failure as AttachmentTooLarge).limitBytes)
                assertEquals(29, input.available())
                assertTrue(output.size() <= cap)
            } else {
                assertNull(failure)
                assertEquals(length.toInt(), output.size())
            }
        }
    }

    private fun line(failure: () -> Unit): String = appErrorText(requireNotNull(runCatching(failure).exceptionOrNull()))

    @Test fun eachLocalReadFailureSaysThePhoneCannotOpenTheFile() {
        val failures = mapOf<String, () -> Unit>(
            "provider refuses (security)" to { pickedStream { throw SecurityException("Permission Denial: no access to content://media/external/file/1408") } },
            "file gone" to { pickedStream { throw FileNotFoundException("No content provider: content://missing-fixture/not-found") } },
            "no stream" to { pickedStream { null } },
            "name read refused" to { phoneRead<Any?> { throw SecurityException("no access") } },
            "read error mid-file" to { phoneRead { throw IOException("EIO") } },
            "provider rejects the uri" to { phoneRead<Any?> { throw IllegalArgumentException("Unknown URI content://example.com/1") } },
            "provider can't open it" to { pickedStream { throw UnsupportedOperationException("No streams") } },
        )
        for ((case, failure) in failures) {
            assertEquals(case, ATTACHMENT_UNREADABLE_LINE, line(failure))
            assertNotEquals(case, APP_CONNECTION_ERROR, line(failure))
        }
        assertEquals("Can't open this file on this phone.", ATTACHMENT_UNREADABLE_LINE)
    }

    @Test fun aReadableStreamAndOtherFailuresPassThrough() {
        val stream: InputStream = "ok".byteInputStream()
        assertEquals("ok", pickedStream { stream }.bufferedReader().use { it.readText() })
        // Cancellation stays the very same cancellation, never wrapped or swallowed (REVIEW-DELTA13 item 10), and a network failure elsewhere still says the connection.
        val left = kotlinx.coroutines.CancellationException("left")
        assertSame(left, runCatching { phoneRead<Unit> { throw left } }.exceptionOrNull())
        assertEquals(APP_CONNECTION_ERROR, appErrorText(IOException("socket closed")))
    }

    @Test fun aProviderFailingOnCloseIsThePhonesFailure() {
        val close = IOException("provider close failed")
        val input = object : java.io.ByteArrayInputStream(byteArrayOf(1)) {
            override fun close() { throw close }
        }
        assertEquals(ATTACHMENT_UNREADABLE_LINE, line {
            pickedStream { input }.use { assertEquals(1, it.read()) }
        })

        val localWrite = IOException("local output failed")
        val failure = runCatching { pickedStream { input }.use { throw localWrite } }.exceptionOrNull()
        assertSame(localWrite, failure)
        assertSame(close, failure?.suppressed?.single()?.cause)

        val cancelled = kotlinx.coroutines.CancellationException("provider cancelled")
        val cancelledInput = object : java.io.ByteArrayInputStream(byteArrayOf(1)) {
            override fun close() { throw cancelled }
        }
        assertSame(cancelled, runCatching { pickedStream { cancelledInput }.use {} }.exceptionOrNull())
    }

    // REVIEW-DELTA13 item 9: the provider answers the query, then fails while its cursor is read (an invalidated cursor window): still the phone's failure.
    @Test fun aProviderFailingWhileItsCursorIsReadIsThePhonesFailure() {
        fun cursor(failAt: String = "") = java.lang.reflect.Proxy.newProxyInstance(android.database.Cursor::class.java.classLoader, arrayOf(android.database.Cursor::class.java)) { _, method, args ->
            if (method.name == failAt) throw IllegalStateException("Couldn't read row 0, col 0 from CursorWindow")
            when (method.name) {
                "moveToFirst" -> true
                "getColumnIndex" -> if (args?.get(0) == android.provider.OpenableColumns.DISPLAY_NAME) 0 else 1
                "getString" -> "synthetic.txt"
                "isNull" -> false
                "getLong" -> 3L
                else -> null
            }
        } as android.database.Cursor
        for (step in listOf("moveToFirst", "getColumnIndex", "getString", "isNull", "getLong"))
            assertEquals(step, ATTACHMENT_UNREADABLE_LINE, line { pickedDetails { cursor(failAt = step) } })
        assertEquals("synthetic.txt" to 3L, pickedDetails { cursor() })
        assertEquals("" to null, pickedDetails { null })
    }
}
