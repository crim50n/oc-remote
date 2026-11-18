package dev.minios.ocremote.ui.screens.settings

import android.content.ContextWrapper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModelStore
import dev.minios.ocremote.data.repository.DiagnosticLogRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsCountSaveTest {
    @Test fun failedSaveKeepsDialogOpenAndRetryAcknowledgesOnlyPersistedValue() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val models = ViewModelStore()
        try {
            var failing = true
            var writes = 0
            var hold: CompletableDeferred<Unit>? = null
            val data = MutableStateFlow<Preferences>(emptyPreferences())
            val store = object : DataStore<Preferences> {
                override val data = data
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    writes++
                    hold?.await()
                    if (failing) throw IOException("fixture write failure")
                    return transform(data.value).also { data.value = it }
                }
            }
            val vm = DiagnosticsViewModel(DiagnosticLogRepository(store, Json, ContextWrapper(null)))
            models.put("diagnostics", vm)
            runCurrent()
            var closed = 0
            vm.setExportEntryLimit(234) { closed++ }
            runCurrent()
            assertTrue(vm.exportLimitError.value)
            assertFalse(vm.exportLimitSaving.value)
            assertEquals(0, closed)
            assertEquals(1000, vm.exportEntryLimit.value)
            failing = false
            hold = CompletableDeferred()
            vm.setExportEntryLimit(234) { closed++ }
            runCurrent()
            vm.setExportEntryLimit(500) { closed++ }
            assertTrue(vm.exportLimitSaving.value)
            assertEquals(0, closed)
            assertEquals(2, writes)
            hold!!.complete(Unit)
            runCurrent()
            assertEquals(1, closed)
            assertEquals(234, vm.exportEntryLimit.value)
            assertFalse(vm.exportLimitError.value)
        } finally { models.clear(); runCurrent(); Dispatchers.resetMain() }
    }
}
