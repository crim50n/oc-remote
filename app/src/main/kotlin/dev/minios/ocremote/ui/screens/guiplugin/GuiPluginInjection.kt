package dev.minios.ocremote.ui.screens.guiplugin

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** JSON is data, never HTML, a URL, or an executable object literal (notably __proto__). */
internal fun guiPluginJavascriptValue(value: JsonElement): String = guiPluginJavascriptJson(value.toString())

internal fun guiPluginJavascriptJson(json: String): String =
    "JSON.parse(${JsonPrimitive(json).toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")})"
