package dev.minios.ocremote.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.data.api.ProviderInfo
import dev.minios.ocremote.data.api.ProviderModel
import dev.minios.ocremote.ui.components.LocalSettingsDesktopLayout
import dev.minios.ocremote.ui.screens.chat.ModelPickerDialog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ModelPickerWindowTest {
    @get:Rule val compose = createComposeRule()

    @Test fun phoneCloseStaysBelowListWhileErasingSearchOnlyClearsQuery() = exercisePicker(desktop = false)

    @Test fun desktopCloseStaysInHeaderEvenWithoutManageModels() = exercisePicker(desktop = true)

    private fun exercisePicker(desktop: Boolean) {
        val models = List(30) { index ->
            ProviderModel(id = "model-$index", name = "Picker model ${index.toString().padStart(2, '0')}")
        }
        val provider = ProviderInfo("fixture", "Fixture provider", models = models.associateBy { it.id })
        val visible = mutableStateOf(true)
        var selections = 0
        var managed = 0
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalSettingsDesktopLayout provides desktop) {
                    if (visible.value) ModelPickerDialog(
                        providers = listOf(provider),
                        selectedProviderId = null,
                        selectedModelId = null,
                        onSelect = { _, _ -> selections++ },
                        onManageModels = { managed++ },
                        onDismiss = { visible.value = false },
                        showManageModels = !desktop,
                    )
                }
            }
        }
        val close = hasContentDescription(label(R.string.close))
        compose.onAllNodes(close).assertCountEquals(1)
        val exit = compose.onNode(close).assertIsDisplayed()
        val list = compose.onNode(hasScrollAction() and hasAnyAncestor(isDialog()))
        val initial = exit.getUnclippedBoundsInRoot()
        val viewport = list.getUnclippedBoundsInRoot()
        if (desktop) assertTrue(initial.bottom <= viewport.top)
        else assertTrue(initial.top >= viewport.bottom)
        list.performScrollToIndex(27)
        assertEquals(initial, exit.getUnclippedBoundsInRoot())

        val search = compose.onNodeWithContentDescription(label(R.string.server_settings_search_placeholder))
        val clear = compose.onNodeWithContentDescription(label(R.string.chat_clear))
        search.performTextReplacement("not present")
        search.performImeAction()
        compose.onNodeWithText(label(R.string.server_settings_empty)).assertIsDisplayed()
        clear.assertIsDisplayed().performClick()
        clear.assertDoesNotExist()
        compose.onNodeWithText(label(R.string.server_settings_empty)).assertDoesNotExist()
        val manage = compose.onNodeWithText(label(R.string.server_settings_models))
        if (desktop) manage.assertDoesNotExist() else manage.assertIsDisplayed()
        exit.performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(0, selections)
            assertEquals(0, managed)
        }
    }

    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)
}
