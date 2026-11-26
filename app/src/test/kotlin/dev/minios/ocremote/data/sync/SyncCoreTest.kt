package dev.minios.ocremote.data.sync

import dev.minios.ocremote.data.repository.SyncBackend
import dev.minios.ocremote.data.repository.SyncConfig
import dev.minios.ocremote.data.repository.SyncTargetConfig
import dev.minios.ocremote.data.repository.migrateSingleBackendSyncConfig
import dev.minios.ocremote.data.repository.requireSingleSyncStorage
import dev.minios.ocremote.data.repository.remapServerScopedKey
import dev.minios.ocremote.domain.model.FavoriteSessionSnapshot
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import androidx.work.NetworkType

class SyncCoreTest {
    @Test
    fun passwordCryptoRoundTrips() {
        val plaintext = "server password".toByteArray()
        val envelope = PasswordCrypto.encrypt(plaintext, "correct horse".toCharArray())

        assertEquals("server password", PasswordCrypto.decrypt(envelope, "correct horse".toCharArray()).decodeToString())
    }

    @Test
    fun passwordCryptoRejectsWrongPassphrase() {
        val envelope = PasswordCrypto.encrypt("secret".toByteArray(), "correct".toCharArray())

        assertThrows(IllegalArgumentException::class.java) {
            PasswordCrypto.decrypt(envelope, "wrong".toCharArray())
        }
    }

    @Test
    fun passwordCryptoRejectsUnboundedWorkFactor() {
        val envelope = PasswordCrypto.encrypt("secret".toByteArray(), "correct".toCharArray())

        assertThrows(IllegalArgumentException::class.java) {
            PasswordCrypto.decrypt(envelope.copy(iterations = Int.MAX_VALUE), "correct".toCharArray())
        }
    }

    @Test
    fun payloadDoesNotContainPlaintextPasswords() {
        val password = "super-secret-password"
        val encrypted = PasswordCrypto.encrypt(password.toByteArray(), "passphrase".toCharArray())
        val serialized = Json.encodeToString(SyncPayload(
            servers = listOf(SyncServer(id = "server-1", url = "https://example.test", username = "user")),
            encryptedSecrets = encrypted,
        ))

        assertFalse(serialized.contains(password))
        assertFalse(serialized.contains("password\":"))
    }

    @Test
    fun parsesGistIdFromIdAndUrl() {
        assertEquals("a1b2c3d4e5", GistSyncTransport.parseGistId("a1b2c3d4e5"))
        assertEquals("a1b2c3d4e5", GistSyncTransport.parseGistId("https://gist.github.com/user/a1b2c3d4e5/"))
        assertEquals("a1b2c3d4e5", GistSyncTransport.parseGistId("https://api.github.com/gists/a1b2c3d4e5"))
    }

    @Test
    fun gistRevisionPreflightRejectsConcurrentChange() {
        requireExpectedGistRevision("expected", "expected")
        assertThrows(SyncHttpException::class.java) {
            requireExpectedGistRevision("expected", "changed")
        }
        assertThrows(SyncHttpException::class.java) {
            requireExpectedGistRevision("expected", null)
        }
    }

    @Test
    fun syncDecisionDetectsConflictAndSingleSidedChanges() {
        assertEquals(SyncDecision.CONFLICT, decideSync(true, "one", "two", "local-one", "local-two"))
        assertEquals(SyncDecision.PULL_REMOTE, decideSync(true, "one", "two", "local", "local"))
        assertEquals(SyncDecision.PUSH_LOCAL, decideSync(true, "one", "one", "local-one", "local-two"))
        assertEquals(SyncDecision.CONFLICT, decideSync(true, null, "remote", null, "local"))
        assertEquals(SyncDecision.MISSING_UPLOAD, decideSync(false, null, null, null, "local"))
    }

    @Test
    fun backupDecisionOnlyOverwritesKnownReplica() {
        assertEquals(
            BackupSyncDecision.CREATE,
            decideBackupSync(false, null, null, "canonical"),
        )
        assertEquals(
            BackupSyncDecision.UP_TO_DATE,
            decideBackupSync(true, "old", "canonical", "canonical"),
        )
        assertEquals(
            BackupSyncDecision.UPDATE,
            decideBackupSync(true, "old", "old", "canonical"),
        )
        assertEquals(
            BackupSyncDecision.DIVERGED,
            decideBackupSync(true, "old", "independent", "canonical"),
        )
        assertEquals(
            BackupSyncDecision.DIVERGED,
            decideBackupSync(true, null, "unknown", "canonical"),
        )
    }

