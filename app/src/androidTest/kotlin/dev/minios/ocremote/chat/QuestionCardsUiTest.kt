package dev.minios.ocremote.ui.screens.chat

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.R
import dev.minios.ocremote.domain.model.SseEvent.QuestionAsked
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class QuestionCardsUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun nativeChoicesStaySingleColumnAndBlackWithLargeText() {
        val form = Json.parseToJsonElement("""
            {
              "title": "Export preferences",
              "fields": [
                {"type":"string","key":"format","title":"File format","required":true,"default":"plain",
                 "options":[
                   {"label":"Plain text","value":"plain",
                    "description":"Readable in any text editor, even without an internet connection."},
                   {"label":"Rich text","value":"rich","description":"Keeps headings and emphasis."}
                 ]},
                {"type":"multiselect","key":"include","title":"Include in the export",
                 "options":[
                   {"label":"Footnotes","value":"notes"},
                   {"label":"Page numbers","value":"pages"}
                 ]}
              ]
            }
        """.trimIndent()).jsonObject
        var sent: List<List<String>>? = null
        compose.setContent {
            Fixture(amoled = true, fontScale = 1.3f) {
                NativeFormCard(form, "1 / 1", onSubmit = { answers, done ->
                    sent = answers
                    done(true)
                }, onReject = {})
            }
        }

        val plainText = choice("Plain text", Role.RadioButton).assertIsSelected()
        val richText = choice("Rich text", Role.RadioButton).assertIsNotSelected()
        val footnotes = choice("Footnotes", Role.Checkbox).assertIsOff()
        val pageNumbers = choice("Page numbers", Role.Checkbox).assertIsOff()
        val bounds = listOf(plainText, richText, footnotes, pageNumbers)
            .map { it.assertIsDisplayed().getUnclippedBoundsInRoot() }
        assertTrue(bounds.all { it.left == bounds.first().left && it.right == bounds.first().right })
        assertTrue(bounds.all { it.bottom - it.top >= 47.5.dp }) // allow for whole-pixel rounding
        assertTrue(bounds.zipWithNext().all { (above, below) -> above.bottom <= below.top })
        compose.onNodeWithText("Readable in any text editor, even without an internet connection.",
            useUnmergedTree = true).assertIsDisplayed()

        richText.performClick().assertIsSelected()
        plainText.assertIsNotSelected()
        footnotes.performClick().assertIsOn()
        pageNumbers.performClick().assertIsOn()
        footnotes.performClick().assertIsOff()

        // The selected outline and indicator sit on the same true-black surface as an unselected choice.
        listOf(plainText, pageNumbers).forEach { row ->
            val pixels = row.captureToImage().toPixelMap()
            assertEquals(Color.Black, pixels[pixels.width - pixels.width / 35, pixels.height / 2])
        }
        val screenshot = compose.onNodeWithTag(FIXTURE_TAG).captureToImage().asAndroidBitmap()
        File(context.cacheDir, "question-card-amoled.png").outputStream().use {
            assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        action(R.string.question_submit).performClick()
        compose.runOnIdle { assertEquals(listOf(listOf("rich"), listOf("pages")), sent) }
    }

    @Test fun nativeRequiredFreeTextAndFailureKeepTheDraftForRetry() {
        val form = Json.parseToJsonElement("""
            {
              "title":"Export label",
              "fields":[
                {"type":"string","key":"label","title":"Label","required":true,"minLength":3,
                 "placeholder":"Enter a label"}
              ]
            }
        """.trimIndent()).jsonObject
        val sent = mutableListOf<List<List<String>>>()
        var finishSubmission: ((Boolean) -> Unit)? = null
        compose.setContent {
            Fixture {
                NativeFormCard(form, "1 / 1", onSubmit = { answers, done ->
                    sent += answers
                    finishSubmission = done
                }, onReject = {})
            }
        }

        val submit = action(R.string.question_submit)
        val errorText = context.getString(R.string.form_invalid)
        val input = compose.onNode(hasSetTextAction())
        submit.performClick()
        assertTrue(compose.onAllNodesWithText(errorText).fetchSemanticsNodes().isNotEmpty())
        compose.runOnIdle { assertTrue(sent.isEmpty()) }

        input.performTextInput("Draft label")
        submit.performClick().assertIsNotEnabled()
        // Disabled text fields no longer expose SetText, so match the retained value.
        compose.onNodeWithText("Draft label").assertIsNotEnabled()
        compose.runOnIdle { finishSubmission!!(false) }
        submit.assertIsEnabled()
        compose.onNodeWithText(errorText).assertIsDisplayed()
        compose.onNodeWithText("Draft label").assertIsDisplayed()
        submit.performClick()
        compose.runOnIdle {
            assertEquals(List(2) { listOf(listOf("Draft label")) }, sent)
            finishSubmission!!(true)
        }
        compose.onNodeWithText(errorText).assertDoesNotExist()
    }

    @Test fun legacyStagedRadioAndCheckboxChoicesKeepTheOriginalLabelPayload() {
        val question = QuestionAsked("fixture", "local", listOf(
            QuestionAsked.Question("Destination", "Where should this go?", custom = false, options = listOf(
                QuestionAsked.Option("Local archive", "", value = "local"),
                QuestionAsked.Option("Export folder", "", value = "export"),
            )),
            QuestionAsked.Question("Extras", "What should be included?", multiple = true, custom = false, options = listOf(
                QuestionAsked.Option("Footnotes", "", value = "notes"),
                QuestionAsked.Option("Page numbers", "", value = "pages"),
            )),
        ))
        var sent: List<List<String>>? = null
        compose.setContent {
            Fixture {
                QuestionCard(question, "1 / 1", onSubmit = { answers, done ->
                    sent = answers
                    done(true)
                }, onReject = {})
            }
        }

        val submit = action(R.string.question_submit).assertIsNotEnabled()
        val archive = choice("Local archive", Role.RadioButton).assertIsNotSelected()
        archive.performClick().assertIsSelected()
        choice("Export folder", Role.RadioButton).performClick().assertIsSelected()
        archive.assertIsNotSelected()
        val footnotes = choice("Footnotes", Role.Checkbox)
        val toggle = requireNotNull(footnotes.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            toggle()
            toggle()
        }
        footnotes.assertIsOff().performClick().assertIsOn()
        choice("Page numbers", Role.Checkbox).assertIsOff()
        compose.runOnIdle { assertEquals(null, sent) }
        submit.assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf(listOf("Export folder"), listOf("Footnotes")), sent) }
    }

    @Test fun legacyStandaloneChoiceAndFreeTextStillSubmitImmediately() {
        val question = QuestionAsked("fixture", "local", listOf(
            QuestionAsked.Question("Export", "How should it be named?", options = listOf(
                QuestionAsked.Option("Use the title", "Name the export after the document title."),
            )),
        ))
        val sent = mutableListOf<List<List<String>>>()
        var finishSubmission: ((Boolean) -> Unit)? = null
        compose.setContent {
            Fixture {
                QuestionCard(question, "1 / 1", onSubmit = { answers, done ->
                    sent += answers
                    finishSubmission = done
                }, onReject = {})
            }
        }

        val choiceButton = choice("Use the title", Role.Button)
        action(R.string.question_submit).assertDoesNotExist()
        choiceButton.performClick().assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(listOf(listOf(listOf("Use the title"))), sent)
            finishSubmission!!(false)
        }
        choiceButton.assertIsEnabled()
        action(R.string.question_custom_answer).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("  My export  ")
        compose.onNodeWithContentDescription(context.getString(R.string.question_submit)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(listOf(listOf("Use the title")), listOf(listOf("My export"))), sent)
            finishSubmission!!(true)
        }
    }

    private fun action(resource: Int) = compose.onNodeWithText(context.getString(resource))

    private fun choice(label: String, role: Role) =
        compose.onNode(hasText(label) and SemanticsMatcher.expectValue(SemanticsProperties.Role, role))

    @Composable
    private fun Fixture(amoled: Boolean = false, fontScale: Float = 1f, content: @Composable () -> Unit) {
        OpenCodeTheme(darkTheme = amoled, amoledDark = amoled) {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                Box(Modifier.widthIn(max = 320.dp).background(MaterialTheme.colorScheme.background)
                    .padding(8.dp).testTag(FIXTURE_TAG)) {
                    content()
                }
            }
        }
    }

    private companion object {
        const val FIXTURE_TAG = "question-card-fixture"
    }
}
