package dev.minios.ocremote.ui.screens.chat

import android.speech.SpeechRecognizer
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

/** Pure fake capability/model adapters and virtual time; never invokes Android/provider audio. */
class DictationSupportProbeTest {
    private class Probe : DictationRecognizerProbe {
        val queries = mutableListOf<DictationRecognizerProbe.SupportCallback>()
        val downloads = mutableListOf<Pair<String, DictationRecognizerProbe.DownloadCallback>>()
        var queryException: Exception? = null
        var downloadException: Exception? = null
        var onQuery: ((DictationRecognizerProbe.SupportCallback) -> Unit)? = null
        var onClose: (() -> Unit)? = null
        var closed = 0
        override fun query(callback: DictationRecognizerProbe.SupportCallback) {
            queries += callback
            onQuery?.invoke(callback)
            queryException?.let { throw it }
        }
        override fun download(language: String, callback: DictationRecognizerProbe.DownloadCallback) {
            downloads += language to callback
            downloadException?.let { throw it }
        }
        override fun close() { closed++; onClose?.invoke() }
        fun support(value: DictationLanguageSupport) = queries.last().supported(value)
        fun error(code: Int) = queries.last().error(code)
    }

    private class Clock {
        data class Task(val due: Long, val action: () -> Unit, var cancelled: Boolean = false)
        var now = 0L
        val tasks = mutableListOf<Task>()
        fun schedule(delay: Long, action: () -> Unit): () -> Unit {
            val task = Task(now + delay, action)
            tasks += task
            return { task.cancelled = true }
        }
        fun advance(millis: Long) {
            val end = now + millis
            while (true) {
                val task = tasks.filter { !it.cancelled && it.due <= end }.minByOrNull { it.due } ?: break
                task.cancelled = true
                now = task.due
                task.action()
            }
            now = end
        }
    }

    private class Fixture(
        val onDeviceAvailable: Boolean = true,
        val defaultAvailable: Boolean = true,
        locale: Locale = Locale.forLanguageTag("ru-RU"),
    ) {
        var active = true
        val device = Probe()
        val default = Probe()
        val opened = mutableListOf<DictationRecognizerKind>()
        val selections = mutableListOf<DictationRecognitionSelection>()
        val failures = mutableListOf<DictationFailure>()
        val diagnostics = mutableListOf<DictationDiagnostic>()
        val clock = Clock()
        var waiting = 0
        var preparing = 0
        var createException: Exception? = null
        val owner = DictationSupportProbe(
            locale, onDeviceAvailable, defaultAvailable,
            createProbe = {
                opened += it
                if (it == DictationRecognizerKind.ON_DEVICE) {
                    createException?.let { error -> throw error }
                    device
                } else default
            },
            canStart = { active },
            schedule = clock::schedule,
            nowMillis = { clock.now },
            onReady = selections::add,
            onPreparing = { preparing++ },
            onWaitingForModel = { waiting++ },
            onFailure = failures::add,
            diagnose = diagnostics::add,
        )
        fun cancel() { active = false; owner.close() }
    }

    @Test fun localeSelectionMatchesExactThenFirstSameLanguageThenExplicitEnUs() {
        assertEquals("ru-RU", selectDictationLanguage(Locale.forLanguageTag("ru-RU"), listOf("en-US", "RU_ru")))
        assertEquals("pt-PT", selectDictationLanguage(Locale.forLanguageTag("pt-BR"), listOf("pt-PT", "pt-AO", "en-US")))
        assertEquals("en-US", selectDictationLanguage(Locale.forLanguageTag("ru-RU"), listOf("de-DE", "en-US")))
        assertEquals("zh-Hans-CN", selectDictationLanguage(
            Locale.forLanguageTag("zh-Hant-HK"), listOf("zh-Hans-CN", "zh-Hant-TW"),
        )) // Official's same-language rule preserves list order; it does not invent a script model.
        assertNull(selectDictationLanguage(Locale.forLanguageTag("ru-RU"), listOf("de-DE", "en-GB")))
    }

