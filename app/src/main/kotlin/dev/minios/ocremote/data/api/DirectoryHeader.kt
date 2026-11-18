package dev.minios.ocremote.data.api

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.http.encodeURLParameter

private const val DIRECTORY_HEADER = "x-opencode-directory"

internal fun directoryHeaderValue(directory: String): String =
    // The server percent-decodes this header even for ASCII paths. Escape literal '%' too,
    // otherwise e.g. team%20archive targets a different directory (team archive).
    if (directory.any { it.code > 0x7f || it == '%' }) {
        directory.encodeURLParameter(spaceToPlus = false)
    } else {
        directory
    }

internal fun HttpRequestBuilder.directoryHeader(directory: String?) {
    directory?.let { header(DIRECTORY_HEADER, directoryHeaderValue(it)) }
}
