package dev.minios.ocremote.ui.screens.home

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerUrlValidationTest {
    @Test fun distinguishesMissingInvalidAndDisallowedAddresses() {
        assertEquals(ServerUrlValidation.Error.REQUIRED, validateServerUrl("  ", play = true))
        for (input in listOf("http://", "http://wrong host", "http://remote.example:65536", "ftp://remote.example")) {
            assertEquals(input, ServerUrlValidation.Error.INVALID, validateServerUrl(input, play = true))
        }
        assertEquals(ServerUrlValidation.Error.HTTPS_REQUIRED, validateServerUrl("http://remote.example", play = true))
        assertEquals(ServerUrlValidation.Error.HTTPS_REQUIRED, validateServerUrl("remote.example:4096", play = true))
    }

    @Test fun preservesFullLanAndLoopbackAndHttpsInPlay() {
        assertEquals(ServerUrlValidation.Valid("http://192.168.0.10:4096"),
            validateServerUrl("192.168.0.10:4096", play = false))
        assertEquals(ServerUrlValidation.Valid("http://127.0.0.1:4096"),
            validateServerUrl("127.0.0.1:4096", play = true))
        assertEquals(ServerUrlValidation.Valid("https://remote.example:4848"),
            validateServerUrl(" https://remote.example:4848/ ", play = true))
    }
}
