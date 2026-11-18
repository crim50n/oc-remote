package dev.minios.ocremote.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPanelBlurPolicyTest {
    @Test fun renderEffectStartsAtApi31() {
        assertFalse(chatPanelSupportsBlur(26))
        assertFalse(chatPanelSupportsBlur(30))
        assertTrue(chatPanelSupportsBlur(31))
        assertTrue(chatPanelSupportsBlur(34))
    }
}
