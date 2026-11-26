package dev.minios.ocremote

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.minios.ocremote.ui.screens.home.HOME_SERVER_CONTENT_TAG
import java.util.concurrent.CancellationException
import org.junit.Rule
import org.junit.Test
import org.junit.Assume.assumeFalse
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement

/** Navigation only: never edits fields, saves a server, or opens a connection. */
@RunWith(AndroidJUnit4::class)
class PhysicalDeviceSmokeTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    private val sanitizedFailures = object : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val context = InstrumentationRegistry.getInstrumentation().targetContext
                val keyguard = context.getSystemService(android.content.Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
                assumeFalse("Unlock the device before running physical navigation", keyguard.isKeyguardLocked)
                smokeStep("activity-start-or-finish") { base.evaluate() }
            }
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(sanitizedFailures).around(compose)

    @Test
    fun navigatesSettingsAddServerAndAboutWithoutSaving() {
        smokeStep("home-start") {
            assertHome()
        }
        smokeStep("settings-open") {
            openHomeMenuItem(R.string.settings_title)
            compose.onNodeWithText(label(R.string.settings_language)).performScrollTo().assertIsDisplayed()
        }
        smokeStep("settings-back") {
            Espresso.pressBack()
            assertHome()
        }
        val serverUrl = hasText(label(R.string.server_url)) and hasSetTextAction() and hasAnyAncestor(isDialog())
        smokeStep("add-server-open") {
            openHomeMenuItem(R.string.home_add_server)
            compose.onNode(serverUrl).performScrollTo().assertIsDisplayed()
        }
        smokeStep("add-server-cancel") {
            compose.onNode(hasText(label(R.string.server_cancel)) and hasAnyAncestor(isDialog())).performClick()
            compose.onNode(serverUrl).assertDoesNotExist()
            assertHome()
        }
        smokeStep("about-open") {
            openHomeMenuItem(R.string.about_title)
            compose.onNodeWithText(label(R.string.app_name)).assertIsDisplayed()
            compose.onNodeWithText(compose.activity.getString(R.string.about_version, BuildConfig.VERSION_NAME))
                .assertIsDisplayed()
        }
        smokeStep("about-back") {
            Espresso.pressBack()
            assertHome()
        }
    }

    private fun label(resourceId: Int): String = compose.activity.getString(resourceId)

    private fun assertHome() {
        compose.onNodeWithTag(HOME_SERVER_CONTENT_TAG).assertIsDisplayed()
    }

    private fun openHomeMenuItem(resourceId: Int) {
        // Both phone and desktop have a global toolbar outside the server cards.
        val toolbarOverflow = hasContentDescription(label(R.string.more_options)) and
            !hasAnyAncestor(hasTestTag(HOME_SERVER_CONTENT_TAG))
        compose.onNode(toolbarOverflow).assertIsDisplayed().performClick()
        compose.onNode(hasText(label(resourceId)) and hasAnyAncestor(isPopup()))
            .assertIsDisplayed().performClick()
    }

    private fun smokeStep(stage: String, action: () -> Unit) {
        try {
            action()
        } catch (failure: SanitizedSmokeFailure) {
            throw failure
        } catch (_: CancellationException) {
            throw CancellationException("Physical smoke cancelled")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw SanitizedSmokeFailure("interrupted")
        } catch (_: AssertionError) {
            throw SanitizedSmokeFailure(stage)
        } catch (_: Exception) {
            throw SanitizedSmokeFailure(stage)
        }
    }

    private class SanitizedSmokeFailure(stage: String) :
        AssertionError("Physical smoke failed at stage: $stage")
}
