package dev.minios.ocremote.ui.screens.sessions

import org.junit.Assert.*
import org.junit.Test

class ArtifactPreviewPolicyTest {
    @Test fun syntheticOriginIsUniqueAndSnapshotHasNoFallbackToOtherFiles() {
        val source = linkedMapOf("index.html" to "<h1>Local</h1>")
        val first = ArtifactPreviewPolicy(source, "index.html")
        val second = ArtifactPreviewPolicy(source, "index.html")
        source["index.html"] = "Replaced"
        assertNotEquals(first.origin, second.origin)
        assertEquals("<h1>Local</h1>", first.text(first.entryUrl!!))
        assertNull(first.text(second.entryUrl!!))
        assertNull(first.text("${first.origin}/missing.txt"))
    }

    @Test fun previewRejectsNetworkFileContentJavascriptIntentUserInfoPortsAndWrites() {
        val policy = ArtifactPreviewPolicy(mapOf("index.html" to "OK"), "index.html")
        listOf("https://example.com/index.html", "http://${policy.origin.substringAfter("://")}/index.html",
            "file:///index.html", "content://artifact/index.html", "javascript:alert(1)", "data:text/html,test",
            "intent://artifact", "${policy.origin}:443/index.html",
            policy.origin.replace("https://", "https://user:pass@") + "/index.html",
            "${policy.origin}.attacker.example/index.html").forEach { assertNull(it, policy.text(it)) }
        assertNull(policy.text(policy.entryUrl!!, "POST"))
        assertNull(policy.text(policy.entryUrl!!, "HEAD"))
        assertTrue(ArtifactPreviewPolicy.CSP.contains("connect-src 'none'"))
        assertTrue(ArtifactPreviewPolicy.CSP.contains("sandbox allow-scripts;"))
        assertFalse(ArtifactPreviewPolicy.CSP.contains("allow-same-origin"))
        assertTrue(ArtifactPreviewPolicy.CSP.contains("form-action 'none'"))
        assertTrue(ArtifactPreviewPolicy.CSP.contains("worker-src 'none'"))
    }

    @Test fun traversalEncodedSeparatorsAndMalformedEscapesNeverResolve() {
        val policy = ArtifactPreviewPolicy(mapOf("index.html" to "OK", "folder/asset.js" to "JS"), "index.html")
        listOf("../index.html", "./index.html", "%2e%2e/index.html", "folder%2fasset.js",
            "folder%5casset.js", "folder//asset.js", "folder/../index.html", "%00index.html", "%GG").forEach {
            assertNull(it, policy.text("${policy.origin}/$it"))
        }
        assertEquals("JS", policy.text("${policy.origin}/folder/asset.js?v=1#fragment"))
    }

    @Test fun unicodePlusLiteralPercentAndSpacesRoundTripAsNamesRatherThanDoubleDecodedPaths() {
        listOf("dir/a+b.html", "dir/a b.html", "dir/日本語.html", "dir/%2e%2e.html").forEach { path ->
            val policy = ArtifactPreviewPolicy(mapOf(path to "Exact $path"), path)
            assertEquals(path, policy.path(policy.entryUrl!!))
            assertEquals("Exact $path", policy.text(policy.entryUrl!!))
        }
        assertNull(ArtifactPreviewPolicy(mapOf("a" to "A"), "missing").entryUrl)
    }

    @Test fun publishedLinksResolveServerRelativeViewWithoutCredentialsAndRejectUnsafeSchemes() {
        assertEquals("https://server.example:8443/api/experimental/artifacts/art_a/view/",
            artifactPublishedUrl("/api/experimental/artifacts/art_a/view/", "https://user:secret@server.example:8443/prefix"))
        assertEquals("https://provider.example/view?q=1#result",
            artifactPublishedUrl("https://provider.example/view?q=1#result", "https://server.example"))
        listOf("javascript:alert(1)", "file:///secret", "content://secret", "//attacker.example/view", "relative.html",
            "https://user:secret@provider.example/view", "https://provider.example\\@attacker.example/view",
            "https://provider.example/view\n", "https://provider.example:99999/view").forEach {
            assertNull(it, artifactPublishedUrl(it, "https://server.example"))
        }
    }

    @Test fun localPathAndDraftValidationNeverSelectsAnAbsentEntry() {
        listOf("", "/absolute", "../escape", "a/../b", "a//b", "a\\b", "a\u0000b").forEach {
            assertFalse(it, validArtifactPath(it))
        }
        assertTrue(validArtifactPath("folder/my file.html"))
        assertFalse(validArtifactDraft(ArtifactDraftText(title = "Title", files = emptyMap())))
        assertFalse(validArtifactDraft(ArtifactDraftText(title = " ")))
        assertFalse(validArtifactDraft(ArtifactDraftText(title = "Title", entry = "missing")))
        assertFalse(validArtifactDraft(ArtifactDraftText(title = "Title", files = mapOf("index.html" to "x".repeat(2 * 1024 * 1024)))))
    }
}
