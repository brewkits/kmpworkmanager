package dev.brewkits.kmpworkmanager.sample

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.brewkits.kmpworkmanager.background.domain.ExistingPolicy
import dev.brewkits.kmpworkmanager.sample.ui.DemoScenariosScreen
import org.junit.Rule
import org.junit.Test

/** The cards of the "New in 3.6.0" section schedule what they say. */
class Release360DemosTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val scheduler = SpyBackgroundTaskScheduler()

    private fun tap(card: String) {
        composeTestRule.setContent { DemoScenariosScreen(scheduler = scheduler) }
        composeTestRule.onNodeWithText(card).performScrollTo().performClick()
    }

    private fun awaitCalls(done: () -> Boolean) = composeTestRule.waitUntil(timeoutMillis = 5_000) { done() }

    @Test
    fun appendCard_appendsToTheOutbox() {
        tap("Outbox: Append One Item")
        awaitCalls { scheduler.chainCalls.size == 1 }
        val call = scheduler.chainCalls.single()
        assert(call.id == "demo-outbox" && call.policy == ExistingPolicy.APPEND) { "$call" }
    }

    @Test
    fun burstCard_appendsTenItems() {
        tap("Outbox: Burst of 10 Appends")
        awaitCalls { scheduler.chainCalls.size == 10 }
        assert(scheduler.chainCalls.all { it.policy == ExistingPolicy.APPEND })
    }

    @Test
    fun cancelCard_cancelsBeforeItAppends() {
        tap("Outbox: Cancel, Then Append")
        awaitCalls { scheduler.chainCalls.size == 1 }
        assert("demo-outbox" in scheduler.cancelledIds)
    }

    @Test
    fun retryCard_schedulesAChain() {
        tap("Retry Budget per Step")
        awaitCalls { scheduler.chainCalls.any { it.id == "demo-retry-per-step" } }
    }

    @Test
    fun blockedUrlCard_schedulesTheRequest() {
        tap("Security: Blocked Metadata URL")
        awaitCalls { scheduler.enqueueCalls.any { it.id == "demo-blocked-url" } }
    }

    @Test
    fun timingCard_enqueuesFiftyTasks() {
        tap("Performance: Time 50 Enqueues")
        awaitCalls { scheduler.enqueueCalls.size == 50 }
    }
}
