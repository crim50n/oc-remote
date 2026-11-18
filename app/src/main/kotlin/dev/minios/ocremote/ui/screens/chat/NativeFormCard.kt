package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.nativeFormFields
import dev.minios.ocremote.data.api.nativeFormDefaults
import dev.minios.ocremote.data.api.evaluateNativeForm
import dev.minios.ocremote.data.api.nativeFormExternalUrl
import dev.minios.ocremote.data.api.formText
import dev.minios.ocremote.data.api.formBool
import dev.minios.ocremote.ui.components.AppCardShape
import dev.minios.ocremote.ui.components.AppDialogActions
import dev.minios.ocremote.ui.components.isAmoledTheme
import kotlinx.serialization.json.*

@Composable
internal fun NativeFormCard(form: JsonObject, position: String,
    onSubmit: (List<List<String>>, (Boolean) -> Unit) -> Unit, onReject: ((Boolean) -> Unit) -> Unit,
    singleCodeSubmit: Boolean = false,
) {
    val fields = remember(form) { nativeFormFields(form) }
    val answers = remember(form) { mutableStateListOf<List<String>>().apply { addAll(nativeFormDefaults(form)) } }
    var busy by remember(form) { mutableStateOf(false) }
    var attempted by remember(form) { mutableStateOf(false) }
    var serverRejected by remember(form) { mutableStateOf(false) }
    val evaluated = evaluateNativeForm(form, answers.toList())
    val submit = {
        if (!busy) {
            attempted = true
            if (evaluated.invalid.isEmpty()) {
                busy = true
                serverRejected = false
                onSubmit(answers.toList()) { success -> busy = false; serverRejected = !success }
            }
        }
    }
    val codeOnly = singleCodeSubmit && fields.singleOrNull()?.let { field ->
        field.formText("type") == "string" && field["options"] == null && !field.formBool("hidden") &&
            field.formText("key")?.lowercase() in setOf("code", "otp", "verificationcode", "authorizationcode")
    } == true
    val amoled = isAmoledTheme()
    Card(Modifier.fillMaxWidth(), shape = AppCardShape,
        colors = CardDefaults.cardColors(containerColor = if (amoled) Color.Black else MaterialTheme.colorScheme.surfaceContainer),
        border = if (amoled) BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant) else null) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(form.formText("title") ?: stringResource(R.string.chat_question_label), Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmall)
                Text(position, style = MaterialTheme.typography.labelSmall)
            }
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                fields.forEachIndexed { index, field ->
                    val fieldKey = field.formText("key")!!
                    if (fieldKey in evaluated.active && !field.formBool("hidden")) key(fieldKey) {
                        NativeFormField(field, answers[index], !busy, attempted && fieldKey in evaluated.invalid,
                            onAnswer = { answers[index] = it }, submit = if (codeOnly) submit else null)
                    }
                }
            }
            if (serverRejected || (attempted && evaluated.invalid.isNotEmpty())) Text(stringResource(R.string.form_invalid),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            AppDialogActions(stringResource(R.string.question_cancel), stringResource(R.string.question_submit),
                onDismiss = { if (!busy) { busy = true; onReject { busy = false } } },
                onConfirm = submit, confirmEnabled = !busy)
        }
    }
}

