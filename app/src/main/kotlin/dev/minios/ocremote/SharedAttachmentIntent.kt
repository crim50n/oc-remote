package dev.minios.ocremote

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

// Bound the pending payload that can be copied into saved Activity/navigation state.
internal const val MAX_SHARED_TEXT_CHARS = 16 * 1024
internal const val MAX_SHARED_STREAMS = 20
private const val MAX_SHARED_URI_CHARS = 4 * 1024
private const val MAX_SHARE_ITEMS_TO_INSPECT = 64

internal class SharedAttachmentIntent(val deliveryId: String, val uris: List<Uri>, val text: String? = null)

/** Match the official share loader's explicit-stream and plain-text precedence. */
internal fun Intent.sharedDraft(context: Context, deliveryId: String): SharedAttachmentIntent? {
    val explicitStreams = when (action) {
        Intent.ACTION_SEND -> listOfNotNull(readShareExtra {
            IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java)
        })
        Intent.ACTION_SEND_MULTIPLE -> readShareExtra {
            IntentCompat.getParcelableArrayListExtra(this, Intent.EXTRA_STREAM, Uri::class.java)
                ?.asSequence()?.take(MAX_SHARE_ITEMS_TO_INSPECT)?.filterIsInstance<Uri>()?.toList()
        }.orEmpty()
        else -> return null
    }

    val clipItems = clipData?.let { clip ->
        (0 until minOf(clip.itemCount, MAX_SHARE_ITEMS_TO_INSPECT)).asSequence().map(clip::getItemAt)
    }.orEmpty()
    // EXTRA_TEXT can be a CharSequence or a list of them, including on older API levels.
    @Suppress("DEPRECATION")
    val extraText = readShareExtra { extras?.get(Intent.EXTRA_TEXT) }
    val textParts = when (extraText) {
        is CharSequence -> sequenceOf(extraText)
        is ArrayList<*> -> extraText.asSequence().take(MAX_SHARE_ITEMS_TO_INSPECT).filterIsInstance<CharSequence>()
        else -> emptySequence()
    }
    val declaredText = readShareExtra { hasExtra(Intent.EXTRA_TEXT) } == true
    val sharedText = boundedShareText(textParts) ?: boundedShareText(
        clipItems.filter { it.uri == null }.mapNotNull { it.text },
    )
    // ClipData on a text/link share can contain a chooser thumbnail. A photo share with
    // a caption (image/*) can still carry its actual attachments solely in ClipData.
    val typedAsNonText = type?.startsWith("text/", ignoreCase = true) == false
    val streamCandidates = if (explicitStreams.isNotEmpty()) explicitStreams.asSequence()
        else if (typedAsNonText || (!declaredText && sharedText == null)) clipItems.mapNotNull { it.uri }
        else emptySequence()
    val streams = streamCandidates.toList()
    val text = sharedText ?: if (streams.isEmpty()) boundedShareText(
        readShareExtra { getCharSequenceExtra(Intent.EXTRA_SUBJECT) }?.let { sequenceOf(it) }.orEmpty(),
    ) else null
    return sharedDraftDelivery(context, deliveryId, streams.asSequence(), text)
}

internal fun sharedDraftDelivery(
    context: Context,
    deliveryId: String,
    streams: Sequence<Uri>,
    text: String?,
): SharedAttachmentIntent? {
    val uris = streams.take(MAX_SHARE_ITEMS_TO_INSPECT).distinct()
        .filter { isForeignSharedContent(context, it) }.take(MAX_SHARED_STREAMS).toList()
    if (uris.isEmpty() && text.isNullOrBlank()) return null
    return SharedAttachmentIntent(deliveryId, uris, text)
}

private fun isForeignSharedContent(context: Context, uri: Uri): Boolean {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.toString().length > MAX_SHARED_URI_CHARS) return false
    // Android permits a user ID prefix on a content authority. Neither it nor URI encoding
    // should make this app's provider eligible as an external share.
    val authority = uri.authority?.substringAfterLast('@')?.takeIf(String::isNotBlank) ?: return false
    if (authority.equals(context.packageName, ignoreCase = true) ||
        authority.startsWith("${context.packageName}.", ignoreCase = true)
    ) return false
    return readShareExtra { context.packageManager.resolveContentProvider(authority, 0)?.packageName } != context.packageName
}

private fun boundedShareText(parts: Sequence<CharSequence>): String? {
    val texts = linkedSetOf<String>()
    var remaining = MAX_SHARED_TEXT_CHARS
    for (part in parts.take(MAX_SHARE_ITEMS_TO_INSPECT)) {
        val trimmed = part.trim()
        var end = minOf(trimmed.length, remaining)
        if (end in 1 until trimmed.length && trimmed[end - 1].isHighSurrogate()) end--
        if (end == 0) continue
        val next = trimmed.subSequence(0, end).toString()
        if (texts.add(next)) remaining -= next.length + 2 // leave room for the paragraph separator
        if (remaining <= 0) break
    }
    return texts.joinToString("\n\n").takeIf(String::isNotBlank)
}

private inline fun <T> readShareExtra(read: () -> T): T? = try {
    read()
} catch (_: RuntimeException) {
    // Malformed parcels or provider metadata must not crash the exported entry point.
    null
}
