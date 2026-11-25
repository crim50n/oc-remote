package dev.minios.ocremote

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import dev.minios.ocremote.ui.components.AppPrimaryButton
import dev.minios.ocremote.ui.components.AppSecondaryButton
import dev.minios.ocremote.ui.components.AppSettingsDialog
import dev.minios.ocremote.ui.screens.about.AboutIdentity
import dev.minios.ocremote.ui.theme.OpenCodeTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsPresentationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun longSettingsFormScrollsWithoutMovingTitleOrActions() {
        val longTitle = "Settings title ".repeat(60).trim()
        compose.setContent {
            OpenCodeTheme(dynamicColor = false) {
                AppSettingsDialog(
                    title = longTitle,
                    onDismissRequest = {},
                    maxHeight = 320.dp,
                    actions = {
                        AppSecondaryButton(onClick = {}) { Text("Dismiss fixture") }
                        AppPrimaryButton(onClick = {}) { Text("Save fixture") }
                    },
                ) {
                    repeat(18) { Text("Setting $it", Modifier.padding(vertical = 12.dp)) }
                }
            }
        }
        val title = compose.onNodeWithText(longTitle).assertIsDisplayed()
        val save = compose.onNodeWithText("Save fixture").assertIsDisplayed().assertHasClickAction()
        val titleBounds = title.fetchSemanticsNode().boundsInWindow
        val saveBounds = save.fetchSemanticsNode().boundsInWindow
        compose.onNodeWithText("Setting 17").performScrollTo().assertIsDisplayed()
        assertEquals(titleBounds, title.fetchSemanticsNode().boundsInWindow)
        assertEquals(saveBounds, save.fetchSemanticsNode().boundsInWindow)
    }

    @Test fun aboutIdentityShowsBuildVersionAndDisclaimerInLightAndAmoled() {
        val amoled = mutableStateOf(false)
        compose.setContent {
            OpenCodeTheme(darkTheme = amoled.value, dynamicColor = false, amoledDark = amoled.value) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp)) {
                        AboutIdentity(BuildConfig.VERSION_NAME)
                    }
                }
            }
        }
        for (theme in listOf("light", "amoled")) {
            compose.runOnIdle { amoled.value = theme == "amoled" }
            for (text in listOf(
                compose.activity.getString(R.string.app_name),
                compose.activity.getString(R.string.about_version, BuildConfig.VERSION_NAME),
                compose.activity.getString(R.string.about_unofficial),
            )) compose.onNodeWithText(text).assertIsDisplayed()
            File(compose.activity.cacheDir, "about-identity-$theme.png").outputStream().use {
                assertTrue(compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }
}
