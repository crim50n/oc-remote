package dev.minios.ocremote.ui.screens.chat

import android.graphics.drawable.Drawable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Size as CoilSize
import com.composables.icons.lucide.ImageOff
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Maximize
import com.composables.icons.lucide.RefreshCw
import com.mikepenz.markdown.coil2.Coil2ImageTransformerImpl
import com.mikepenz.markdown.model.ImageData
import com.mikepenz.markdown.model.ImageTransformer
import com.mikepenz.markdown.model.PlaceholderConfig
import dev.minios.ocremote.R
import dev.minios.ocremote.distribution.DistributionPolicy
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class MarkdownImagePreview(val drawable: Drawable, val source: String)

/** Shares the same load and retry behavior between inline and standalone Markdown images. */
internal class ChatMarkdownImageTransformer(
    private val allowServerFileLinks: Boolean,
    private val textColor: Color,
    private val onPreview: (MarkdownImagePreview) -> Unit,
) : ImageTransformer by Coil2ImageTransformerImpl {
    @Composable
    override fun transform(link: String): ImageData? = render(link)?.image

    @Composable
    fun BlockImage(link: String) {
        val (image, preview) = render(link) ?: return
        Box {
            Image(
                painter = image.painter,
                contentDescription = image.contentDescription,
                modifier = image.modifier,
                alignment = image.alignment,
                contentScale = image.contentScale,
                alpha = image.alpha,
                colorFilter = image.colorFilter,
            )
            if (preview != null) {
                Surface(
                    modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Black.copy(alpha = 0.58f),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.32f)),
                ) {
                    IconButton(onClick = preview, modifier = Modifier.size(36.dp)) {
                        Icon(
                            Lucide.Maximize,
                            contentDescription = stringResource(R.string.workspace_show_preview),
                            modifier = Modifier.size(21.dp),
                            tint = Color.White,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun render(source: String): RenderedMarkdownImage? {
        val link = source.removeSurrounding("<", ">")
        val web = link.startsWith("https://", ignoreCase = true) || link.startsWith("http://", ignoreCase = true)
        if (!allowServerFileLinks && !web) return null
        val imageLabel = stringResource(R.string.chat_image)
        val context = LocalContext.current
        var attempt by remember(link, allowServerFileLinks) { mutableIntStateOf(0) }
        val model: Any = remember(link, context, attempt) {
            when {
                web -> markdownWebImageUrl(link)
                link.startsWith("data:image/", ignoreCase = true) -> link
                link.startsWith("file:", ignoreCase = true) -> cachedMarkdownImageFile(link, context.cacheDir)
                else -> null
            }
        } ?: return RenderedMarkdownImage(failedImage(imageLabel, null))

        // A fresh painter starts a new Coil request, even when the image URL has not changed.
        val painter = key(link, attempt) {
            val request = remember(model, context) {
                ImageRequest.Builder(context).data(model)
                    .size(CoilSize.ORIGINAL)
                    .apply {
                        // A cached HTTP response may itself be the undecodable image.
                        if (web && attempt > 0) diskCachePolicy(CachePolicy.WRITE_ONLY)
                    }
                    .build()
            }
            rememberAsyncImagePainter(request)
        }
        return when (val state = painter.state) {
            is AsyncImagePainter.State.Success -> {
                // Open the successfully decoded image rather than fetching it again.
                val preview = { onPreview(MarkdownImagePreview(state.result.drawable, model as? String ?: link)) }
                val image = ImageData(painter, contentDescription = imageLabel)
                RenderedMarkdownImage(image.copy(modifier = image.modifier.clickable(onClick = preview)), preview)
            }
            is AsyncImagePainter.State.Error -> {
                // Immutable embedded bytes cannot change between attempts.
                val retry: (() -> Unit)? = if (web || model is File) ({ attempt += 1 }) else null
                RenderedMarkdownImage(failedImage(imageLabel, retry))
            }
            else -> {
                val loading = stringResource(R.string.loading)
                RenderedMarkdownImage(
                    ImageData(
                        painter,
                        contentDescription = imageLabel,
                        modifier = Modifier.size(24.dp).semantics { stateDescription = loading },
                    ),
                )
            }
        }
    }

    @Composable
    private fun failedImage(imageLabel: String, onRetry: (() -> Unit)?): ImageData {
        val unavailable = stringResource(R.string.workspace_preview_unavailable)
        val retry = stringResource(R.string.retry)
        val action = if (onRetry == null) Modifier else {
            Modifier.clickable(onClickLabel = retry, role = Role.Button, onClick = onRetry)
        }
        return ImageData(
            painter = rememberVectorPainter(if (onRetry == null) Lucide.ImageOff else Lucide.RefreshCw),
            contentDescription = imageLabel,
            modifier = Modifier
                .size(24.dp)
                .then(action)
                .semantics { stateDescription = unavailable },
            colorFilter = ColorFilter.tint(textColor.copy(alpha = 0.6f)),
        )
    }

    override fun placeholderConfig(
        density: Density,
        containerSize: Size,
        intrinsicImageSize: Size,
    ): PlaceholderConfig {
        if (containerSize.isSpecified && intrinsicImageSize.isSpecified) {
            return Coil2ImageTransformerImpl.placeholderConfig(density, containerSize, intrinsicImageSize)
        }
        // Keep unanswered or failed image loads from reserving the library's default 180 sp.
        return with(density) {
            val side = 24.dp.toSp().value
            val width = if (containerSize.isSpecified) minOf(side, containerSize.width.toSp().value) else side
            PlaceholderConfig(Size(width, side))
        }
    }

    private data class RenderedMarkdownImage(val image: ImageData, val preview: (() -> Unit)? = null)
}

private fun markdownWebImageUrl(link: String): String? {
    val url = link.toHttpUrlOrNull() ?: return null
    if (url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty()) return null
    return url.toString().takeIf { DistributionPolicy.allowsTransport(it) }
}

private fun cachedMarkdownImageFile(link: String, cacheDirectory: File): File? = try {
    val imageDirectory = File(cacheDirectory, "message-images").canonicalFile
    // Like attachment thumbnails, Markdown may only read the app-owned image cache.
    // Keep an absent cache entry retryable in case it arrives after the first attempt.
    File(URI(link)).canonicalFile.takeIf { it.parentFile == imageDirectory && !it.isDirectory }
} catch (_: URISyntaxException) {
    null
} catch (_: IllegalArgumentException) {
    null
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}
