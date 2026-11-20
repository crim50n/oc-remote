package dev.minios.ocremote.data.voice

import android.content.ContextWrapper
import dev.minios.ocremote.data.repository.Draft
import dev.minios.ocremote.data.repository.DraftRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceAppDraftNavigationTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun draftRequiresActualVisibleAcknowledgementAndUsesEditedNativeValues() = runBlocking {
        val navigation = VoiceAppNavigation()
        navigation.setForeground(true)
        val submitted = mutableListOf<Pair<String, String?>>()
        val opened = async(start = CoroutineStart.UNDISPATCHED) {
            navigation.showDraft("draft_one", "server", "/project", "", { true }) { title, text ->
                submitted += title to text
                true
            }
        }
        assertNotNull(navigation.draft.value)
        assertFalse(opened.isCompleted)
        assertTrue(submitted.isEmpty())
        navigation.draftShown("draft_one")
        assertTrue(opened.await())
        navigation.submitDraft("draft_one", "Edited", "Read only")
        assertEquals(listOf("Edited" to "Read only"), submitted)
        assertNull(navigation.draft.value)
    }

    @Test fun uncertainNativeSubmissionCannotBeRetriedByAnotherButtonPress() = runBlocking {
        val navigation = VoiceAppNavigation()
        navigation.setForeground(true)
        var submissions = 0
        val shown = async(start = CoroutineStart.UNDISPATCHED) {
            navigation.showDraft("draft_one", "server", "/project", "", { true }) { _, _ ->
                submissions++
                throw IllegalStateException("Lost acknowledgement")
            }
        }
        navigation.draftShown("draft_one")
        assertTrue(shown.await())
        navigation.submitDraft("draft_one", "", null)
        assertTrue(navigation.draft.value!!.failed)
        assertTrue(navigation.draft.value!!.attempted)
        navigation.submitDraft("draft_one", "", null)
        assertEquals(1, submissions)
    }

    @Test fun nativeDismissalInvalidatesOwnerAndBackgroundCannotSubmit() = runBlocking {
        val navigation = VoiceAppNavigation()
        navigation.setForeground(true)
        var cancelled = 0
        var submitted = 0
        val shown = async(start = CoroutineStart.UNDISPATCHED) {
            navigation.showDraft("draft_one", "server", "/project", "", { true },
                dismissed = { cancelled++ }) { _, _ -> submitted++; true }
        }
        navigation.draftShown("draft_one")
        assertTrue(shown.await())
        navigation.setForeground(false)
        navigation.submitDraft("draft_one", "", null)
        assertEquals(0, submitted)
        navigation.dismissDraft("draft_one")
        assertEquals(1, cancelled)
        assertNull(navigation.draft.value)
    }

    @Test fun cancelledShowDoesNotLeaveAnUnacknowledgedDraftOrCauseCreation() = runBlocking {
        val navigation = VoiceAppNavigation()
        navigation.setForeground(true)
        var submitted = 0
        val show = launch(start = CoroutineStart.UNDISPATCHED) {
            navigation.showDraft("draft_one", "server", "/project", "", { true }) { _, _ ->
                submitted++; true
            }
        }
        show.cancelAndJoin()
        assertNull(navigation.draft.value)
        assertEquals(0, submitted)
    }

    @Test fun createdMessageRecoveryUsesExistingPersistedDraftAndExactServerSession() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        try {
            val context = object : ContextWrapper(null) {
                override fun getFilesDir() = temporary.root
            }
            val repository = DraftRepository(context)
            repository.saveDraft("other:ses_created", Draft(text = "Other server draft"))
            repository.saveDraft("server:ses_created", Draft(text = "Existing draft",
                imageUris = listOf("content://kept"), selectedAgent = "build"))
            val navigation = VoiceAppNavigation(repository)
            assertTrue(navigation.retainCreatedMessage("server", "ses_created", "Exact unsent text",
                VoiceCreatedMessageRecovery.UNCONFIRMED))
            val retained = requireNotNull(DraftRepository(context).getDraft("server:ses_created"))
            assertEquals("Existing draft\n\nExact unsent text", retained.text)
            assertEquals(listOf("content://kept"), retained.imageUris)
            assertEquals("build", retained.selectedAgent)
            assertEquals("Other server draft", repository.getDraft("other:ses_created")!!.text)
            val notice = requireNotNull(navigation.createdMessageNotice.value)
            assertEquals("server", notice.serverId)
            assertEquals("ses_created", notice.sessionId)
            assertEquals(VoiceCreatedMessageRecovery.UNCONFIRMED, notice.recovery)
            assertNull(navigation.draft.value)
            navigation.acknowledgeCreatedMessageNotice("not_this_notice")
            assertEquals(notice, navigation.createdMessageNotice.value)
            navigation.acknowledgeCreatedMessageNotice(notice.id)
            assertNull(navigation.createdMessageNotice.value)
            assertEquals(retained, repository.getDraft("server:ses_created"))
        } finally { Dispatchers.resetMain() }
    }
}
