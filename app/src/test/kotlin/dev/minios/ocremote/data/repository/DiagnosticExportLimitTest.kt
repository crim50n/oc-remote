package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class DiagnosticExportLimitTest {
    @Test fun customCountSurvivesRepositoryRecreationAndSelectsNewestEntries(): Unit = runBlocking {
        val data = MutableStateFlow<Preferences>(emptyPreferences())
        val store = object : DataStore<Preferences> {
            override val data = data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        val json = Json { ignoreUnknownKeys = true }
        val context = ContextWrapper(null)
        val first = DiagnosticLogRepository(store, json, context)
        first.setExportEntryLimit(137)
        val recreated = DiagnosticLogRepository(store, json, context)
        assertEquals(137, recreated.exportEntryLimit.first())
        val entries = (1L..234L).map { DiagnosticLogEntry(it, "ERROR", "Fixture", "entry-$it-end") }
        val text = DiagnosticLogRepository.export(entries, recreated.exportEntryLimit.first())
        assertFalse(text.contains("entry-97-end"))
        assertTrue(text.contains("entry-98-end"))
        assertTrue(text.contains("entry-234-end"))
    }

    @Test fun invalidCountsAreNotAccepted() {
        listOf("", "0", "-2", "1001", "999999999999", "1.5", "abc").forEach {
            assertNull(DiagnosticLogRepository.parseExportEntryLimit(it))
        }
        assertEquals(1, DiagnosticLogRepository.parseExportEntryLimit("1"))
        assertEquals(234, DiagnosticLogRepository.parseExportEntryLimit("234"))
        assertEquals(1000, DiagnosticLogRepository.parseExportEntryLimit("1000"))
    }
}