    @Test fun emptyKnownListsAreDifferentFromUnknownAndInvalidTagsAreNotInventedModels() {
        val locale = Locale.forLanguageTag("ru-RU")
        assertEquals("ru-RU", selectDictationLanguage(locale, null))
        assertNull(selectDictationLanguage(locale, emptyList()))
        assertNull(selectDictationLanguage(locale, listOf("", "und", "@@@")))
        assertTrue(listOf("RU_ru").containsDictationLanguage("ru-RU"))
    }

    @Test fun onDeviceAvailabilityAndInstalledLanguageDetermineFactoryNotTheSystemDefaultPackage() {
        val f = Fixture()
        f.owner.check()
        assertEquals(listOf(DictationRecognizerKind.ON_DEVICE), f.opened)
        f.device.support(DictationLanguageSupport(installed = listOf("en-US", "ru-RU")))
        assertEquals(listOf(DictationRecognitionSelection(DictationRecognizerKind.ON_DEVICE, "ru-RU", true)), f.selections)
        assertEquals(1, f.device.closed)
        assertTrue(f.default.queries.isEmpty())
        assertTrue(f.device.downloads.isEmpty())
    }

    @Test fun defaultRecognizerUsesItsActualOnlineAndInstalledListsNotUninstalledDeviceModels() {
        val f = Fixture(onDeviceAvailable = false)
        f.owner.check()
        f.default.support(DictationLanguageSupport(
            installed = listOf("en-US"), online = listOf("ru-UA"), supported = listOf("ru-RU"),
        ))
        assertEquals(DictationRecognitionSelection(DictationRecognizerKind.DEFAULT, "ru-UA", true), f.selections.single())
        assertEquals(1, f.default.closed)
        assertTrue(f.default.downloads.isEmpty())
    }

    @Test fun knownUnsupportedDeviceFallsBackAtMostOnceToActualDefaultSupport() {
        val f = Fixture()
        f.owner.check()
        f.device.support(DictationLanguageSupport(installed = listOf("de-DE")))
        assertEquals(listOf(DictationRecognizerKind.ON_DEVICE, DictationRecognizerKind.DEFAULT), f.opened)
        f.default.support(DictationLanguageSupport(online = listOf("ru-RU")))
        assertEquals(DictationRecognizerKind.DEFAULT, f.selections.single().kind)
        f.device.error(14)
        f.default.support(DictationLanguageSupport(online = listOf("en-US")))
        f.owner.check()
        assertEquals(1, f.selections.size)
        assertEquals(2, f.opened.size)
    }

    @Test fun noRecognizerAvailabilityFailsWithoutCreatingAProbe() {
        val f = Fixture(onDeviceAvailable = false, defaultAvailable = false)
        f.owner.check()
        assertEquals(listOf(DictationFailure.UNAVAILABLE), f.failures)
        assertTrue(f.opened.isEmpty())
    }

    @Test fun duplicateSupportAndCloseCallbacksCannotSelectOrStartTwice() {
        val f = Fixture()
        f.owner.check()
        val callback = f.device.queries.single()
        f.device.onClose = { callback.supported(DictationLanguageSupport(installed = listOf("en-US"))) }
        callback.supported(DictationLanguageSupport(installed = listOf("ru-RU")))
        callback.supported(DictationLanguageSupport(installed = listOf("en-US")))
        callback.error(14)
        f.owner.check()
        assertEquals(1, f.selections.size)
        assertEquals("ru-RU", f.selections.single().language)
        assertEquals(1, f.device.closed)
    }

    @Test fun code14StillMakesOneBoundedAttemptWithUnknownSupportNotALanguageRejection() {
        assertEquals(14, SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)
        for (onDevice in listOf(false, true)) {
            val f = Fixture(onDeviceAvailable = onDevice)
            f.owner.check()
            val probe = if (onDevice) f.device else f.default
            probe.error(14)
            probe.error(14)
            probe.support(DictationLanguageSupport(installed = listOf("en-US")))
            f.owner.check()
            assertEquals(1, f.selections.size)
            assertEquals("ru-RU", f.selections.single().language)
            assertFalse(f.selections.single().supportKnown)
            assertTrue(f.failures.isEmpty())
            assertEquals(1, f.opened.size)
        }
    }

