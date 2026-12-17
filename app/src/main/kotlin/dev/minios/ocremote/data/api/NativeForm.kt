package dev.minios.ocremote.data.api

import kotlinx.serialization.json.*

internal fun nativeFormFields(form: JsonObject): List<JsonObject> = form["fields"]!!.jsonArray.map { it.jsonObject }
internal fun JsonObject.formText(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.formBool(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
internal fun nativeFormExternalUrl(value: String?): String? = value?.let {
    runCatching { java.net.URI(it) }.getOrNull()?.takeIf { uri ->
        uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null
    }?.toString()
}

internal fun supportsNativeForm(form: JsonObject): Boolean = runCatching {
    val fields = nativeFormFields(form)
    val earlier = mutableSetOf<String>()
    val keys = mutableSetOf<String>()
    fields.isNotEmpty() && fields.all { field ->
        val key = field.formText("key") ?: return@all false
        val type = field.formText("type")
        val conditions = (field["when"] as? JsonArray).orEmpty()
        val options = field["options"] as? JsonArray
        val closedEmpty = type in setOf("string", "multiselect") && !field.formBool("custom") &&
            (options != null || type == "multiselect" || field["custom"] == JsonPrimitive(false)) && options.isNullOrEmpty()
        val supported = type in setOf("string", "number", "integer", "boolean", "multiselect", "external") &&
            !closedEmpty && key !in keys && (field.formText("format") == null || field.formText("format") in setOf("email", "uri", "date", "date-time")) &&
            conditions.all { condition -> condition.jsonObject.formText("key") in earlier &&
                condition.jsonObject.formText("op") in setOf("eq", "neq") } &&
            (!field.formBool("hidden") || !field.formBool("required") || (field["default"] != null && field["default"] != JsonNull)) &&
            (type != "external" || nativeFormExternalUrl(field.formText("url")) != null)
        keys += key
        if (type != "external") earlier += key
        supported
    }
}.getOrDefault(false)

internal fun nativeFormDefaults(form: JsonObject): List<List<String>> = nativeFormFields(form).map { field ->
    if (field.formText("type") == "external") return@map emptyList()
    when (val value = field["default"]) {
        null, JsonNull -> emptyList()
        is JsonArray -> value.map { it.jsonPrimitive.content }
        else -> listOf(value.jsonPrimitive.content)
    }
}

internal data class NativeFormEvaluation(val answer: JsonObject, val active: Set<String>, val invalid: Set<String>)

private fun equalFormValues(first: JsonElement, second: JsonElement?): Boolean {
    if (first == second) return true
    val a = first as? JsonPrimitive ?: return false
    val b = second as? JsonPrimitive ?: return false
    return !a.isString && !b.isString && a.doubleOrNull != null && a.doubleOrNull == b.doubleOrNull
}

/** Check a canonical answer at the request boundary as well as in the form UI. */
internal fun validNativeFormAnswer(fields: JsonArray, answer: JsonObject): Boolean = runCatching {
    val form = buildJsonObject { put("fields", fields) }
    if (!supportsNativeForm(form)) return false
    val values = nativeFormFields(form).map { field ->
        when (val value = answer[field.formText("key")]) {
            null -> emptyList()
            is JsonArray -> value.map { it.jsonPrimitive.content }
            else -> listOf(value.jsonPrimitive.content)
        }
    }
    val evaluation = evaluateNativeForm(form, values)
    evaluation.invalid.isEmpty() && evaluation.answer.keys == answer.keys &&
        evaluation.answer.all { (key, value) -> equalFormValues(value, answer[key]) }
}.getOrDefault(false)

internal fun evaluateNativeForm(form: JsonObject, answers: List<List<String>>): NativeFormEvaluation {
    val fields = nativeFormFields(form)
    require(fields.size == answers.size)
    val output = linkedMapOf<String, JsonElement>()
    val active = linkedSetOf<String>()
    val invalid = linkedSetOf<String>()
    fields.forEachIndexed { index, field ->
        val key = requireNotNull(field.formText("key"))
        val visible = (field["when"] as? JsonArray).orEmpty().all { element ->
            val condition = element.jsonObject
            val previous = output[condition.formText("key")] ?: return@all false
            val equal = if (previous is JsonArray) previous.any { equalFormValues(it, condition["value"]) }
                else equalFormValues(previous, condition["value"])
            if (condition.formText("op") == "eq") equal else !equal
        }
        if (!visible) return@forEachIndexed
        active += key
        try {
            val values = answers[index]
            val type = field.formText("type")
            if (values.isEmpty() && type != "external") {
                require(!field.formBool("required"))
                return@forEachIndexed
            }
            val value = when (type) {
                "external" -> { require(values == listOf("true")); JsonPrimitive(true) }
                "boolean" -> { require(values.size == 1); JsonPrimitive(values.single().toBooleanStrict()) }
                "integer", "number" -> {
                    require(values.size == 1)
                    val number = values.single().toDouble().also { require(it.isFinite()) }
                    field.formText("minimum")?.toDouble()?.let { require(number >= it) }
                    field.formText("maximum")?.toDouble()?.let { require(number <= it) }
                    if (type == "integer") {
                        require(number % 1.0 == 0.0 && kotlin.math.abs(number) <= 9_007_199_254_740_991.0)
                        JsonPrimitive(number.toLong())
                    } else JsonPrimitive(number)
                }
                "string", "multiselect" -> {
                    val options = (field["options"] as? JsonArray)?.map { it.jsonObject.formText("value") }
                    if (options != null && !field.formBool("custom")) require(values.all { it in options })
                    if (type == "string") {
                        require(values.size == 1)
                        val text = values.single()
                        require(!field.formBool("required") || text.isNotEmpty())
                        field.formText("minLength")?.toInt()?.let { require(text.length >= it) }
                        field.formText("maxLength")?.toInt()?.let { require(text.length <= it) }
                        // Pattern/format validation remains authoritative on the server. Java
                        // regex and date parsers do not have ECMAScript's exact semantics.
                        JsonPrimitive(text)
                    } else {
                        require(!field.formBool("required") || values.isNotEmpty())
                        field.formText("minItems")?.toInt()?.let { require(values.size >= it) }
                        field.formText("maxItems")?.toInt()?.let { require(values.size <= it) }
                        JsonArray(values.distinct().map(::JsonPrimitive))
                    }
                }
                else -> error("Unsupported form field")
            }
            output[key] = value
        } catch (_: IllegalArgumentException) { invalid += key }
    }
    return NativeFormEvaluation(JsonObject(output), active, invalid)
}
