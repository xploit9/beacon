package dev.hermes.android.data

import android.app.job.JobInfo
import android.app.job.JobScheduler
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Row 187: beside the day's small prefetch, a second job prepares the last 30 chats, only on the charger, on Wi-Fi and with the phone unused. */
@RunWith(AndroidJUnit4::class)
class ChatWarmJobDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))

    @After fun noJobStays() { DAY_AND_NIGHT.forEach(scheduler::cancel) }

    @Test fun theNightRunWaitsForTheChargerWifiAndAnUnusedPhone() {
        DAY_AND_NIGHT.forEach(scheduler::cancel)
        ChatWarmJob.schedule(context, "https://warm.example.com")
        val day = requireNotNull(scheduler.getPendingJob(7300))
        assertFalse("the day's prefetch does not wait for the charger", day.isRequireCharging)
        val night = scheduler.getPendingJob(7301)
        assertNotNull("a job for the night", night)
        assertTrue(night!!.isRequireCharging)
        assertTrue(night.isRequireDeviceIdle)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, night.networkType)
        assertTrue("it comes back every night", night.isPeriodic)
        // Another server takes both jobs over; the same one leaves the running period alone.
        ChatWarmJob.schedule(context, "https://other.example.com")
        assertEquals(listOf("https://other.example.com", "https://other.example.com"),
            DAY_AND_NIGHT.map { requireNotNull(scheduler.getPendingJob(it)).extras.getString("origin") })
    }

    private companion object { val DAY_AND_NIGHT = listOf(7300, 7301) }
}
