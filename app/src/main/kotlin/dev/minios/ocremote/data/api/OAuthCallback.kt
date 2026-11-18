package dev.minios.ocremote.data.api

/** A pasted callback is never fetched. Its state must belong to this authorization attempt. */
internal fun oauthAuthorizationCode(input: String, expectedState: String?): String {
    val value = input.trim()
    require(value.isNotBlank() && value.length <= 16_384)
    if (!value.contains("://")) { require(value.none { it == '\n' || it == '\r' }); return value }
    val uri = java.net.URI(value)
    require(uri.scheme?.lowercase() in setOf("http", "https"))
    val pairs = uri.rawQuery.orEmpty().split('&').map {
        java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8") to
            java.net.URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
    }
    val codes = pairs.filter { it.first == "code" }.map { it.second }
    val states = pairs.filter { it.first == "state" }.map { it.second }
    require(codes.size == 1 && codes.single().isNotBlank())
    require(expectedState != null && states == listOf(expectedState)) { "OAuth state mismatch" }
    return codes.single()
}
