package dev.minios.ocremote.ui.screens.sessions

import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.*

enum class ScheduleTiming(val wire: String) { DELAY("in"), DATE("at"), REPEAT("every"), CRON("cron") }
enum class ScheduleUnit(val wire: String, val seconds: Long) {
    SECONDS("seconds", 1), MINUTES("minutes", 60), HOURS("hours", 3600), DAYS("days", 86400), WEEKS("weeks", 604800),
}

data class ScheduleDraft(
    val name: String = "",
    val prompt: String = "",
    val timing: ScheduleTiming = ScheduleTiming.DELAY,
    val amount: String = "10",
    val unit: ScheduleUnit = ScheduleUnit.MINUTES,
    val date: String = "",
    val time: String = "",
    val timezone: String = ZoneId.systemDefault().id,
    val cron: String = "",
    val advanced: String = "",
    val advancedExpanded: Boolean = false,
) {
    companion object {
        fun initial(clock: Clock): ScheduleDraft {
            // Clock.fixed commonly uses ZoneOffset.UTC ("Z"); the server expects a named IANA zone.
            val zone = if (clock.zone == ZoneOffset.UTC) ZoneId.of("UTC") else clock.zone
            val local = clock.instant().plusSeconds(3600).atZone(zone)
            return ScheduleDraft(date = local.toLocalDate().toString(),
                time = local.toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm")), timezone = zone.id)
        }
    }
}

enum class ScheduleInputIssue {
    PROMPT, AMOUNT, INTERVAL, TIMEZONE, DATE_TIME, PAST, DST_GAP, DST_OVERLAP, CRON, ADVANCED,
}

data class ScheduleValidation(
    val issues: Set<ScheduleInputIssue> = emptySet(),
    val request: JsonObject? = null,
    // A client estimate for relative durations, never presented as an authoritative server next run.
    val preview: Instant? = null,
)

private const val MAX_DATE_MILLIS = 8_640_000_000_000_000L

internal fun validateSchedule(draft: ScheduleDraft, json: Json, clock: Clock): ScheduleValidation {
    val issues = linkedSetOf<ScheduleInputIssue>()
    if (draft.prompt.isBlank()) issues += ScheduleInputIssue.PROMPT
    val zone = runCatching { ZoneId.of(draft.timezone.trim()).also {
        require(it.id in ZoneId.getAvailableZoneIds() || it.id == "UTC")
    } }.getOrNull()
    if (zone == null) issues += ScheduleInputIssue.TIMEZONE
    val extras = runCatching { scheduleExtras(json, draft.advanced) }.getOrElse {
        issues += ScheduleInputIssue.ADVANCED
        buildJsonObject { }
    }
    var preview: Instant? = null
    var value = ""
    when (draft.timing) {
        ScheduleTiming.DELAY, ScheduleTiming.REPEAT -> {
            val seconds = runCatching {
                val amount = draft.amount.toLong()
                require(amount > 0 && draft.amount.all(Char::isDigit))
                Math.multiplyExact(amount, draft.unit.seconds)
            }.getOrNull()
            preview = seconds?.let { runCatching { clock.instant().plusSeconds(it).also { instant ->
                require(instant.toEpochMilli() <= MAX_DATE_MILLIS)
            } }.getOrNull() }
            if (seconds == null || preview == null) issues += ScheduleInputIssue.AMOUNT
            else if (draft.timing == ScheduleTiming.REPEAT && seconds < if ("if" in extras || "until" in extras) 15 else 60) {
                issues += ScheduleInputIssue.INTERVAL
            }
            value = "${draft.amount} ${draft.unit.wire}"
        }
        ScheduleTiming.DATE -> {
            val local = runCatching { LocalDateTime.parse("${draft.date}T${draft.time}") }.getOrNull()
            if (local == null) issues += ScheduleInputIssue.DATE_TIME
            else if (zone != null) {
                val offsets = zone.rules.getValidOffsets(local)
                when (offsets.size) {
                    0 -> issues += ScheduleInputIssue.DST_GAP
                    1 -> {
                        preview = runCatching { local.toInstant(offsets.single()).also {
                            require(it.toEpochMilli() in -MAX_DATE_MILLIS..MAX_DATE_MILLIS)
                        } }.getOrNull()
                        if (preview == null) issues += ScheduleInputIssue.DATE_TIME
                        else {
                            value = local.atOffset(offsets.single()).toString()
                            if (!preview.isAfter(clock.instant())) issues += ScheduleInputIssue.PAST
                        }
                    }
                    else -> issues += ScheduleInputIssue.DST_OVERLAP
                }
            }
        }
        ScheduleTiming.CRON -> {
            value = draft.cron.trim()
            val fields = value.split(Regex("\\s+"))
            // Effect Cron accepts five fields or six including seconds. Only one second per minute is allowed.
            if (fields.size !in 5..6 || fields.size == 6 && fields[0].toIntOrNull() !in 0..59 ||
                fields.any { !it.matches(Regex("[A-Za-z0-9*/?,\\-]+")) }) issues += ScheduleInputIssue.CRON
        }
    }
    extras["ends"]?.jsonObject?.get("at")?.jsonPrimitive?.content?.let { at ->
        val end = runCatching { OffsetDateTime.parse(at).toInstant() }.getOrNull()
        if (end == null || preview?.isAfter(end) == true) issues += ScheduleInputIssue.ADVANCED
    }
    extras["ends"]?.jsonObject?.get("after")?.jsonPrimitive?.content?.let { after ->
        val end = runCatching { clock.instant().plusSeconds(scheduleDurationSeconds(after)) }.getOrNull()
        if (end == null || preview?.isAfter(end) == true) issues += ScheduleInputIssue.ADVANCED
    }
    val request = if (issues.isEmpty()) scheduleRequest(json, draft.name, draft.prompt, draft.timing.wire,
        value, draft.timezone.trim(), draft.advanced) else null
    return ScheduleValidation(issues, request, preview)
}

/** Public Request shape, deliberately not the tagged When/Action shape returned by the API. */
internal fun scheduleRequest(json: Json, name: String, prompt: String, timing: String, value: String,
    timezone: String, advanced: String): JsonObject {
    require(prompt.isNotBlank())
    require(timing in setOf("in", "at", "every", "cron"))
    val extras = scheduleExtras(json, advanced)
    require(value.isNotBlank() || "until" in extras)
    require(value.isNotBlank() || timezone.isBlank())
    return buildJsonObject {
        name.trim().takeIf(String::isNotEmpty)?.let { put("name", it) }
        put("prompt", prompt)
        if (value.isNotBlank()) putJsonObject("when") {
            put(timing, value.trim())
            timezone.trim().takeIf(String::isNotEmpty)?.let { put("tz", it) }
        }
        extras.forEach { (key, item) -> put(key, item) }
    }
}

private fun scheduleExtras(json: Json, text: String): JsonObject {
    val extras = json.parseToJsonElement(text.ifBlank { "{}" }).jsonObject
    require(extras.keys.all { it in setOf("if", "until", "ends") } && extras.values.all { it is JsonObject })
    require(!("if" in extras && "until" in extras))
    for (key in listOf("if", "until")) extras[key]?.jsonObject?.let { condition ->
        require(condition.keys.all { it in setOf("run", "code", "is", "matches", "changes") })
        val code = condition["code"]
        val run = condition["run"]
        require((code != null) != (run != null))
        require((code ?: run)!!.jsonPrimitive.let { it.isString && it.content.isNotBlank() })
        if (code != null) require(condition.size == 1)
        require(listOf("is", "matches", "changes").count { it in condition } <= 1)
        for (field in listOf("is", "matches")) condition[field]?.let { require(it.jsonPrimitive.isString) }
        condition["changes"]?.let { require(it.jsonPrimitive.booleanOrNull != null) }
    }
    extras["ends"]?.jsonObject?.let { ends ->
        require(ends.keys.all { it in setOf("after", "at", "times") })
        ends["times"]?.let { require(!it.jsonPrimitive.isString &&
            (it.jsonPrimitive.longOrNull ?: 0) in 1..9_007_199_254_740_991L) }
        ends["after"]?.let {
            require(it.jsonPrimitive.isString && it.jsonPrimitive.content.matches(
                Regex("[1-9][0-9]* (seconds?|minutes?|hours?|days?|weeks?)")))
            scheduleDurationSeconds(it.jsonPrimitive.content)
        }
        // Advanced dates must include an offset too; never allow an ambiguous wall-clock end limit.
        ends["at"]?.let { require(it.jsonPrimitive.isString); OffsetDateTime.parse(it.jsonPrimitive.content) }
    }
    return extras
}

private fun scheduleDurationSeconds(value: String): Long {
    val (amount, unit) = value.split(' ')
    val seconds = ScheduleUnit.entries.first { it.wire.removeSuffix("s") == unit.removeSuffix("s") }.seconds
    return Math.multiplyExact(amount.toLong(), seconds)
}