@Composable
private fun NativeFormField(field: JsonObject, answers: List<String>, enabled: Boolean, invalid: Boolean,
    onAnswer: (List<String>) -> Unit, submit: (() -> Unit)? = null,
) {
    val type = field.formText("type")!!
    val uriHandler = LocalUriHandler.current
    var custom by remember(field) { mutableStateOf("") }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text((field.formText("title") ?: field.formText("key").orEmpty()) + if (field.formBool("required")) " *" else "",
            style = MaterialTheme.typography.labelLarge)
        field.formText("description")?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        field.formText("pattern")?.let { Text(stringResource(R.string.form_pattern, it), style = MaterialTheme.typography.bodySmall) }
        field.formText("format")?.let { Text(stringResource(R.string.form_format, it), style = MaterialTheme.typography.bodySmall) }
        listOf("minimum" to R.string.form_minimum, "maximum" to R.string.form_maximum,
            "minLength" to R.string.form_min_length, "maxLength" to R.string.form_max_length,
            "minItems" to R.string.form_min_items, "maxItems" to R.string.form_max_items).forEach { (key, label) ->
            field.formText(key)?.let { Text(stringResource(label, it), style = MaterialTheme.typography.bodySmall) }
        }
        when (type) {
            "external" -> {
                TextButton(onClick = { nativeFormExternalUrl(field.formText("url"))?.let(uriHandler::openUri) }, enabled = enabled) {
                    Text(stringResource(R.string.form_open_external))
                }
                Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { onAnswer(if (answers == listOf("true")) emptyList() else listOf("true")) },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(answers == listOf("true"), onCheckedChange = null, enabled = enabled)
                    Text(stringResource(R.string.form_external_done), style = MaterialTheme.typography.bodyMedium)
                }
            }
            "boolean" -> listOf("true" to R.string.form_yes, "false" to R.string.form_no).forEach { (value, label) ->
                Row(Modifier.fillMaxWidth().clickable(enabled = enabled) {
                    onAnswer(if (answers == listOf(value) && !field.formBool("required")) emptyList() else listOf(value))
                }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(answers == listOf(value), onClick = null, enabled = enabled)
                    Text(stringResource(label))
                }
            }
            else -> {
                val options = (field["options"] as? JsonArray)?.map { it.jsonObject }
                options?.forEach { option ->
                    val value = option.formText("value")!!
                    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) {
                        onAnswer(if (type == "multiselect") {
                            if (value in answers) answers - value else answers + value
                        } else if (value in answers && !field.formBool("required")) emptyList() else listOf(value))
                    }, verticalAlignment = Alignment.CenterVertically) {
                        if (type == "multiselect") Checkbox(value in answers, onCheckedChange = null, enabled = enabled)
                        else RadioButton(value in answers, onClick = null, enabled = enabled)
                        Column {
                            Text(option.formText("label") ?: value)
                            option.formText("description")?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
                if (options == null || field.formBool("custom")) {
                    if (submit != null) {
                        dev.minios.ocremote.ui.components.HardwareSubmitTextField(answers.firstOrNull().orEmpty(),
                            { value -> onAnswer(if (value.isEmpty()) emptyList() else listOf(value)) },
                            Modifier.fillMaxWidth(), enabled = enabled, onSubmit = submit, isError = invalid,
                            placeholder = field.formText("placeholder")?.let { text -> { Text(text) } })
                    } else OutlinedTextField(if (type == "multiselect") custom else answers.firstOrNull().orEmpty(),
                        onValueChange = { value ->
                            if (type == "multiselect") custom = value
                            else onAnswer(if (value.isEmpty()) emptyList() else listOf(value))
                        }, modifier = Modifier.fillMaxWidth(), enabled = enabled, isError = invalid,
                        placeholder = field.formText("placeholder")?.let { text -> { Text(text) } },
                        keyboardOptions = KeyboardOptions(keyboardType = when (type) {
                            "number" -> KeyboardType.Decimal
                            "integer" -> KeyboardType.Number
                            else -> when (field.formText("format")) {
                                "email" -> KeyboardType.Email
                                "uri" -> KeyboardType.Uri
                                else -> KeyboardType.Text
                            }
                        }))
                    if (type == "multiselect") {
                        IconButton(onClick = { onAnswer((answers + custom).distinct()); custom = "" }, enabled = enabled && custom.isNotBlank()) {
                            Icon(Lucide.Plus, stringResource(R.string.question_custom_answer))
                        }
                        answers.filter { value -> options.orEmpty().none { it.formText("value") == value } }.forEach { value ->
                            TextButton(onClick = { onAnswer(answers - value) }, enabled = enabled) {
                                Text(value); Icon(Lucide.X, stringResource(R.string.close))
                            }
                        }
                    }
                }
            }
        }
        if (invalid) Text(stringResource(R.string.form_invalid), color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall)
    }
}
