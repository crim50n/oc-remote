package dev.minios.ocremote.ui.screens.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.*
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ProviderModel
import dev.minios.ocremote.ui.components.AppDialog
import dev.minios.ocremote.ui.components.AppDropdownMenu as DropdownMenu
import dev.minios.ocremote.ui.components.AppDropdownMenuItem as DropdownMenuItem
import dev.minios.ocremote.ui.components.AppPickerItemShape
import dev.minios.ocremote.ui.components.ProviderIcon
import dev.minios.ocremote.ui.components.appPopupBorder
import dev.minios.ocremote.ui.components.appPopupContainerColor
import dev.minios.ocremote.ui.components.appSelectedItemColor
import dev.minios.ocremote.ui.components.isAmoledTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModelPickerDialog(
    providers: List<ProviderInfo>,
    selectedProviderId: String?,
    selectedModelId: String?,
    onSelect: (providerId: String, modelId: String) -> Unit,
    onManageModels: () -> Unit,
    onDismiss: () -> Unit,
    showManageModels: Boolean = true,
    showModelIds: Boolean = false,
    selectedVariant: String? = null,
    onSelectVariant: ((providerId: String, modelId: String, variant: String?) -> Unit)? = null,
) {
    val isAmoled = isAmoledTheme()
    var search by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    fun isModelFree(providerId: String, model: ProviderModel): Boolean {
        if (providerId != "opencode") return false
        val cost = model.cost ?: return true
        return cost.input == 0.0
    }

    val popularProviders = remember {
        listOf("opencode", "anthropic", "github-copilot", "openai", "google", "openrouter", "vercel")
    }
    val modelGroups = remember(providers, search) {
        val query = search.trim().lowercase()
        providers
            .filter { it.models.isNotEmpty() }
            .sortedWith(
                compareBy<ProviderInfo> {
                    popularProviders.indexOf(it.id).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE
                }.thenBy { it.name.lowercase() },
            )
            .mapNotNull { provider ->
                val providerMatches = provider.name.lowercase().contains(query) || provider.id.lowercase().contains(query)
                val models = provider.models.values
                    .filter { model ->
                        query.isEmpty() || providerMatches ||
                            model.name.lowercase().contains(query) || model.id.lowercase().contains(query)
                    }
                    .sortedBy { it.name.lowercase() }
                if (models.isEmpty()) null else provider to models
            }
    }
    LaunchedEffect(modelGroups, selectedProviderId, selectedModelId) {
        if (search.isNotBlank()) return@LaunchedEffect
        var listIndex = 0
        for ((provider, models) in modelGroups) {
            val modelIndex = models.indexOfFirst { provider.id == selectedProviderId && it.id == selectedModelId }
            if (modelIndex >= 0) {
                val targetIndex = listIndex + modelIndex + 1
                if (onSelectVariant == null || listState.layoutInfo.visibleItemsInfo.none { it.index == targetIndex }) {
                    listState.scrollToItem(targetIndex)
                }
                return@LaunchedEffect
            }
            listIndex += models.size + 1
        }
    }

    AppDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth().heightIn(max = 620.dp),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .height(44.dp),
            shape = AppPickerItemShape,
            color = if (isAmoled) Color.Black else MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(
                modifier = Modifier.padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Icon(
                    Lucide.Search,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                BasicTextField(
                    value = search,
                    onValueChange = { search = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    decorationBox = { innerTextField ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (search.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.server_settings_search_placeholder),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                )
                            }
                            innerTextField()
                        }
                    },
                )
                if (search.isNotEmpty()) {
                    IconButton(
                        onClick = { search = "" },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            Lucide.X,
                            contentDescription = stringResource(R.string.close),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp),
        ) {
            if (modelGroups.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = stringResource(R.string.server_settings_empty),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
                    )
                }
            } else {
                for ((index, group) in modelGroups.withIndex()) {
                    val (provider, models) = group
                    val topPad = if (index == 0) 0.dp else 12.dp

                    item(key = "provider_header_${provider.id}") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = topPad, bottom = 2.dp, start = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ProviderIcon(
                                providerId = provider.id,
                                size = 14.dp,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                            )
                            Text(
                                text = (provider.name.ifEmpty { provider.id }).uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                letterSpacing = 1.sp
                            )
                        }
                    }

                    items(
                        models,
                        key = { "model_${provider.id}_${it.id}" }
                    ) { model ->
                        val isSelected = provider.id == selectedProviderId && model.id == selectedModelId
                        val modelName = model.name.ifEmpty { model.id }
                        val variants = model.variants?.keys.orEmpty()
                        val showVariant = onSelectVariant != null && variants.isNotEmpty()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(AppPickerItemShape)
                                .background(
                                    if (isSelected) appSelectedItemColor()
                                    else Color.Transparent
                                )
                                .then(
                                    if (isSelected && isAmoled) {
                                        Modifier.border(
                                            1.dp,
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
                                            AppPickerItemShape,
                                        )
                                    } else Modifier,
                                )
                                .then(
                                    if (showVariant) Modifier else Modifier
                                        .semantics { selected = isSelected }
                                        .clickable { onSelect(provider.id, model.id) }
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f).then(
                                    if (!showVariant) Modifier else Modifier
                                        .semantics { selected = isSelected }
                                        .clickable(role = Role.Button) { onSelect(provider.id, model.id) }
                                        .heightIn(min = 48.dp)
                                        .padding(start = 16.dp, end = 4.dp, top = 14.dp, bottom = 14.dp),
                                ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = modelName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (showModelIds) Text("${provider.id}/${model.id}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (isModelFree(provider.id, model)) {
                                        Text(
                                            text = stringResource(R.string.chat_free_label),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.8f),
                                        )
                                    }
                                }
                                if (isSelected) {
                                    Icon(
                                        Lucide.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            if (showVariant && onSelectVariant != null) {
                                ModelVariantMenu(
                                    modelKey = "${provider.id}/${model.id}",
                                    modelName = modelName,
                                    variants = variants,
                                    selectedVariant = selectedVariant.takeIf { isSelected },
                                    onSelect = { onSelectVariant(provider.id, model.id, it) },
                                )
                            }
                        }
                    }
                }
            }
        }
        if (showManageModels) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onManageModels() }
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Lucide.SlidersHorizontal,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.server_settings_models),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        }
    }
}