    @Test fun lateCapabilityCallbacksAfterReleaseCannotSelectOrStartAnyRecognizer() {
        val f = Fixture()
        f.owner.check()
        f.cancel()
        f.device.error(14)
        f.device.support(DictationLanguageSupport(installed = listOf("ru-RU")))
        assertTrue(f.selections.isEmpty())
        assertTrue(f.failures.isEmpty())
        assertEquals(1, f.device.closed)
    }

    @Test fun supportedButMissingModelDownloadsOnceAndWaitsForActualInstalledEvidence() {
        val f = Fixture()
        f.owner.check()
        f.device.support(DictationLanguageSupport(installed = listOf("en-US"), supported = listOf("ru-RU")))
        assertEquals(1, f.waiting)
        assertTrue(f.selections.isEmpty())
        assertEquals("ru-RU", f.device.downloads.single().first)
        val callback = f.device.downloads.single().second
        callback.downloaded()
        assertTrue(f.selections.isEmpty()) // The callback alone is not installed-language evidence.
        assertEquals(2, f.device.queries.size)
        f.device.support(DictationLanguageSupport(installed = listOf("ru-RU")))
        callback.downloaded()
        callback.error(12)
        assertEquals(1, f.selections.size)
        assertEquals(DictationRecognizerKind.ON_DEVICE, f.selections.single().kind)
        assertTrue(f.failures.isEmpty())
    }

    @Test fun alreadyPendingModelIsNotDownloadedAgainAndPollingIsBoundedAndOwnerScoped() {
        val f = Fixture()
        f.owner.check()
        f.device.support(DictationLanguageSupport(pending = listOf("ru-RU")))
        assertTrue(f.device.downloads.isEmpty())
        f.clock.advance(1_000)
        assertEquals(2, f.device.queries.size)
        f.device.support(DictationLanguageSupport(installed = listOf("ru-RU")))
        f.clock.advance(DictationSupportProbe.MODEL_WAIT_MS)
        assertEquals(1, f.selections.size)
        assertTrue(f.failures.isEmpty())
    }

    @Test fun scheduledDownloadCannotStartBeforeInstalledAndIsNotRequestedTwice() {
        val f = Fixture()
        f.owner.check()
        f.device.support(DictationLanguageSupport(supported = listOf("ru-RU")))
        f.device.downloads.single().second.scheduled()
        f.clock.advance(1_000)
        f.device.support(DictationLanguageSupport(pending = listOf("ru-RU"), supported = listOf("ru-RU")))
        assertEquals(1, f.device.downloads.size)
        assertTrue(f.selections.isEmpty())
        f.clock.advance(1_000)
        f.device.support(DictationLanguageSupport(installed = listOf("ru-RU")))
        assertEquals(1, f.selections.size)
    }

    @Test fun transientGapBetweenPendingAndInstalledDoesNotInventAnotherModelDownload() {
        val f = Fixture(defaultAvailable = false)
        f.owner.check()
        f.device.support(DictationLanguageSupport(pending = listOf("ru-RU")))
        f.clock.advance(1_000)
        f.device.support(DictationLanguageSupport())
        assertTrue(f.failures.isEmpty())
        assertTrue(f.selections.isEmpty())
        assertTrue(f.device.downloads.isEmpty())
        f.clock.advance(1_000)
        f.device.support(DictationLanguageSupport(installed = listOf("ru-RU")))
        assertEquals(1, f.selections.size)
    }

    @Test fun stalePollCannotReplaceTheNextScheduledQueryForTheSameModel() {
        val f = Fixture()
        f.owner.check()
        f.device.support(DictationLanguageSupport(pending = listOf("ru-RU")))
        val firstPoll = f.clock.tasks.single { it.due == 1_000L }
        f.clock.advance(1_000)
        f.device.support(DictationLanguageSupport(pending = listOf("ru-RU")))
        firstPoll.action()
        assertEquals(2, f.device.queries.size)
        f.clock.advance(1_000)
        assertEquals(3, f.device.queries.size)
        f.cancel()
        f.clock.advance(DictationSupportProbe.MODEL_WAIT_MS)
        assertEquals(3, f.device.queries.size)
    }

