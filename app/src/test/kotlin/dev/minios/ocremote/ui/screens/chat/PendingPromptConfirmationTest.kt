package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.repository.PendingPromptRecord
import dev.minios.ocremote.domain.model.Message
import dev.minios.ocremote.domain.model.MessageWithParts
import dev.minios.ocremote.domain.model.TimeInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PendingPromptConfirmationTest {
    private fun record(id: String) = PendingPromptRecord(id, "chat", listOf(PromptPart("text", text = "local")),
        serverId = "server", createdAt = 1, uncertain = true)
    private fun message(record: PendingPromptRecord) = MessageWithParts(
        Message.User(record.messageId, record.sessionId, time = TimeInfo(1)), emptyList())

    @Test fun sevenOldCopiesOutsideLoadedWindowAreConfirmedInTwoBoundedPasses() = runTest {
        val confirmer = PendingPromptConfirmation(now = { 1000 })
        val records = (1..7).map { record("old-$it") }
        val reads = mutableListOf<String>()
        suspend fun read(record: PendingPromptRecord): MessageWithParts {
            reads += record.messageId; return message(record)
        }
        val first = confirmer.confirm(records, "server", "chat", { true }, ::read)
        assertEquals(records.take(4).map { it.messageId }.toSet(), first)
        val second = confirmer.confirm(records.filterNot { it.messageId in first }, "server", "chat", { true }, ::read)
        assertEquals(records.drop(4).map { it.messageId }.toSet(), second)
        assertEquals(7, reads.size)
        assertEquals(7, reads.distinct().size)
    }

    @Test fun missingOrFailedReadsKeepCopiesAndDoNotStarveLaterRecords() = runTest {
        var now = 1000L
        val confirmer = PendingPromptConfirmation(now = { now }, perPass = 2)
        val records = (1..3).map { record("old-$it") }
        val reads = mutableListOf<String>(); var failures = 0
        val first = confirmer.confirm(records, "server", "chat", { true }, {
            reads += it.messageId; throw java.io.IOException("unknown delivery")
        }, { failures++ })
        assertTrue(first.isEmpty()); assertEquals(2, failures)
        val later = confirmer.confirm(records, "server", "chat", { true }, {
            reads += it.messageId; message(it)
        })
        assertEquals(setOf("old-3"), later)
        assertEquals(listOf("old-1", "old-2", "old-3"), reads)
        assertTrue(confirmer.confirm(records, "server", "chat", { true }, { error("Too early") }).isEmpty())
        now += 30_001
        assertEquals(setOf("old-1", "old-2"),
            confirmer.confirm(records, "server", "chat", { true }, { message(it) }))
    }

    @Test fun wrongIdentityAssistantAndMalformedRoleNeverConfirmLocalCopy() = runTest {
        val record = record("one")
        val invalid = listOf(
            message(record.copy(messageId = "other")),
            message(record.copy(sessionId = "other")),
            MessageWithParts(Message.Assistant("one", "chat", time = TimeInfo(1), parentId = "parent"), emptyList()),
            MessageWithParts(Message.User("one", "chat", role = "assistant", time = TimeInfo(1)), emptyList()),
        )
        for (response in invalid) {
            assertTrue(PendingPromptConfirmation().confirm(listOf(record), "server", "chat", { true }, { response }).isEmpty())
        }
    }

    @Test fun OnlyUncertainCopiesFromExactServerAndSessionAreRead() = runTest {
        val original = record("one")
        val records = listOf(original, original.copy(messageId = "other-server", serverId = "other"),
            original.copy(messageId = "other-chat", sessionId = "other"), original.copy(messageId = "fresh", uncertain = false))
        val reads = mutableListOf<String>()
        val confirmer = PendingPromptConfirmation()
        assertTrue(confirmer.confirm(records, "server", "chat", { false }, { error("Inactive") }).isEmpty())
        val result = confirmer.confirm(records, "server", "chat", { true }, { reads += it.messageId; message(it) })
        assertEquals(setOf("one"), result); assertEquals(listOf("one"), reads)
    }

    @Test fun targetChangeDiscardsEntirePassIncludingEarlierPositiveRead() = runTest {
        var valid = true; var count = 0
        val result = PendingPromptConfirmation().confirm(listOf(record("one"), record("two")), "server", "chat", { valid }, {
            if (++count == 2) valid = false
            message(it)
        })
        assertTrue(result.isEmpty())
    }

    @Test fun concurrentPassDoesNotDuplicateGetAndCancellationReleasesGate() = runTest {
        var now = 1000L
        val confirmer = PendingPromptConfirmation(now = { now })
        val entered = CompletableDeferred<Unit>()
        val first = async {
            confirmer.confirm(listOf(record("one")), "server", "chat", { true }, {
                entered.complete(Unit); awaitCancellation()
            })
        }
        entered.await()
        assertTrue(confirmer.confirm(listOf(record("one")), "server", "chat", { true }, { error("Duplicate") }).isEmpty())
        first.cancelAndJoin()
        now += 30_001
        assertEquals(setOf("one"), confirmer.confirm(listOf(record("one")), "server", "chat", { true }, { message(it) }))
    }
}