@Composable
private fun ModelVariantMenu(
    modelKey: String,
    modelName: String,
    variants: Set<String>,
    selectedVariant: String?,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val reasoningLabel = stringResource(R.string.chat_context_reasoning)
    val defaultLabel = stringResource(R.string.chat_default_variant)
    // Some catalogs advertise "default" explicitly. Show it once, using its exact ID if advertised.
    val defaultVariant = "default".takeIf { it in variants }
    val chosenVariant = selectedVariant?.takeIf { it in variants } ?: defaultVariant
    val shownVariant = chosenVariant?.takeUnless { it == defaultVariant }
    val levelLabel = shownVariant?.replaceFirstChar { it.uppercase() } ?: defaultLabel

    Box {
        Row(
            modifier = Modifier
                .testTag("chat-model-variant:$modelKey")
                .widthIn(min = 48.dp, max = 132.dp)
                .clip(AppPickerItemShape)
                .semantics { contentDescription = "$modelName, $reasoningLabel, $levelLabel" }
                .clickable(onClickLabel = reasoningLabel, role = Role.Button) { expanded = true }
                .heightIn(min = 48.dp)
                .padding(start = 6.dp, end = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = levelLabel,
                style = MaterialTheme.typography.labelMedium,
                color = if (shownVariant != null) MaterialTheme.colorScheme.tertiary
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                Lucide.ChevronDown,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.widthIn(min = 150.dp).appPopupBorder(),
            containerColor = appPopupContainerColor(),
        ) {
            // Keep the server's variant order after Default.
            (listOf(defaultVariant) + variants.filter { it != defaultVariant }).forEach { variant ->
                val checked = chosenVariant == variant
                val label = variant?.takeUnless { it == defaultVariant }?.replaceFirstChar { it.uppercase() }
                    ?: defaultLabel
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        expanded = false
                        onSelect(variant)
                    },
                    modifier = Modifier
                        .testTag("chat-model-variant-option:$modelKey/${variant ?: "default"}")
                        .semantics { selected = checked },
                    leadingIcon = {
                        Box(Modifier.size(18.dp)) {
                            if (checked) Icon(Lucide.Check, contentDescription = null)
                        }
                    },
                )
            }
        }
    }
}
