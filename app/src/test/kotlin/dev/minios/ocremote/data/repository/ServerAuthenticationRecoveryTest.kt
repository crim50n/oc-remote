package dev.minios.ocremote.data.repository

import dev.minios.ocremote.domain.model.ServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerAuthenticationRecoveryTest {
    private val first = ServerConfig("first", "https://same.test", password = "wrong", localConnectionRevision = "a")
    private val second = first.copy(id = "second", password = null, localConnectionRevision = "b")

    @Test
    fun confirmedRejectionIsScopedToOneProfileAndRetryClearsIt() {
        val states = ServerConnectionStateRepository()
        states.updateConfigurations(listOf(first, second))
        val firstAttempt = states.beginAuthenticationAttempt(first)
        val passwordlessAttempt = states.beginAuthenticationAttempt(second)
        assertEquals(emptySet<ServerProfileRevision>(), states.authenticationRequired.value)

        // A transport failure on the passwordless profile does not ask it to sign in.
        states.finishAuthenticationAttempt(passwordlessAttempt, rejected = false)
        states.finishAuthenticationAttempt(firstAttempt, rejected = true)
        assertEquals(setOf(first.savedProfileRevision()), states.authenticationRequired.value)

        val retry = states.beginAuthenticationAttempt(first)
        states.finishAuthenticationAttempt(firstAttempt, rejected = true)
        assertEquals(emptySet<ServerProfileRevision>(), states.authenticationRequired.value)
        states.finishAuthenticationAttempt(retry, rejected = true)
        assertEquals(setOf(first.savedProfileRevision()), states.authenticationRequired.value)
    }

    @Test
    fun editRemovalAndIdenticalCredentialAbaRetireInFlightRejection() {
        val states = ServerConnectionStateRepository()
        states.updateConfigurations(listOf(first, second))
        val oldAttempt = states.beginAuthenticationAttempt(first)
        val edited = first.copy(password = "fixed", localConnectionRevision = "edited")
        states.updateConfigurations(listOf(edited, second))
        states.finishAuthenticationAttempt(oldAttempt, rejected = true)
        assertEquals(emptySet<ServerProfileRevision>(), states.authenticationRequired.value)
        assertNull(states.beginAuthenticationAttempt(first))

        val editedAttempt = states.beginAuthenticationAttempt(edited)
        states.updateConfigurations(listOf(second))
        states.finishAuthenticationAttempt(editedAttempt, rejected = true)
        val readded = first.copy(localConnectionRevision = "readded")
        states.updateConfigurations(listOf(readded, second))
        val retry = states.beginAuthenticationAttempt(readded)
        states.finishAuthenticationAttempt(oldAttempt, rejected = true)
        states.finishAuthenticationAttempt(editedAttempt, rejected = true)
        assertEquals(emptySet<ServerProfileRevision>(), states.authenticationRequired.value)

        states.retireAuthentication(readded.id)
        states.finishAuthenticationAttempt(retry, rejected = true)
        assertEquals(emptySet<ServerProfileRevision>(), states.authenticationRequired.value)
    }
}
