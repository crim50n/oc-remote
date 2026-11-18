package dev.minios.ocremote.data.repository

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EditWriteHandlesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun heldTruncatingWriterPreventsCaptureUntilReleaseAndFinishedEmptySaveIsValid() {
        val handles = EditWriteHandles()
        val snapshots = StableEditSnapshots(handles)
        val source = temporary.newFile("content").apply { writeText("original") }
        val target = File(temporary.root, "snapshot")
        val writer = handles.begin("edit")
        source.writeText("")
        assertNull(snapshots.capture("edit", source, target))
        assertFalse(target.exists())
        source.writeText("partial")
        assertNull(snapshots.capture("edit", source, target))
        source.writeText("") // Deliberately completed empty file, not an unfinished truncation.
        var releases = 0
        handles.onClose { releases++ }.use {
            writer.close(); writer.close()
        }
        assertEquals(1, releases)
        val stable = requireNotNull(snapshots.capture("edit", source, target))
        assertEquals(0L, stable.file.length())
        var admitted = false
        assertEquals(true, snapshots.admit(stable) { admitted = true; true })
        assertTrue(admitted)
    }

    @Test fun saveCrossingTheActualCopyDiscardsSnapshotWithoutAdmittingAnAttempt() {
        val handles = EditWriteHandles()
        val source = temporary.newFile("content").apply { writeText("AAAAAAAA") }
        val target = File(temporary.root, "snapshot")
        val snapshots = StableEditSnapshots(handles) { input, output ->
            input.inputStream().use { reader ->
                output.outputStream().use { writer ->
                    writer.write(reader.read()) // Copy has genuinely started on the old version.
                    handles.begin("edit").use { input.writeText("BBBBBBBB") }
                    reader.copyTo(writer)
                }
            }
        }
        var attempted = false
        val captured = snapshots.capture("edit", source, target)
        if (captured != null) snapshots.admit(captured) { attempted = true }
        assertNull(captured)
        assertFalse(attempted)
        assertFalse(target.exists())
        val final = requireNotNull(StableEditSnapshots(handles).capture("edit", source, target))
        assertEquals("BBBBBBBB", final.file.readText())
    }

    @Test fun writerOpeningAfterCaptureButBeforeAdmissionInvalidatesTheClaim() {
        val handles = EditWriteHandles()
        val snapshots = StableEditSnapshots(handles)
        val source = temporary.newFile("content").apply { writeText("before") }
        val snapshot = requireNotNull(snapshots.capture("edit", source, File(temporary.root, "snapshot")))
        handles.begin("edit").use {
            source.writeText("after")
            assertNull(snapshots.admit(snapshot) { fail("An open writer was admitted"); true })
        }
        assertNull(snapshots.admit(snapshot) { fail("A changed generation was admitted"); true })
    }

    @Test fun errorCloseReleasesDescriptorButBlocksAutoCaptureUntilASubsequentGoodSave() {
        val handles = EditWriteHandles()
        val snapshots = StableEditSnapshots(handles)
        val source = temporary.newFile("content").apply { writeText("before") }
        val writer = handles.begin("edit")
        source.writeText("partial")
        writer.closeWithError()
        assertEquals(0, handles.version("edit").active)
        assertTrue(handles.version("edit").saveFailed)
        assertNull(snapshots.capture("edit", source, File(temporary.root, "bad-snapshot")))
        writer.close() // A duplicate release cannot silently turn error into success.
        assertTrue(handles.version("edit").saveFailed)
        handles.begin("edit").use { source.writeText("completed") }
        assertFalse(handles.version("edit").saveFailed)
        assertEquals("completed", requireNotNull(snapshots.capture("edit", source,
            File(temporary.root, "good-snapshot"))).file.readText())
    }

    @Test fun persistedSaveErrorAndExplicitRetryRemainGuardedByActiveDescriptors() {
        val handles = EditWriteHandles()
        handles.restoreFailure("edit")
        assertTrue(handles.version("edit").saveFailed)
        val writer = handles.begin("edit")
        assertFalse(handles.clearFailureForExplicitRetry("edit"))
        writer.closeWithError()
        assertEquals(0, handles.version("edit").active)
        assertTrue(handles.version("edit").saveFailed)
        assertTrue(handles.clearFailureForExplicitRetry("edit"))
        assertFalse(handles.version("edit").saveFailed)
    }
}
