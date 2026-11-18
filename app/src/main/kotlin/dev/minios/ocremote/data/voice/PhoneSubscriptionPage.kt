package dev.minios.ocremote.data.voice

/** Static, self-contained loopback response. Never interpolate a callback URL, token or provider error. */
internal class PhoneSubscriptionPage(
    private val receivedTitle: String = "Authorization received",
    private val successTitle: String = "Account connected",
    private val successMessage: String = "Your account is saved on this device. Return to OC Remote to choose the account and model.",
    private val failureTitle: String = "Sign-in was not completed",
    private val failureMessage: String = "Return to OC Remote to review the result or start sign-in again.",
    private val returnLabel: String = "Return to OC Remote",
    private val closeMessage: String = "You can close this browser tab.",
    private val appPackage: String? = null,
) {
    enum class Result { RECEIVED, SUCCESS, FAILURE }
    fun html(result: Result): String {
        val success = result == Result.SUCCESS
        val title = when (result) { Result.SUCCESS -> successTitle; Result.RECEIVED -> receivedTitle; Result.FAILURE -> failureTitle }
        val message = if (success) successMessage else failureMessage
        val link = appPackage?.takeIf { it.matches(Regex("[a-zA-Z][a-zA-Z0-9_.]{1,200}")) }?.let {
            "<a href=\"intent://auth-return#Intent;scheme=$it;package=$it;end\">${escape(returnLabel)}</a>"
        }.orEmpty()
        return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>${escape(title)} · OC Remote</title><meta name="color-scheme" content="dark light">
<style>
*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;padding:24px;font:16px/1.6 system-ui,sans-serif;background:#121018;color:#eeebf5}
main{max-width:480px;width:100%;padding:36px 28px;border:1px solid #474052;border-radius:28px;background:#211d2b;box-shadow:0 24px 80px #0004;text-align:center}
.brand{letter-spacing:.12em;text-transform:uppercase;font-size:12px;color:#c2b5e0}.icon{margin:24px auto;width:68px;height:68px;display:grid;place-items:center;border-radius:50%;background:#39304b;color:#d8c5ff;font-size:32px}
h1{font-size:26px;line-height:1.25;margin:20px 0 14px}p{color:#cfc7dc}a{display:block;background:#cdb7ff;color:#29184a;border-radius:16px;padding:14px 18px;text-decoration:none;font-weight:650;margin:28px 0 16px}a:focus-visible{outline:3px solid #fff;outline-offset:4px}small{color:#aba1ba}
@media(prefers-color-scheme:light){body{background:#f5f1fa;color:#271e35}main{background:#fff;border-color:#e0d7eb}p{color:#655a73}.brand,small{color:#746782}.icon{background:#eee4ff;color:#6745a0}}
</style></head><body><main><div class="brand">OC Remote</div><div class="icon" aria-hidden="true">${if (success) "&#10003;" else if (result == Result.RECEIVED) "&#8594;" else "!"}</div>
<h1>${escape(title)}</h1><p>${escape(message)}</p>$link<small>${escape(closeMessage)}</small></main></body></html>"""
    }
    private fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;")
}
