package dev.minios.ocremote

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Compatibility for return links in browser tabs opened by older installations.
 * This activity only brings the app forward; OAuth grants belong to the bound loopback listener.
 */
class SubscriptionReturnActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The link may have opened this activity in the browser's task. Select the app's
        // task before bringing MainActivity forward, without clearing its existing stack.
        startActivity(Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
