package dev.minios.ocremote.domain.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class FavoriteArchiveSnapshotTest {
    @Test fun archivedFavoriteDoesNotBecomeActiveAfterSnapshotReload() {
        val snapshot = FavoriteSessionSnapshot.from(Session("s", time = Session.Time(1, 2, archived = 3)))
        val restored = Json.decodeFromString<FavoriteSessionSnapshot>(Json.encodeToString(snapshot)).toSession()
        assertTrue(restored.isArchived)
        assertEquals(3L, restored.time.archived)
    }

    @Test fun legacyFavoriteSnapshotRemainsActive() {
        val legacy = """{"id":"s","projectId":"p","directory":"/p","title":"Old","createdAt":1,"updatedAt":2}"""
        assertFalse(Json.decodeFromString<FavoriteSessionSnapshot>(legacy).toSession().isArchived)
    }
}
