package dev.minios.ocremote.ui.screens.sessions

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ScheduleDraftTest {
    private val clock = Clock.fixed(Instant.parse("2026-01-01T12:00:00Z"), ZoneOffset.UTC)
    private val json = Json { ignoreUnknownKeys = true }
    private val draft = ScheduleDraft.initial(clock).copy(prompt = "Check the build\nSummarize failures")
    private fun validate(value: ScheduleDraft) = validateSchedule(value, json, clock)

    @Test fun delayUsesHumanDurationAndPreviewIsDeterministic() {
        val result = validate(draft.copy(amount = "2", unit = ScheduleUnit.HOURS))
        assertEquals(Instant.parse("2026-01-01T14:00:00Z"), result.preview)
        val request = result.request!!
        assertEquals("2 hours", request["when"]!!.jsonObject["in"]!!.jsonPrimitive.content)
        assertEquals("UTC", request["when"]!!.jsonObject["tz"]!!.jsonPrimitive.content)
        assertEquals(draft.prompt, request["prompt"]!!.jsonPrimitive.content)
        assertNull(request["action"])
        assertNull(request["when"]!!.jsonObject["type"])
    }

    @Test fun intervalsUseActualConditionalMinimum() {
        val repeat = draft.copy(timing = ScheduleTiming.REPEAT, amount = "59", unit = ScheduleUnit.SECONDS)
        assertTrue(ScheduleInputIssue.INTERVAL in validate(repeat).issues)
        assertNotNull(validate(repeat.copy(amount = "60")).request)
        val conditional = repeat.copy(amount = "15", advanced = """{"if":{"run":"test -f ready"}}""")
        assertNotNull(validate(conditional).request)
        assertTrue(ScheduleInputIssue.INTERVAL in validate(conditional.copy(amount = "14")).issues)
    }

    @Test fun invalidAndOverflowingAmountsNeverProduceRequests() {
        for (amount in listOf("", "0", "-1", "1.5", "2e3", "9223372036854775807")) {
            val result = validate(draft.copy(amount = amount, unit = ScheduleUnit.WEEKS))
            assertTrue("Accepted $amount", ScheduleInputIssue.AMOUNT in result.issues)
            assertNull(result.request)
        }
    }

    @Test fun zonedDateSendsAnExplicitOffsetAndCorrectInstant() {
        val result = validate(draft.copy(timing = ScheduleTiming.DATE, date = "2026-07-01", time = "09:30",
            timezone = "America/New_York"))
        assertEquals(Instant.parse("2026-07-01T13:30:00Z"), result.preview)
        assertEquals("2026-07-01T09:30-04:00", result.request!!["when"]!!.jsonObject["at"]!!.jsonPrimitive.content)
    }

    @Test fun springGapAndFallOverlapAreRejectedRatherThanShifted() {
        val date = draft.copy(timing = ScheduleTiming.DATE, timezone = "America/New_York")
        assertEquals(setOf(ScheduleInputIssue.DST_GAP), validate(date.copy(date = "2026-03-08", time = "02:30")).issues)
        assertEquals(setOf(ScheduleInputIssue.DST_OVERLAP), validate(date.copy(date = "2026-11-01", time = "01:30")).issues)
        // Explicitly choosing UTC is a valid resolution for either ambiguous wall-clock intent.
        assertNotNull(validate(date.copy(date = "2026-11-01", time = "06:30", timezone = "UTC")).request)
    }

    @Test fun nonHourDstChangesAreRejectedToo() {
        val date = draft.copy(timing = ScheduleTiming.DATE, timezone = "Australia/Lord_Howe")
        assertTrue(ScheduleInputIssue.DST_OVERLAP in validate(date.copy(date = "2026-04-05", time = "01:45")).issues)
        assertTrue(ScheduleInputIssue.DST_GAP in validate(date.copy(date = "2026-10-04", time = "02:15")).issues)
    }

    @Test fun invalidZoneDateAndPastTimeStayInline() {
        assertTrue(ScheduleInputIssue.TIMEZONE in validate(draft.copy(timezone = "Mars/Olympus")).issues)
        assertTrue(ScheduleInputIssue.TIMEZONE in validate(draft.copy(timezone = "+02:00")).issues)
        val date = draft.copy(timing = ScheduleTiming.DATE)
        assertTrue(ScheduleInputIssue.DATE_TIME in validate(date.copy(date = "2026-02-30")).issues)
        assertTrue(ScheduleInputIssue.PAST in validate(date.copy(date = "2026-01-01", time = "12:00")).issues)
    }

    @Test fun advancedCannotOverrideIdentityOrCombineChecksAndRequiresOffsetEndTime() {
        for (advanced in listOf("[]", """{"sessionID":"other"}""", """{"if":true}""",
            """{"if":{"run":"test"},"until":{"code":"return true"}}""",
            """{"if":{"run":"test","code":"return true"}}""", """{"ends":{"times":0}}""",
            """{"if":{"run":"test","is":"ok","changes":false}}""",
            """{"ends":{"at":"2026-11-01T01:30"}}""")) {
            assertTrue(advanced, ScheduleInputIssue.ADVANCED in validate(draft.copy(advanced = advanced)).issues)
        }
        assertNotNull(validate(draft.copy(advanced = """{"until":{"code":"return false"},"ends":{"times":3}}""")).request)
    }

    @Test fun endLimitsCannotPrecedeTheFirstRunOrOverflow() {
        val delayed = draft.copy(amount = "2", unit = ScheduleUnit.HOURS)
        for (advanced in listOf("""{"ends":{"after":"1 hour"}}""",
            """{"ends":{"at":"2026-01-01T13:00Z"}}""",
            """{"ends":{"after":"9223372036854775807 weeks"}}""",
            """{"ends":{"times":9007199254740992}}""")) {
            assertTrue(advanced, ScheduleInputIssue.ADVANCED in validate(delayed.copy(advanced = advanced)).issues)
        }
        assertNotNull(validate(delayed.copy(advanced = """{"ends":{"after":"2 hours"}}""")).request)
    }

    @Test fun utcOffsetClockStartsWithANamedServerCompatibleZone() {
        val initial = ScheduleDraft.initial(clock)
        assertEquals("UTC", initial.timezone)
        assertFalse(ScheduleInputIssue.TIMEZONE in validate(initial).issues)
    }

    @Test fun cronHasNoInventedPreviewAndRejectsSubMinuteExpressions() {
        val cron = draft.copy(timing = ScheduleTiming.CRON, cron = "0 9 * * 1-5")
        assertNotNull(validate(cron).request)
        assertNull(validate(cron).preview)
        assertNotNull(validate(cron.copy(cron = "15 0 9 * * 1-5")).request)
        assertTrue(ScheduleInputIssue.CRON in validate(cron.copy(cron = "*/5 * * * * *")).issues)
    }

    @Test fun initialDateUsesInjectedZoneRatherThanSystemDefault() {
        val localClock = Clock.fixed(clock.instant(), ZoneId.of("Pacific/Auckland"))
        val initial = ScheduleDraft.initial(localClock)
        assertEquals("Pacific/Auckland", initial.timezone)
        assertEquals("2026-01-02", initial.date)
        assertEquals("02:00", initial.time)
    }
}
