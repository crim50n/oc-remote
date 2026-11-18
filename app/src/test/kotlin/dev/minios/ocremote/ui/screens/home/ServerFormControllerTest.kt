package dev.minios.ocremote.ui.screens.home

import dev.minios.ocremote.domain.model.ServerConfig
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServerFormControllerTest {
    private val values = ServerFormValues("Fixture", "http://fixture.example", "opencode", "fixture-secret", false)
    private val edited = ServerConfig("server-a", "http://before.example", name = "Before")

    @Test fun failedPersistenceUnlocksSameFormAndExplicitRetrySucceedsWithoutDuplicateWrites() = runTest {
        var attempts = 0
        var failures = 0
        val persisted = mutableListOf<Pair<ServerConfig?, ServerFormValues>>()
        val controller = ServerFormController(this, { server, submitted ->
            if (++attempts == 1) throw IOException("fixture persistence rejected")
            persisted += server to submitted
        }, { failures++ })
        controller.open(edited)
        val generation = controller.state.value.generation
        controller.submit(generation, values)
        assertTrue(controller.state.value.isSaving)
        controller.submit(generation, values) // Before the persistence coroutine starts.
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(1, failures)
        assertEquals(ServerFormSaveStatus.ERROR, controller.state.value.saveStatus)
        assertTrue(controller.state.value.visible)
        assertFalse(controller.state.value.isSaving)
        assertEquals(edited, controller.state.value.editingServer)
        assertEquals(generation, controller.state.value.generation)

        controller.submit(generation, values)
        controller.submit(generation, values)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(listOf(edited to values), persisted)
        assertEquals(ServerFormSaveStatus.SUCCESS, controller.state.value.saveStatus)
        assertFalse(controller.state.value.visible)
        assertFalse(controller.state.value.isSaving)
    }

    @Test fun targetIsCapturedBeforeLaunchAndOldSuccessCannotCloseAnotherForm() = runTest {
        val release = CompletableDeferred<Unit>()
        val persisted = mutableListOf<Pair<ServerConfig?, ServerFormValues>>()
        val controller = ServerFormController(this, { server, submitted ->
            persisted += server to submitted
            release.await()
        }, { fail("Unexpected persistence failure") })
        controller.open(edited)
        val oldGeneration = controller.state.value.generation
        controller.submit(oldGeneration, values)
        // Change the edited target before the launched coroutine has a chance to read state.
        val other = edited.copy(id = "server-b", url = "http://other.example")
        controller.open(other)
        val newGeneration = controller.state.value.generation
        controller.submit(newGeneration, values) // An earlier persistence operation still owns the guard.
        runCurrent()
        assertEquals(listOf(edited to values), persisted)
        release.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value.visible)
        assertEquals(other, controller.state.value.editingServer)
        assertEquals(newGeneration, controller.state.value.generation)
        assertEquals(ServerFormSaveStatus.IDLE, controller.state.value.saveStatus)
        assertFalse(controller.state.value.isSaving)
        controller.submit(newGeneration, values)
        runCurrent()
        assertEquals(listOf(edited, other), persisted.map { it.first })
        assertFalse(controller.state.value.visible)
    }

    @Test fun closeAndReopenSameEditedTargetRejectsOldFailureAndStaleCallbacks() = runTest {
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        val controller = ServerFormController(this, { _, _ ->
            attempts++
            release.await()
            throw IOException("Do not expose credentials: fixture-secret")
        }, {})
        controller.open(edited)
        val oldGeneration = controller.state.value.generation
        controller.submit(oldGeneration, values)
        runCurrent()
        controller.close(oldGeneration)
        controller.open(edited)
        val newGeneration = controller.state.value.generation
        release.complete(Unit)
        runCurrent()
        controller.close(oldGeneration)
        controller.submit(oldGeneration, values)
        runCurrent()
        assertEquals(1, attempts)
        assertTrue(controller.state.value.visible)
        assertFalse(controller.state.value.isSaving)
        assertEquals(newGeneration, controller.state.value.generation)
        assertEquals(ServerFormSaveStatus.IDLE, controller.state.value.saveStatus)
    }

    @Test fun addCompletionCannotDismissNewlyOpenedAddForm() = runTest {
        val release = CompletableDeferred<Unit>()
        val controller = ServerFormController(this, { server, _ -> assertNull(server); release.await() }, {})
        controller.open()
        val oldGeneration = controller.state.value.generation
        controller.submit(oldGeneration, values)
        runCurrent()
        controller.close(oldGeneration)
        controller.open()
        val newGeneration = controller.state.value.generation
        release.complete(Unit)
        runCurrent()
        assertTrue(controller.state.value.visible)
        assertEquals(newGeneration, controller.state.value.generation)
        assertEquals(ServerFormSaveStatus.IDLE, controller.state.value.saveStatus)
        assertFalse(controller.state.value.isSaving)
    }
}