    @Test fun missingNonPendingModelTimesOutAfterFifteenSecondsWithoutClaimingInstallation() {
        val f = Fixture(defaultAvailable = false)
        f.owner.check()
        f.device.support(DictationLanguageSupport(supported = listOf("ru-RU")))
        f.device.downloads.single().second.scheduled()
        f.clock.advance(DictationSupportProbe.MODEL_NOT_PENDING_WAIT_MS)
        f.device.support(DictationLanguageSupport(supported = listOf("ru-RU")))
        assertEquals(listOf(DictationFailure.LANGUAGE_UNAVAILABLE), f.failures)
        assertTrue(f.selections.isEmpty())
        assertEquals(1, f.device.closed)
    }

    @Test fun pendingModelHasAnOuterFiveMinuteBudgetAndDefaultFallbackIsBounded() {
        val f = Fixture()
        f.owner.check()
        f.device.support(DictationLanguageSupport(pending = listOf("ru-RU")))
        val oldDeadline = f.clock.tasks.single { it.due == DictationSupportProbe.MODEL_WAIT_MS }
        f.clock.advance(DictationSupportProbe.MODEL_WAIT_MS)
        assertEquals(listOf(DictationRecognizerKind.ON_DEVICE, DictationRecognizerKind.DEFAULT), f.opened)
        oldDeadline.action() // Even a delivered-after-cancel timer cannot fail the new default probe.
        f.default.support(DictationLanguageSupport(online = listOf("ru-RU")))
        assertEquals(1, f.selections.size)
        assertEquals(DictationRecognizerKind.DEFAULT, f.selections.single().kind)
        assertTrue(f.failures.isEmpty())
    }

    @Test fun releasedModelWaitClosesProbeAndCancelsEveryTimerWithoutLateRecording() {
        val f = Fixture()
        f.owner.check()
        f.device.support(DictationLanguageSupport(supported = listOf("ru-RU")))
        val callback = f.device.downloads.single().second
        callback.scheduled()
        f.cancel()
        callback.downloaded()
        callback.error(13)
        f.device.support(DictationLanguageSupport(installed = listOf("ru-RU")))
        f.clock.tasks.toList().forEach { it.action() } // Simulate stale queued timer delivery too.
        assertEquals(1, f.device.queries.size)
        assertEquals(1, f.device.closed)
        assertTrue(f.selections.isEmpty())
        assertTrue(f.failures.isEmpty())
    }

    @Test fun modelDownloadFailureCanUseDefaultButDoesNotLoopOnDefaultLanguageFailure() {
        val f = Fixture()
        f.owner.check()
        f.device.support(DictationLanguageSupport(supported = listOf("ru-RU")))
        f.device.downloads.single().second.error(13)
        f.default.error(12)
        assertEquals(2, f.opened.size)
        assertEquals(listOf(DictationFailure.LANGUAGE_UNSUPPORTED), f.failures)
        assertTrue(f.selections.isEmpty())
    }

    @Test fun unavailableQueryDuringModelWaitCannotBeTreatedAsSuccessfulInstallation() {
        val f = Fixture(defaultAvailable = false)
        f.owner.check()
        f.device.support(DictationLanguageSupport(pending = listOf("ru-RU")))
        f.clock.advance(1_000)
        f.device.error(14)
        assertTrue(f.selections.isEmpty())
        assertEquals(listOf(DictationFailure.LANGUAGE_UNAVAILABLE), f.failures)
    }

    @Test fun queryOnlyUnsupportedOperationIsUnknownButOtherExceptionsAreNotRetried() {
        val f = Fixture()
        f.device.queryException = UnsupportedOperationException("untrusted vendor text")
        f.owner.check()
        assertEquals(1, f.selections.size)
        assertFalse(f.selections.single().supportKnown)
        for ((exception, failure) in listOf(
            IllegalArgumentException("private request") to DictationFailure.SERVICE,
            IllegalStateException("private state") to DictationFailure.SERVICE,
            SecurityException("private permission") to DictationFailure.PERMISSION,
        )) {
            val other = Fixture()
            other.device.queryException = exception
            other.owner.check()
            assertTrue(other.selections.isEmpty())
            assertEquals(listOf(failure), other.failures)
            assertEquals(1, other.opened.size)
            assertFalse(other.diagnostics.single().logMessage().contains("private"))
        }
    }

