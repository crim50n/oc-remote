package dev.minios.ocremote

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** Navigation only. Callback codes/tokens are accepted exclusively by the bound loopback listener. */
class SubscriptionReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
