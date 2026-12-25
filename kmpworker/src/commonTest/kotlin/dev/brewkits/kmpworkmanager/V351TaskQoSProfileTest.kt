package dev.brewkits.kmpworkmanager

import dev.brewkits.kmpworkmanager.background.domain.Constraints
import dev.brewkits.kmpworkmanager.background.domain.TaskPriority
import dev.brewkits.kmpworkmanager.background.domain.TaskQoSProfile
import dev.brewkits.kmpworkmanager.background.domain.TaskRequest
import dev.brewkits.kmpworkmanager.background.domain.attemptCapFor
import dev.brewkits.kmpworkmanager.background.domain.withProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class V351TaskQoSProfileTest {

    @Test
    fun withProfile_changesOnlyConstraintsAndPriority() {
        val request = TaskRequest(
            workerClassName = "W",
            inputJson = "{}",
            constraints = Constraints(requiresCharging = true),
            isIdempotent = false,
            tags = setOf("t"),
            deadlineMs = 5,
            mergeOutputFromPreviousStep = true
        )
        for (profile in TaskQoSProfile.entries) {
            assertEquals(
                request.copy(constraints = profile.constraints, priority = profile.priority),
                request.withProfile(profile)
            )
        }
    }

    @Test
    fun profilesMeanWhatTheirNamesSay() {
        with(TaskQoSProfile.MEDIA_UPLOAD_OVER_WIFI) {
            assertTrue(constraints.requiresUnmeteredNetwork && constraints.isHeavyTask)
            assertEquals(TaskPriority.HIGH, priority)
        }
        with(TaskQoSProfile.META_SYNC_BACKGROUND) {
            assertTrue(constraints.requiresNetwork && !constraints.requiresUnmeteredNetwork && !constraints.isHeavyTask)
            assertEquals(TaskPriority.LOW, priority)
        }
        assertEquals(TaskPriority.CRITICAL, TaskQoSProfile.CRITICAL_DEFERRED.priority)
        assertEquals(Int.MAX_VALUE, attemptCapFor(TaskQoSProfile.CRITICAL_DEFERRED.constraints.maxRetries))
    }

    /** Allowing more retries must never allow fewer runs — which is what the overflow did. */
    @Test
    fun attemptCap_neverShrinksAsMaxRetriesGrows() {
        assertNull(attemptCapFor(-1))
        val caps = listOf(0, 1, 5, Int.MAX_VALUE - 1, Int.MAX_VALUE).map { attemptCapFor(it)!! }
        assertEquals(caps.sorted(), caps)
        assertEquals(1, caps.first())
    }
}
