package dev.minios.ocremote.voice

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in, one catalog GET through the installed app's selected account/proxy.
 * No sign-in/out, inference, voice session, model selection or credential export.
 * The normal account owner may refresh an expired token as for any catalog request.
 */
class PhoneSubscriptionCatalogDeviceTest {
    @Test fun existingAccountLoadsItsCatalogWithoutChangingSelection(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("ocSubscriptionCatalogCheck") == "true")
        val prefix = requireNotNull(arguments.getString("ocSubscriptionAccountPrefix"))
        require(prefix.matches(Regex("[a-f0-9]{8}")))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val repository = EntryPointAccessors.fromApplication(instrumentation.targetContext,
            PhoneSubscriptionCatalogTestAccess::class.java).phoneSubscriptionRepository()
        repository.inspect()
        val account = repository.state.value.accounts.single { it.signedIn && it.key.startsWith(prefix) }
        assertTrue(account.planEnabled)
        val models = withTimeout(60_000) { repository.catalog(account.key) }
        assertTrue("Expected available account models", models.isNotEmpty())
        assertEquals(models.size, models.map { it.slug }.distinct().size)
        assertTrue(repository.state.value.accounts.any { it.key == account.key && it.signedIn })
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "CATALOG_DEVICE_OK models=${models.size}; no inference or account selection performed\n")
        })
    }
}
