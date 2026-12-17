package dev.minios.ocremote.ui.screens.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProviderDeviceCodeTest {
    @Test fun recognizesProviderInstructionsAndDedicatedUserCodeParameter() {
        assertEquals("TEST-12345", extractOAuthDeviceCode("Enter code: TEST-12345"))
        assertEquals("ABCD-EFGH", extractOAuthDeviceCode("Use `ABCD-EFGH` to sign in"))
        assertEquals("123456", extractOAuthDeviceCode("Verification code: 123456"))
        assertEquals("aB12-Cd34", extractOAuthDeviceCode("", "https://login.example/start?user_code=aB12%2DCd34"))
    }

    @Test fun neverOffersAnOAuthSecretOrAnAmbiguousInstructionAsTheDeviceCode() {
        assertNull(extractOAuthDeviceCode("Open in browser", "https://login.example/?code=AUTH-CODE&state=TEST-1234"))
        assertNull(extractOAuthDeviceCode("See https://login.example/TEST-1234"))
        assertNull(extractOAuthDeviceCode("Try AAAA-BBBB or CCCC-DDDD"))
        assertNull(extractOAuthDeviceCode("Enter code: paste the callback URL"))
        assertNull(extractOAuthDeviceCode("", "javascript:alert(1)?user_code=TEST-1234"))
    }
}
