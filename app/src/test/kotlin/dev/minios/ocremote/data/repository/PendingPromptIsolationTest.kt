package dev.minios.ocremote.data.repository

import android.content.ContextWrapper
import dev.minios.ocremote.data.api.PromptPart
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PendingPromptIsolationTest {
    @Test fun failedWriteKeepsBothPersistedAndInMemoryCopy() {
        val first = PendingPromptRecord("m", "s", listOf(PromptPart("text", text = "Original")), createdAt = 1, serverId = "a", uncertain = true)
        val repository = repository()
        repository.save(first)
        assertTrue(File(temporary.root, "pending_prompts.json.tmp").mkdir())
        try { repository.save(first.copy(parts = emptyList())); fail("Write should fail") }
        catch (_: java.io.IOException) { }
        assertEquals(listOf(first), repository.getForSession("a", "s"))
        assertEquals(listOf(first), repository().getForSession("a", "s"))
    }

    @Test fun corruptStorageIsNotSilentlyOverwritten() {
        val file = File(temporary.root, "pending_prompts.json")
        file.writeText("damaged-but-recoverable")
        val repository = repository()
        assertTrue(repository.getForSession("a", "s").isEmpty())
        try { repository.save(PendingPromptRecord("new", "s", emptyList(), createdAt = 1, serverId = "a")); fail("Corrupt storage must be retained") }
        catch (_: java.io.IOException) { }
        assertEquals("damaged-but-recoverable", file.readText())
    }
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { ignoreUnknownKeys = true }
    private fun repository() = PendingPromptRepository(object : ContextWrapper(null) {
        override fun getFilesDir(): File = temporary.root
    }, json)

    @Test fun duplicateRemoteIdsSurvivePersistenceAndRemovingOnlyOneServer() {
        val a = PendingPromptRecord("m", "s", listOf(PromptPart("text", text = "A")), createdAt = 1, serverId = "a")
        val b = a.copy(serverId = "b", parts = listOf(PromptPart("text", text = "B")))
        val repository = repository()
        repository.save(a); repository.save(b)
        val restored = repository()
        assertEquals(listOf(a), restored.getForSession("a", "s"))
        assertEquals(listOf(b), restored.getForSession("b", "s"))
        restored.remove("a", "m")
        assertTrue(repository().getForSession("a", "s").isEmpty())
        assertEquals(listOf(b), repository().getForSession("b", "s"))
    }

    @Test fun oldUnassignedRecordsArePreservedButNeverClaimedByAnotherServer() {
        val file = File(temporary.root, "pending_prompts.json")
        file.writeText("""{"legacy":{"messageId":"legacy","sessionId":"s","parts":[],"createdAt":1}}""")
        val repository = repository()
        assertTrue(repository.getForSession("a", "s").isEmpty())
        assertTrue(repository.getForSession("b", "s").isEmpty())
        repository.save(PendingPromptRecord("m", "s", emptyList(), createdAt = 2, serverId = "a"))
        repository.remove("a", "m")
        assertTrue(file.readText().contains("legacy"))
    }
}
