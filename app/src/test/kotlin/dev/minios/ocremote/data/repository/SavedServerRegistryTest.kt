package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.ServerConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SavedServerRegistryTest {
    @Test
    fun homeListAndRetryUiSeeTheSameInitialFailureAndOneSuccessfulRetry() = runTest {
        val retries = MutableStateFlow(0L)
        var reads = 0
        val visibleStates = mutableListOf<SavedServerRegistry?>()
        val homeLists = mutableListOf<List<ServerConfig>>()
        val profile = ServerConfig("target", "https://configured.test")
        val shared = observeSavedServerRegistry(flow {
            if (++reads == 1) throw IOException("fixture")
            emit(listOf(profile))
        }, retries).shareHomeRegistry(backgroundScope)
        backgroundScope.launch { shared.collect { visibleStates += it } }
        backgroundScope.launch { shared.filterIsInstance<SavedServerRegistry.Available>().collect { homeLists += it.profiles } }
        runCurrent()
        assertEquals(1, reads)
        assertEquals(SavedServerRegistry.Unavailable, visibleStates.last())
        assertEquals(emptyList<List<ServerConfig>>(), homeLists)

        retries.value++
        runCurrent()
        assertEquals(2, reads)
        assertEquals(SavedServerRegistry.Available(listOf(profile)), visibleStates.last())
        assertEquals(listOf(listOf(profile)), homeLists)
    }

    @Test
    fun failedReadWaitsForRetryAndReallyEmptySnapshotIsNotAReadError() = runTest {
        val retries = MutableStateFlow(0L)
        var reads = 0
        val observed = mutableListOf<SavedServerRegistry>()
        val profile = ServerConfig("target", "https://configured.test")
        val registry = observeSavedServerRegistry(flow {
            if (++reads <= 2) throw IOException("fixture")
            emit(emptyList())
            emit(listOf(profile))
        }, retries)
        val collector = launch { registry.collect { observed += it } }
        runCurrent()
        assertEquals(listOf(SavedServerRegistry.Unavailable), observed)
        assertEquals(1, reads)

        retries.value++
        runCurrent()
        assertEquals(listOf(SavedServerRegistry.Unavailable, SavedServerRegistry.Unavailable), observed)
        assertEquals(2, reads)

        retries.value++
        collector.join()
        assertEquals(3, reads)
        assertEquals(listOf(
            SavedServerRegistry.Unavailable, SavedServerRegistry.Unavailable,
            SavedServerRegistry.Available(emptyList()), SavedServerRegistry.Available(listOf(profile)),
        ), observed)
    }
}