    @Test
    fun payloadPreservesSessionCategoryAssignments() {
        val payload = SyncPayload(
            generation = 3,
            parentGeneration = 2,
            writerDeviceId = "device-1",
            sessionCategoryAssignments = mapOf(
                "server-1" to mapOf("session-1" to "category-1"),
            ),
            favoriteSessionIds = mapOf("server-1" to listOf("session-1")),
            crossServerFavoriteOrder = listOf("server-1:session-1"),
            favoriteSessionSnapshots = mapOf(
                "server-1:session-1" to FavoriteSessionSnapshot(
                    id = "session-1",
                    projectId = "project-1",
                    directory = "/project",
                    title = "Favorite",
                    createdAt = 1,
                    updatedAt = 2,
                ),
            ),
            hiddenModels = mapOf("server-1" to setOf("provider:model")),
            settings = SyncSettings(
                messageHistoryResponseLimitMb = 64,
                showLocalRuntime = false,
                diagnosticLogLevel = "DEBUG",
                showTerminalPanelHint = false,
                hideToolDetails = true,
            ),
        )

        val restored = Json.decodeFromString<SyncPayload>(Json.encodeToString(payload))

        assertEquals("category-1", restored.sessionCategoryAssignments["server-1"]?.get("session-1"))
        assertEquals(1, restored.version)
        assertEquals(3, restored.generation)
        assertEquals(2L, restored.parentGeneration)
        assertEquals("device-1", restored.writerDeviceId)
        assertEquals(listOf("session-1"), restored.favoriteSessionIds?.get("server-1"))
        assertEquals(listOf("server-1:session-1"), restored.crossServerFavoriteOrder)
        assertEquals("Favorite", restored.favoriteSessionSnapshots?.get("server-1:session-1")?.title)
        assertEquals(setOf("provider:model"), restored.hiddenModels?.get("server-1"))
        assertEquals(64, restored.settings.messageHistoryResponseLimitMb)
        assertEquals(false, restored.settings.showLocalRuntime)
        assertEquals("DEBUG", restored.settings.diagnosticLogLevel)
        assertEquals(false, restored.settings.showTerminalPanelHint)
        assertEquals(true, restored.settings.hideToolDetails)
        assertTrue(restored.sessionCategories.isEmpty())
    }

    @Test
    fun legacyPayloadLeavesNewCollectionsAbsent() {
        val payload = Json.decodeSyncPayload("{\"version\":1}")

        assertEquals(null, payload.favoriteSessionIds)
        assertEquals(null, payload.crossServerFavoriteOrder)
        assertEquals(null, payload.favoriteSessionSnapshots)
        assertEquals(null, payload.hiddenModels)
        assertEquals(null, payload.settings.showLocalRuntime)
        assertEquals(null, payload.settings.diagnosticLogLevel)
        assertEquals(null, payload.settings.showTerminalPanelHint)
        assertEquals(null, payload.settings.hideToolDetails)
        assertEquals(null, payload.passwordsIncluded)
    }

    @Test
    fun serverScopedFavoriteKeysAreRemapped() {
        val mapping = mapOf("remote-server" to "local-server")

        assertEquals(
            "local-server:session-1",
            remapServerScopedKey("remote-server:session-1", mapping),
        )
        assertEquals(null, remapServerScopedKey("missing:session-1", mapping))
        assertEquals(null, remapServerScopedKey("malformed", mapping))
    }

    @Test
    fun payloadRequiresExplicitSupportedVersionAndCredentialEnvelopeForVersionTwo() {
        assertEquals(1, Json.decodeSyncPayload("{\"version\":1}").version)
        assertThrows(IllegalArgumentException::class.java) {
            Json.decodeSyncPayload("{}")
        }
        assertThrows(IllegalArgumentException::class.java) {
            Json.decodeSyncPayload("{\"version\":2}")
        }
        assertThrows(IllegalArgumentException::class.java) {
            Json.decodeSyncPayload("{\"version\":\"1\"}")
        }
    }

