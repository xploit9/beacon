package dev.hermes.android.uiux.platform

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.ContextCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

class PlatformPreapprovalProbeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun abandonNamedSyntheticSession() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("native_ui_probe") == "1")
        val app = compose.activity.applicationContext
        val installer = app.packageManager.packageInstaller
        val sessions = installer.mySessions.filter { it.appPackageName == app.packageName }
        sessions.forEach { installer.abandonSession(it.sessionId) }
        check(installer.mySessions.none { it.appPackageName == app.packageName })
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("session_cleanup", "abandoned=${sessions.size} remaining=0")
        })
    }

    @Test fun abandonThisSyntheticSession() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("native_ui_probe") == "1")
        val named = args.getString("synthetic_session")
        org.junit.Assume.assumeTrue("Run with synthetic_session=<id>", named != null)
        val id = named!!.toInt()
        val app = compose.activity.applicationContext
        val installer = app.packageManager.packageInstaller
        installer.getSessionInfo(id)?.let { session ->
            check(session.appPackageName == app.packageName && session.installerPackageName == app.packageName)
            installer.abandonSession(id)
        }
    }

    @Test fun theInstallerAnswersAPreapprovalRequest() {
        check(InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1")
        val app = compose.activity.applicationContext
        val answers = ArrayBlockingQueue<Intent>(1)
        val action = "dev.hermes.android.PREAPPROVAL_PROBE"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { answers.offer(intent) }
        }
        ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val installer = app.packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        })
        try {
            val sender = PendingIntent.getBroadcast(app, id, Intent(action).setPackage(app.packageName),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender
            installer.openSession(id).use { session ->
                session.requestUserPreapproval(PackageInstaller.PreapprovalDetails.Builder().setPackageName(app.packageName).setLabel("Beacon 1.2.11")
                    .setLocale(android.icu.util.ULocale.getDefault()).build(), sender)
            }
            val answer = answers.poll(30, TimeUnit.SECONDS)
            val status = answer?.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE) ?: Int.MIN_VALUE
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("preapproval_probe", "status=$status message=${answer?.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
            })
            assertEquals("Android did not offer preapproval", PackageInstaller.STATUS_PENDING_USER_ACTION, status)
        } finally {
            installer.abandonSession(id)
            app.unregisterReceiver(receiver)
        }
    }
}
