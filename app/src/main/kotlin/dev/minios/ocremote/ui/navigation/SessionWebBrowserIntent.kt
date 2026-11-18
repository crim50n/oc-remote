package dev.minios.ocremote.ui.navigation

import android.content.Intent
import android.net.Uri

/** The sanitized session target only: no auth headers, browser extras, userinfo or query secrets. */
internal fun sessionWebBrowserIntent(link: SessionWebLink): Intent =
    Intent(Intent.ACTION_VIEW, Uri.parse(link.url)).addCategory(Intent.CATEGORY_BROWSABLE)
