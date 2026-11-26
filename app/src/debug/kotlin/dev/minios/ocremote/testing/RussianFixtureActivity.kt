package dev.minios.ocremote.testing

import android.content.Context
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import java.util.Locale

/** Give separate Android dialog and popup windows the same locale as the fixture content. */
class RussianFixtureActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        val russian = Configuration().apply { setLocale(Locale.forLanguageTag("ru-RU")) }
        super.attachBaseContext(newBase.createConfigurationContext(russian))
    }
}
