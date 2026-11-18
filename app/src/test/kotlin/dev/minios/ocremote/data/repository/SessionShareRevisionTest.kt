package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.Session
import dev.minios.ocremote.domain.model.SseEvent
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SessionShareRevisionTest {
    private val initial = Session("source", title = "Original", directory = "/work", time = Session.Time(1, 2))
    private val share = Session.Share("https://public-fixture.example/s/id")

    @Test fun sharePatchIsFieldOnlyDoesNotInventTimeAndConsumesItsExactSourceRevision() {
        val reducer = EventReducer()
        reducer.upsertSession("server", initial)
        val revision = requireNotNull(reducer.captureSessionShareRevision("server", "source"))
        assertTrue(reducer.updateSessionShareIfUnchanged(revision, share))
        assertEquals(initial.copy(share = share), reducer.sessions.value.single())
        assertFalse(reducer.updateSessionShareIfUnchanged(revision, Session.Share("https://other.example/s/id")))
        assertEquals(initial.time, reducer.sessions.value.single().time)
    }

    @Test fun nullSharedNullAbaAtTheSameTimestampInvalidatesOldRevisionEvenWithEqualFinalSnapshot() {
        val reducer = EventReducer()
        reducer.upsertSession("server", initial)
        val revision = requireNotNull(reducer.captureSessionShareRevision("server", "source"))
        reducer.upsertSession("server", initial.copy(share = share))
        reducer.upsertSession("server", initial)
        assertEquals(initial, reducer.sessions.value.single())
        assertFalse(reducer.updateSessionShareIfUnchanged(revision, share))
        assertEquals(initial, reducer.sessions.value.single())
    }

    @Test fun equalSnapshotObservationIsConservativelyAConflictButOtherSessionWritesAreNot() {
        val reducer = EventReducer()
        reducer.upsertSession("server", initial)
        val revision = requireNotNull(reducer.captureSessionShareRevision("server", "source"))
        reducer.upsertSession("server", initial.copy(id = "other"))
        assertTrue(reducer.updateSessionShareIfUnchanged(revision, share))
        val next = requireNotNull(reducer.captureSessionShareRevision("server", "source"))
        reducer.upsertSession("server", initial.copy(share = share))
        assertFalse(reducer.updateSessionShareIfUnchanged(next, share))
    }

    @Test fun deleteAndBothClearPathsCannotReuseARevisionWhenAnIdenticalSessionIsRecreated() {
        val removals: List<(EventReducer) -> Unit> = listOf(
            { it.processEvent(SseEvent.SessionDeleted(initial), "server") },
            { it.clearForServer("server") }, { it.clearAll() },
        )
        for (remove in removals) {
            val reducer = EventReducer()
            reducer.upsertSession("server", initial)
            val revision = requireNotNull(reducer.captureSessionShareRevision("server", "source"))
            remove(reducer)
            assertNull(reducer.captureSessionShareRevision("server", "source"))
            assertFalse(reducer.updateSessionShareIfUnchanged(revision, share))
            reducer.upsertSession("server", initial)
            assertFalse(reducer.updateSessionShareIfUnchanged(revision, share))
            assertEquals(initial, reducer.sessions.value.single())
        }
    }

    @Test fun wrongServerCannotCaptureOrApplyARevision() {
        val reducer = EventReducer()
        reducer.upsertSession("server", initial)
        assertNull(reducer.captureSessionShareRevision("other-server", "source"))
        val revision = requireNotNull(reducer.captureSessionShareRevision("server", "source"))
        assertFalse(reducer.updateSessionShareIfUnchanged(revision.copy(serverId = "other-server"), share))
        assertEquals(initial, reducer.sessions.value.single())
    }

    @Test fun crossThreadSameTimestampMetadataAndUrlPatchCannotLoseMetadataOrOverrideAConflictingWrite() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(100) {
                val reducer = EventReducer()
                reducer.upsertSession("server", initial)
                val revision = requireNotNull(reducer.captureSessionShareRevision("server", "source"))
                val start = CountDownLatch(1)
                val patch = executor.submit<Boolean> {
                    check(start.await(5, TimeUnit.SECONDS))
                    reducer.updateSessionShareIfUnchanged(revision, share)
                }
                val metadata = executor.submit {
                    check(start.await(5, TimeUnit.SECONDS))
                    reducer.processEvent(SseEvent.SessionRenamed("source", "Concurrent", initial.time.updated), "server")
                }
                start.countDown()
                val applied = patch.get(5, TimeUnit.SECONDS)
                metadata.get(5, TimeUnit.SECONDS)
                val session = reducer.sessions.value.single()
                assertEquals("Concurrent", session.title)
                assertEquals(initial.time, session.time)
                assertEquals(if (applied) share else null, session.share)
            }
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }
}
