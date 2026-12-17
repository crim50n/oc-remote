package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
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
import dev.minios.ocremote.ui.components.appAmoledBorder
import dev.minios.ocremote.ui.components.appPopupContainerColor
import dev.minios.ocremote.ui.components.appSelectedItemColor
import dev.minios.ocremote.ui.components.isAmoledTheme
import dev.minios.ocremote.ui.components.mirrorForRtl
import kotlinx.serialization.json.*

@Composable
internal fun NativeFormCard(form: JsonObject, position: String?,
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
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = AppCardShape,
        colors = CardDefaults.cardColors(
            containerColor = if (isAmoledTheme()) appPopupContainerColor() else colors.surfaceContainer,
        ),
        border = appAmoledBorder(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                Text(
                    text = form.formText("title") ?: stringResource(R.string.chat_question_label),
                    modifier = Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleSmall,
                )
                if (!position.isNullOrEmpty()) {
                    Text(position, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                }
            }
            Column(
                modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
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
internal fun NativeFormField(field: JsonObject, answers: List<String>, enabled: Boolean, invalid: Boolean,
    onAnswer: (List<String>) -> Unit, submit: (() -> Unit)? = null,
    externalLink: (@Composable (String) -> Unit)? = null,
    choice: (@Composable (String, Boolean, String?, Boolean, () -> Unit) -> Unit)? = null,
) {
    @Composable
    fun Choice(label: String, selected: Boolean, description: String? = null, multiple: Boolean = false, onClick: () -> Unit) {
        if (choice != null) choice(label, selected, description, multiple, onClick)
        else QuestionChoiceRow(label, selected, enabled, description, multiple, onClick)
    }
    val type = field.formText("type")!!
    val uriHandler = LocalUriHandler.current
    var custom by remember(field) { mutableStateOf("") }
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = (field.formText("title") ?: field.formText("key").orEmpty()) +
                if (field.formBool("required")) " *" else "",
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.titleSmall,
        )
        field.formText("description")?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        field.formText("pattern")?.let { Text(stringResource(R.string.form_pattern, it), style = MaterialTheme.typography.bodySmall) }
        field.formText("format")?.let { Text(stringResource(R.string.form_format, it), style = MaterialTheme.typography.bodySmall) }
        listOf("minimum" to R.string.form_minimum, "maximum" to R.string.form_maximum,
            "minLength" to R.string.form_min_length, "maxLength" to R.string.form_max_length,
            "minItems" to R.string.form_min_items, "maxItems" to R.string.form_max_items).forEach { (key, label) ->
            field.formText(key)?.let { Text(stringResource(label, it), style = MaterialTheme.typography.bodySmall) }
        }
        when (type) {
            "external" -> {
                val url = nativeFormExternalUrl(field.formText("url"))
                if (externalLink != null && url != null) externalLink(url)
                else TextButton(onClick = { url?.let(uriHandler::openUri) }, enabled = enabled) {
                    Text(stringResource(R.string.form_open_external))
                }
                Choice(
                    label = stringResource(R.string.form_external_done),
                    selected = answers == listOf("true"),
                    multiple = true,
                    onClick = { onAnswer(if (answers == listOf("true")) emptyList() else listOf("true")) },
                )
            }
            "boolean" -> Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf("true" to R.string.form_yes, "false" to R.string.form_no).forEach { (value, label) ->
                    Choice(
                        label = stringResource(label),
                        selected = answers == listOf(value),
                        onClick = {
                            onAnswer(if (answers == listOf(value) && !field.formBool("required")) emptyList() else listOf(value))
                        },
                    )
                }
            }
            else -> {
                val options = (field["options"] as? JsonArray)?.map { it.jsonObject }
                val multiple = type == "multiselect"
                if (!options.isNullOrEmpty()) {
                    Column(
                        modifier = if (multiple) Modifier else Modifier.selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        options.forEach { option ->
                            val value = option.formText("value")!!
                            Choice(
                                label = option.formText("label") ?: value,
                                description = option.formText("description"),
                                selected = value in answers,
                                multiple = multiple,
                                onClick = {
                                    onAnswer(if (multiple) {
                                        if (value in answers) answers - value else answers + value
                                    } else if (value in answers && !field.formBool("required")) emptyList() else listOf(value))
                                },
                            )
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

/** A null selection represents an immediate-submit action, not a staged radio choice. */
@Composable
internal fun QuestionChoiceRow(
    label: String,
    selected: Boolean?,
    enabled: Boolean,
    description: String? = null,
    multiple: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val action = when {
        selected == null -> Modifier.clickable(
            enabled = enabled,
            role = Role.Button,
            onClickLabel = stringResource(R.string.question_submit),
            onClick = onClick,
        )
        multiple -> Modifier.toggleable(
            value = selected,
            enabled = enabled,
            role = Role.Checkbox,
            onValueChange = { onClick() },
        )
        else -> Modifier.selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
    }
    val shape = MaterialTheme.shapes.small
    val background = if (selected == true) appSelectedItemColor() else appPopupContainerColor()
    val border = if (selected == true) {
        BorderStroke(1.dp, if (enabled) colors.primary else colors.outline)
    } else {
        appAmoledBorder() ?: BorderStroke(1.dp, colors.outlineVariant)
    }
    Row(
        modifier = Modifier.fillMaxWidth().clip(shape).background(background).border(border, shape)
            .then(action).heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected != null) {
            if (multiple) Checkbox(selected, onCheckedChange = null, enabled = enabled)
            else RadioButton(selected, onClick = null, enabled = enabled)
        }
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
            if (!description.isNullOrBlank()) {
                Text(description, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        if (selected == null) {
            Icon(
                imageVector = Lucide.SendHorizontal,
                contentDescription = null,
                modifier = Modifier.size(16.dp).mirrorForRtl(),
                tint = if (enabled) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.38f),
            )
        }
    }
}
