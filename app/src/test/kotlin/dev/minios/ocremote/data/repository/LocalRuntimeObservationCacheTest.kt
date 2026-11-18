package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.LocalRuntimeInstallation
import dev.minios.ocremote.domain.model.LocalRuntimeProbeFailure
import dev.minios.ocremote.domain.model.LocalRuntimePresence
import dev.minios.ocremote.domain.model.LocalServerChannel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LocalRuntimeObservationCacheTest {
    private fun snapshot(version: String = "1.18.4") = LocalRuntimeSnapshot(
        LocalRuntimeInstallation(version, LocalServerChannel.V1, "legacy"), null, "stopped",
    )

    @Test fun coldStartHintIsImmediatelyVisibleButStillGetsAFreshBackgroundProbe() = runTest {
        val installed = snapshot().installation
        val cache = LocalRuntimeObservationCache(installed)
        assertEquals(installed, cache.snapshot?.installation)
        assertEquals("unknown", cache.snapshot?.runningState)
        assertNull(cache.snapshot?.ownedProcess)
        assertFalse(cache.hasObservation)
        var probes = 0
        val failure = LocalRuntimeProbeException(LocalRuntimeProbeFailure.TIMEOUT)
        assertTrue(cache.read("current-config") { probes++; Result.failure(failure) }.isFailure)
        assertEquals(1, probes)
        assertEquals(installed, cache.snapshot?.installation)
        cache.read("current-config") { error("A failed background check must not repeat on Home return") }
        assertEquals(1, probes)
    }

    @Test fun navigationAndRecreatedConsumersReuseOneProbeUntilExplicitCheck() = runTest {
        val cache = LocalRuntimeObservationCache()
        var probes = 0
        suspend fun enterHome(force: Boolean = false) = cache.read("same-config", force) {
            probes++
            Result.success(snapshot())
        }
        repeat(20) { assertEquals("1.18.4", enterHome().getOrThrow().installation.version) }
        assertEquals(1, probes)
        enterHome(force = true)
        assertEquals(2, probes)
        enterHome()
        assertEquals(2, probes)
    }

    @Test fun processMemorySurvivesHomeReturnsButIsDiscardedWhenTheProcessStops() = runTest {
        val cache = LocalRuntimeObservationCache()
        cache.read("config") { Result.success(snapshot().copy(runningState = "running", residentBytes = 384_000_000)) }
        repeat(5) {
            assertEquals(384_000_000L, cache.read("config") { error("No repeated probe on Home") }.getOrThrow().residentBytes)
        }
        cache.rememberProcess("stopped")
        assertNull(cache.snapshot?.residentBytes)
        assertNull(cache.read("config") { error("Stop retains the installation") }.getOrThrow().residentBytes)
        assertEquals("1.18.4", cache.snapshot?.installation?.version)
    }

    @Test fun failedExplicitCheckKeepsKnownInstallationAndFailureWithoutRetryOnResume() = runTest {
        val cache = LocalRuntimeObservationCache()
        cache.read("config") { Result.success(snapshot()) }
        val failure = LocalRuntimeProbeException(LocalRuntimeProbeFailure.TIMEOUT)
        assertSame(failure, cache.read("config", true) { Result.failure(failure) }.exceptionOrNull())
        assertEquals("1.18.4", cache.snapshot?.installation?.version)
        assertSame(failure, cache.read("config") { error("Resume must not probe") }.exceptionOrNull())
    }

    @Test fun configPackageAndControllerChangesInvalidateWithoutTtl() = runTest {
        val cache = LocalRuntimeObservationCache()
        var count = 0
        suspend fun read(key: String) = cache.read(key) { count++; Result.success(snapshot()) }
        read("pkg1:configA"); read("pkg1:configA")
        assertEquals(1, count)
        read("pkg1:configB")
        read("pkg2:configB")
        cache.invalidate()
        read("pkg2:configB")
        assertEquals(4, count)
    }

    @Test fun simultaneousOrdinaryReadsCoalesce() = runTest {
        val cache = LocalRuntimeObservationCache()
        val release = CompletableDeferred<Unit>()
        var count = 0
        val reads = List(10) { async { cache.read("config") { count++; release.await(); Result.success(snapshot()) } } }
        runCurrent()
        assertEquals(1, count)
        release.complete(Unit)
        reads.forEach { it.await().getOrThrow() }
        assertEquals(1, count)
    }

    @Test fun cancelledProbeCannotPublishEvenIfUnderlyingCallbackFinishesLate() = runTest {
        val cache = LocalRuntimeObservationCache()
        val release = CompletableDeferred<Unit>()
        val old = launch {
            cache.read("old") { withContext(NonCancellable) { release.await() }; Result.success(snapshot("1.0.0")) }
        }
        runCurrent()
        old.cancel()
        release.complete(Unit)
        old.join()
        assertNull(cache.snapshot)
        cache.read("new") { Result.success(snapshot()) }
        assertEquals("1.18.4", cache.snapshot?.installation?.version)
    }

    @Test fun invalidatedInFlightProbeCannotRefillCache() = runTest {
        val cache = LocalRuntimeObservationCache()
        val release = CompletableDeferred<Unit>()
        val old = async { cache.read("config") { release.await(); Result.success(snapshot("1.0.0")) } }
        runCurrent()
        cache.invalidate()
        release.complete(Unit)
        old.await()
        assertNull(cache.snapshot)
        cache.read("config") { Result.success(snapshot()) }
        assertEquals("1.18.4", cache.snapshot?.installation?.version)
    }

    @Test fun knownPackageRemovalForgetsTheOldInstallation() = runTest {
        val cache = LocalRuntimeObservationCache()
        cache.read("installed-package") { Result.success(snapshot()) }
        cache.invalidate(forgetInstallation = true)
        assertNull(cache.snapshot)
        cache.read("replacement-package") { Result.failure(LocalRuntimeProbeException(LocalRuntimeProbeFailure.TIMEOUT)) }
        assertNull(cache.snapshot)
    }

    @Test fun innerVersionTimeoutKeepsKnownInstallationButUsesFreshProcessAndLockFacts() = runTest {
        val cache = LocalRuntimeObservationCache()
        cache.read("config") { Result.success(snapshot()) }
        val incomplete = LocalRuntimeSnapshot(LocalRuntimeInstallation(
            presence = LocalRuntimePresence.PRESENT, controllerReady = false, lifecycleBusy = true,
        ), null, "unknown")
        val result = cache.read("config", force = true) { Result.success(incomplete) }
        assertEquals(LocalRuntimeProbeFailure.UNAVAILABLE, (result.exceptionOrNull() as LocalRuntimeProbeException).reason)
        assertEquals("1.18.4", cache.snapshot?.installation?.version)
        assertEquals("unknown", cache.snapshot?.runningState)
        assertTrue(cache.snapshot!!.installation.lifecycleBusy)
        assertFalse(cache.snapshot!!.installation.controllerReady)
        assertTrue(cache.read("config") { error("No automatic retry after inner timeout") }.isFailure)
    }
}
