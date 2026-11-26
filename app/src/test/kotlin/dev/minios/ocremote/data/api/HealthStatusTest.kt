package dev.minios.ocremote.data.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthStatusTest {
    @Test
    fun `health status preserves authentication and HTTP errors`() {
        assertNull(healthStatusException(200))
        assertTrue(healthStatusException(401) is ServerAuthenticationException)
        assertEquals(403, (healthStatusException(403) as ServerHealthHttpException).statusCode)
        assertEquals(503, (healthStatusException(503) as ServerHealthHttpException).statusCode)
    }
}
