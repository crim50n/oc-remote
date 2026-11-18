package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class SubagentRefreshBudgetTest {
    private fun activity(child: String, lifecycle: SubagentLifecycle = SubagentLifecycle.UNKNOWN) =
        SubagentActivity(SubagentSessionTarget("server", "parent", child), "agent", "Task", null, lifecycle)

    @Test fun unknownEvidenceHasFourAttemptsEvenWhenNetworkNeverResponds() {
        val budget = SubagentRefreshBudget()
        val activities = mapOf("call" to activity("child"))
        val keys = mapOf("child" to listOf("call"))
        repeat(4) { assertEquals(listOf("child"), budget.select(activities, keys)) }
        repeat(10) { assertTrue(budget.select(activities, keys).isEmpty()) }
        budget.reset() // entry/reconnect has a fresh bounded recovery opportunity
        assertEquals(listOf("child"), budget.select(activities, keys))
    }

    @Test fun resumeRearmsUnknownButRepeatedSameInvocationDoesNot() {
        val budget = SubagentRefreshBudget()
        val activity = mapOf("call" to activity("child"))
        repeat(4) { budget.select(activity, mapOf("child" to listOf("call"))) }
        assertTrue(budget.select(activity, mapOf("child" to listOf("call"))).isEmpty())
        assertEquals(listOf("child"), budget.select(activity, mapOf("child" to listOf("call", "resume"))))
    }

    @Test fun idleParentDoesNotStopRunningOrWaitingChildRecoveryAndChildDuplicatesCollapse() {
        for (state in listOf(SubagentLifecycle.RUNNING, SubagentLifecycle.WAITING)) {
            val budget = SubagentRefreshBudget()
            val activities = mapOf("first" to activity("child", state), "resume" to activity("child", state))
            repeat(20) {
                assertEquals(listOf("child"), budget.select(activities, mapOf("child" to listOf("first", "resume"))))
            }
        }
    }

    @Test fun eachPassHasEightReadsAndRotationCoversTheScopedFamily() {
        val budget = SubagentRefreshBudget()
        val activities = (0 until 24).associate { "call-$it" to activity("child-$it", SubagentLifecycle.RUNNING) }
        val keys = (0 until 24).associate { "child-$it" to listOf("call-$it") }
        val selected = (0 until 3).flatMap {
            budget.select(activities, keys).also { assertEquals(8, it.size) }
        }
        assertEquals(24, selected.distinct().size)
        assertTrue(budget.select(mapOf("ended" to activity("ended", SubagentLifecycle.COMPLETED)),
            mapOf("ended" to listOf("ended"))).isEmpty())
    }

    @Test fun authoritativeBackgroundChildrenRecoverWithoutCardsAndShareTheEightReadBudget() {
        val budget = SubagentRefreshBudget()
        val activities = (0 until 8).associate { "call-$it" to activity("card-$it", SubagentLifecycle.RUNNING) }
        val keys = (0 until 8).associate { "card-$it" to listOf("call-$it") }
        val background = (0 until 16).map { "background-$it" }
        val selected = (0 until 3).flatMap {
            budget.select(activities, keys, background).also { assertEquals(8, it.size) }
        }
        assertEquals((keys.keys + background).toSet(), selected.toSet())
        val cardless = SubagentRefreshBudget()
        repeat(10) {
            assertEquals(listOf("unloaded-child"),
                cardless.select(emptyMap(), emptyMap(), listOf("unloaded-child", "unloaded-child")))
        }
    }
}
