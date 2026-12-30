package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.test.core.app.ActivityScenario
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * The compose rule's activity, closed without standing on Android's own scenario bookkeeping.
 *
 * A case that presses Home, takes the network away and brings Beacon back by the intent its notice sends can end with `ActivityScenario.close()`
 * throwing ("Current state was null unexpectedly. Last stage = STARTED") even though the test body and every assertion in it finished: the scenario
 * cannot find the activity's stage after those cycles. The case's claim is asserted before this point, and a teardown that cannot find the activity is
 * not a result about the app, so the close is allowed to fail while the case's own assertions stay untouched. A scenario that closes cleanly is closed
 * exactly as it always was.
 */
class ReturnableScenarioRule<A : ComponentActivity>(private val activityClass: Class<A>) : TestRule {
    private lateinit var scenario: ActivityScenario<A>
    private var instance: A? = null

    val activity: A get() = checkNotNull(instance) { "The case's activity is not up" }

    override fun apply(base: Statement, description: Description): Statement = object : Statement() {
        override fun evaluate() {
            scenario = ActivityScenario.launch(activityClass)
            scenario.onActivity { instance = it }
            try {
                base.evaluate()
            } finally {
                runCatching { scenario.close() }
            }
        }
    }
}

/** The compose rule [androidx.compose.ui.test.junit4.createAndroidComposeRule] makes, with the activity closed through [ReturnableScenarioRule]. */
fun <A : ComponentActivity> createReturnableComposeRule(activityClass: Class<A>) =
    AndroidComposeTestRule(ReturnableScenarioRule(activityClass)) { rule -> rule.activity }