    @Test
    fun legacySingleBackendBecomesPrimaryWithoutEnablingOtherStorage() {
        val gist = migrateSingleBackendSyncConfig(
            backend = SyncBackend.GIST,
            endpoint = "gist-id",
            username = "ignored",
            autoSync = true,
            includeEncryptedPasswords = true,
        )
        assertEquals(SyncBackend.GIST, gist.primaryBackend)
        assertTrue(gist.gist.enabled)
        assertFalse(gist.webDav.enabled)
        assertEquals("gist-id", gist.gist.endpoint)
        assertTrue(gist.autoSync)

        val webDav = migrateSingleBackendSyncConfig(
            backend = SyncBackend.WEBDAV,
            endpoint = "https://dav.example/OCRemote.json",
            username = "user",
            autoSync = false,
            includeEncryptedPasswords = false,
        )
        assertEquals(SyncBackend.WEBDAV, webDav.primaryBackend)
        assertTrue(webDav.webDav.enabled)
        assertFalse(webDav.gist.enabled)
        assertEquals("user", webDav.webDav.username)
    }

    @Test
    fun syncConfigurationRejectsTwoEnabledStorages() {
        val both = SyncConfig(
            primaryBackend = SyncBackend.GIST,
            gist = SyncTargetConfig(enabled = true),
            webDav = SyncTargetConfig(enabled = true, endpoint = "https://dav.example/OCRemote.json"),
        )

        assertThrows(IllegalArgumentException::class.java) {
            requireSingleSyncStorage(both)
        }
    }

    @Test
    fun documentStorageCanBeSelectedExclusively() {
        val config = SyncConfig(
            primaryBackend = SyncBackend.DOCUMENT,
            document = SyncTargetConfig(enabled = true, endpoint = "content://provider/document/sync"),
        )

        requireSingleSyncStorage(config)
        assertEquals(listOf(SyncBackend.DOCUMENT), config.enabledBackends)
        assertEquals("content://provider/document/sync", config.target(SyncBackend.DOCUMENT).endpoint)
    }

    @Test
    fun documentRevisionUsesContentHashAndRejectsStaleWrites() {
        val revision = documentRevision("hello")

        assertEquals(
            "sha256:2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            revision,
        )
        requireExpectedDocumentRevision(revision, revision)
        assertThrows(SyncHttpException::class.java) {
            requireExpectedDocumentRevision(revision, documentRevision("changed"))
        }
    }

    @Test
    fun documentPeriodicSyncDoesNotRequireNetwork() {
        assertEquals(NetworkType.NOT_REQUIRED, requiredNetworkType(SyncBackend.DOCUMENT))
        assertEquals(NetworkType.CONNECTED, requiredNetworkType(SyncBackend.GIST))
        assertEquals(NetworkType.CONNECTED, requiredNetworkType(SyncBackend.WEBDAV))
    }

    @Test
    fun conflictSummaryReportsSafeGroupedDifferences() {
        val local = SyncPayload(
            generation = 2,
            updatedAt = 100,
            settings = SyncSettings(appTheme = "dark"),
            servers = listOf(SyncServer("local", "https://local.example")),
            encryptedSecrets = PasswordCrypto.encrypt("local-password".toByteArray(), "passphrase".toCharArray()),
        )
        val remote = SyncPayload(
            generation = 3,
            updatedAt = 200,
            settings = SyncSettings(appTheme = "light"),
            servers = listOf(
                SyncServer("local", "https://local.example"),
                SyncServer("remote", "https://remote.example"),
            ),
        )

        val summary = buildSyncConflictSummary(local, remote, "identity", Json, now = 300)

        assertEquals(300, summary.detectedAt)
        assertEquals(2, summary.localGeneration)
        assertEquals(3, summary.remoteGeneration)
        assertTrue(summary.encryptedPasswordsHidden)
        assertEquals(1, summary.differences.single { it.area == SyncConflictArea.SETTINGS }.changedCount)
        assertEquals(1, summary.differences.single { it.area == SyncConflictArea.SERVERS }.localCount)
        assertEquals(2, summary.differences.single { it.area == SyncConflictArea.SERVERS }.remoteCount)
        assertFalse(Json.encodeToString(summary).contains("local-password"))
    }
}