    @Test fun onDeviceFactoryAvailabilityRaceHasOnlyOneDefaultFactoryFallback() {
        val f = Fixture()
        f.createException = UnsupportedOperationException()
        f.owner.check()
        f.default.support(DictationLanguageSupport(online = listOf("ru-RU")))
        assertEquals(2, f.opened.size)
        assertEquals(DictationRecognizerKind.DEFAULT, f.selections.single().kind)
    }

    @Test fun callbackThenThrowCannotCreateAnotherSelectionOrRestartCapabilityWork() {
        val f = Fixture()
        f.device.onQuery = { it.supported(DictationLanguageSupport(installed = listOf("ru-RU"))) }
        f.device.queryException = UnsupportedOperationException("private vendor text")
        f.owner.check()
        assertEquals(1, f.selections.size)
        assertTrue(f.selections.single().supportKnown)
        assertTrue(f.failures.isEmpty())
        assertEquals(1, f.opened.size)
    }

    @Test fun modelDownloadUnsupportedOperationIsNotMistakenForUnknownQuerySupport() {
        val f = Fixture(defaultAvailable = false)
        f.device.downloadException = UnsupportedOperationException("private model message")
        f.owner.check()
        f.device.support(DictationLanguageSupport(supported = listOf("ru-RU")))
        assertEquals(listOf(DictationFailure.LANGUAGE_UNAVAILABLE), f.failures)
        assertTrue(f.selections.isEmpty())
        assertEquals(DictationDiagnosticStage.MODEL_PREPARATION, f.diagnostics.last().stage)
        assertFalse(f.diagnostics.last().logMessage().contains("private"))
    }

    @Test fun realComposerReleaseWhileWaitingForModelRetiresPreparationAndLateCallbacks() {
        val device = Probe()
        val clock = Clock()
        var preparation: DictationSupportProbe? = null
        var closed = false
        var starts = 0
        var commits = 0
        val controller = ComposerDictation("session", { true }, {
            object : DictationBackend {
                override fun start(listener: DictationBackend.Listener) {
                    preparation = DictationSupportProbe(
                        Locale.forLanguageTag("ru-RU"), true, false, { device }, { !closed },
                        clock::schedule, { clock.now }, { starts++; listener.preparing(); listener.listening() },
                        listener::preparing, listener::waitingForModel, listener::failure, {},
                    ).also { it.check() }
                }
                override fun stop() = Unit
                override fun close() { closed = true; preparation?.close() }
            }
        }, { true }, { commits++ }, { throw AssertionError(it) })
        controller.permissionResult(controller.requestPermission()!!, true)
        device.support(DictationLanguageSupport(supported = listOf("ru-RU")))
        assertEquals(DictationPhase.MODEL_PREPARING, controller.state.value.phase)
        controller.stop()
        device.downloads.single().second.downloaded()
        device.support(DictationLanguageSupport(installed = listOf("ru-RU")))
        clock.advance(DictationSupportProbe.MODEL_WAIT_MS)
        assertTrue(closed)
        assertEquals(1, device.closed)
        assertEquals(0, starts)
        assertEquals(0, commits)
        assertEquals(DictationPhase.IDLE, controller.state.value.phase)
    }

    @Test fun runtimeLanguageFailureRemainsDistinctAndNeverTriggersARecognizerRestart() {
        assertEquals(DictationFailure.LANGUAGE_UNSUPPORTED, dictationRecognitionFailure(12, true))
        assertEquals(DictationFailure.LANGUAGE_UNAVAILABLE, dictationRecognitionFailure(13, true))
        assertEquals(DictationFailure.PCM_SERVICE, dictationRecognitionFailure(14, true))
        assertEquals(DictationFailure.SERVICE, dictationRecognitionFailure(14, false))
        assertEquals(DictationFailure.PCM_SERVICE, dictationRecognitionFailure(5, true))
        assertEquals(DictationFailure.NO_MATCH, dictationRecognitionFailure(7, true))
    }
}
