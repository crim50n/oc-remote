package dev.minios.ocremote.data.api

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class NativeFormTest {
    @Test fun regexAndFormatsArePreservedForAuthoritativeServerValidation() {
        val form = form("""[{"key":"date","type":"string","format":"date"},{"key":"code","type":"string","pattern":"(?<name>[a-z]+)"}]""")
        assertTrue(supportsNativeForm(form))
        val answer = v2FormAnswer(form, listOf(listOf("2026-10-30"), listOf("abc")), canonical = true)
        assertEquals(JsonPrimitive("2026-10-30"), answer["date"])
        assertEquals(JsonPrimitive("abc"), answer["code"])
    }
    private val json = Json
    private fun form(fields: String) = json.parseToJsonElement("""{"fields":$fields}""").jsonObject

    @Test fun defaultsAndConditionsProduceTypedAnswersAndOmitInactiveFields() {
        val form = form("""[
          {"key":"enabled","type":"boolean","default":true},
          {"key":"count","type":"integer","minimum":1,"maximum":10,"default":3,"when":[{"key":"enabled","op":"eq","value":true}]},
          {"key":"hidden","type":"string","hidden":true,"default":"preset"}
        ]""")
        assertTrue(supportsNativeForm(form))
        val answers = nativeFormDefaults(form)
        val result = evaluateNativeForm(form, answers)
        assertTrue(result.invalid.isEmpty())
        assertEquals(JsonPrimitive(3L), result.answer["count"])
        assertEquals(JsonPrimitive("preset"), result.answer["hidden"])
        val changed = evaluateNativeForm(form, answers.toMutableList().also { it[0] = listOf("false") })
        assertNull(changed.answer["count"])
        assertFalse("count" in changed.active)
    }

    @Test fun validatesNumbersLengthsAndSelectionCounts() {
        val form = form("""[{"key":"n","type":"number","minimum":0,"maximum":5},
          {"key":"s","type":"string","required":true,"minLength":2},
          {"key":"m","type":"multiselect","required":true,"minItems":1,"maxItems":1,"options":[{"value":"v","label":"Label"}]}]""")
        assertEquals(setOf("n", "s", "m"), evaluateNativeForm(form, listOf(listOf("NaN"), listOf("a"), emptyList())).invalid)
        val valid = evaluateNativeForm(form, listOf(listOf("2.5"), listOf("ok"), listOf("v")))
        assertTrue(valid.invalid.isEmpty())
        assertEquals(JsonPrimitive(2.5), valid.answer["n"])
        assertEquals(JsonArray(listOf(JsonPrimitive("v"))), valid.answer["m"])
    }

    @Test fun externalStepRequiresExplicitAcknowledgement() {
        val form = form("""[{"key":"auth","type":"external","url":"https://example.com/auth"}]""")
        assertTrue(supportsNativeForm(form))
        assertEquals(setOf("auth"), evaluateNativeForm(form, listOf(emptyList())).invalid)
        assertEquals(JsonPrimitive(true), evaluateNativeForm(form, listOf(listOf("true"))).answer["auth"])
        assertFalse(supportsNativeForm(form("""[{"key":"bad","type":"external","url":"file:///secret"}]""")))
        assertEquals(listOf(emptyList<String>()), nativeFormDefaults(form("""[{"key":"auth","type":"external","url":"https://example.com","default":true}]""")))
    }

    @Test fun conditionsCascadeAndUnansweredDoesNotSatisfyNotEqual() {
        val form = form("""[{"key":"a","type":"string"},
          {"key":"b","type":"string","when":[{"key":"a","op":"neq","value":"hide"}]},
          {"key":"c","type":"string","when":[{"key":"b","op":"eq","value":"yes"}]}]""")
        val result = evaluateNativeForm(form, listOf(emptyList(), listOf("yes"), listOf("secret")))
        assertEquals(setOf("a"), result.active)
        assertTrue(result.answer.isEmpty())
    }

    @Test fun nativeOptionsUseValuesEvenWhenTheyMatchAnotherLabel() {
        val form = form("""[{"key":"pick","type":"string","options":[{"label":"first","value":"second"},{"label":"second","value":"third"}]}]""")
        assertEquals(JsonPrimitive("second"), v2FormAnswer(form, listOf(listOf("second")), canonical = true)["pick"])
    }
}
