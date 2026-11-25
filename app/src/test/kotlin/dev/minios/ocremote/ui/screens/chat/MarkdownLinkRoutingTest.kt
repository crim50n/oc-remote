package dev.minios.ocremote.ui.screens.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import com.mikepenz.markdown.utils.buildMarkdownAnnotatedString
import dev.minios.ocremote.data.api.parseServerFileLink
import dev.minios.ocremote.ui.components.interactiveMarkdownLinks
import dev.minios.ocremote.ui.components.linkifyMarkdownBareWebText
import dev.minios.ocremote.ui.components.openMarkdownLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownLinkRoutingTest {
    private class Rendered(source: String, allowWorkspaceLinks: Boolean = true) {
        val browser = mutableListOf<String>()
        val workspace = mutableListOf<String>()
        val rendered = linkifyMarkdownBareWebText(source, ChatMarkdownFlavour).buildMarkdownAnnotatedString(
            TextStyle.Default, SpanStyle(), SpanStyle(), ChatMarkdownFlavour,
            interactiveMarkdownLinks(ChatMarkdownAnnotator, Color.Blue, allowWorkspaceLinks) {
                openMarkdownLink(it, workspace::add, browser::add)
            },
        )
        val links: List<AnnotatedString.Range<LinkAnnotation>>
            get() = rendered.getLinkAnnotations(0, rendered.length)
        val labels get() = links.map { rendered.text.substring(it.start, it.end) }

        fun tapLinks() {
            links.forEach { range -> requireNotNull(range.item.linkInteractionListener).onClick(range.item) }
        }

        fun assertNoLinks() {
            assertTrue(rendered.text, links.isEmpty())
            assertTrue(rendered.text, rendered.getStringAnnotations("MARKDOWN_URL", 0, rendered.length).isEmpty())
        }
    }

    @Test fun screenshotNetworkDiagnosticsAreNeverClickable() {
        val cases = listOf("443/TCP", "31.13.72.48:443/TCP", "53/udp", "[2001:db8::1]:443/tcp", "www.example.com:443/TCP")
        cases.forEach { token ->
            for (source in listOf(token, "`$token`", "[diagnostic]($token)", "[diagnostic][ref]\n\n[ref]: $token")) {
                val rendered = Rendered(source)
                assertTrue(source, rendered.rendered.text.contains(if (source.startsWith("[diagnostic]")) "diagnostic" else token))
                rendered.assertNoLinks()
                assertEquals(emptyList<String>(), rendered.workspace)
                assertEquals(emptyList<String>(), rendered.browser)
            }
        }
        Rendered("[www.example.com](31.13.72.48:443/TCP)").assertNoLinks()
    }

    @Test fun bareHostsLinkAcrossMarkdownTokensAndPreserveUrlParts() {
        val targets = listOf(
            "example.com" to "https://example.com",
            "docs.example.com:8443/help?x=1&y=2#top" to "https://docs.example.com:8443/help?x=1&y=2#top",
            "31.13.72.48" to "https://31.13.72.48",
            "31.13.72.48:8080/status" to "https://31.13.72.48:8080/status",
            "[2001:db8::1]:8080/status" to "https://[2001:db8::1]:8080/status",
            "www.example.com/help#top" to "https://www.example.com/help#top",
        )
        targets.forEach { (host, expected) ->
            val source = "Try ($host)."
            val rendered = Rendered(source)
            assertEquals(source, rendered.rendered.text.trim())
            assertEquals(source, listOf(host), rendered.labels)
            rendered.tapLinks()
            assertEquals(source, listOf(expected), rendered.browser)
            assertTrue(rendered.workspace.isEmpty())
        }
    }

    @Test fun inlineCodeExplicitLinksReferencesAndAutolinksRouteToExternal() {
        val targets = listOf(
            "`example.org:8443/help`" to "https://example.org:8443/help",
            "[docs](example.org)" to "https://example.org",
            "[status](31.13.72.48:8080/status)" to "https://31.13.72.48:8080/status",
            "[docs][ref]\n\n[ref]: example.org:8443/help" to "https://example.org:8443/help",
            "http://31.13.72.48:443/TCP" to "http://31.13.72.48:443/TCP",
            "<https://example.org/docs>" to "https://example.org/docs",
            "[Email](mailto:help@example.org)" to "mailto:help@example.org",
            "[Call](tel:+15550123)" to "tel:+15550123",
        )
        targets.forEach { (source, expected) ->
            val rendered = Rendered(source, allowWorkspaceLinks = false)
            rendered.tapLinks()
            assertEquals(source, listOf(expected), rendered.browser)
            assertTrue(rendered.workspace.isEmpty())
        }
    }

    @Test fun genuineWorkspacePathsIncludingExplicitDisambiguationAndLineAnchorsArePreserved() {
        val targets = listOf(
            "`app/build/outputs/apk/debug/app-debug.apk`" to "app/build/outputs/apk/debug/app-debug.apk",
            "`README.md`" to "README.md",
            "`settings.gradle.kts`" to "settings.gradle.kts",
            "`Main.kt:12`" to "Main.kt:12",
            "`src/main.kt#L4-L8`" to "src/main.kt#L4-L8",
            "`/tmp/report.pdf`" to "/tmp/report.pdf",
            "`C:\\project\\file.kt:12`" to "C:\\project\\file.kt:12",
            "`./example.com`" to "./example.com",
            "`./31.13.72.48:443/TCP`" to "./31.13.72.48:443/TCP",
            "[local](./example.com/README.md#L4)" to "./example.com/README.md#L4",
            "[source][ref]\n\n[ref]: file:///tmp/Referenced.kt#L12" to "file:///tmp/Referenced.kt#L12",
        )
        targets.forEach { (source, expected) ->
            val rendered = Rendered(source)
            rendered.tapLinks()
            assertEquals(source, listOf(expected), rendered.workspace)
            assertTrue(rendered.browser.isEmpty())
            Rendered(source, allowWorkspaceLinks = false).assertNoLinks()
        }
        assertEquals(12, parseServerFileLink("Main.kt:12")?.line)
        assertEquals(8, parseServerFileLink("src/main.kt#L4-L8")?.endLine)
    }

    @Test fun disallowedOrNonLinkTextCannotReachEitherCallback() {
        listOf(
            "README.md", "src/Main.kt", "./www.example.com", "//www.example.com/share", "999.13.72.48:443",
            "user@example.com", "example.com:99999", "`foo()`", "`src/*.kt`", "`./gradlew assembleDebug`",
            "```\nexample.org\n```", "[bad](file://another-host/root.txt)", "[bad](//example.org/file)",
            "[bad](javascript:alert%281%29)", "[bad](content://media/file)", "[bad](intent://example.org)",
            "[bad](example.com:99999)", "[bad](999.13.72.48:443)", "[bad](https:///local/path)",
            "[bad](https://user:secret@example.org)", "[bad](%00.txt)", "[bad](~/.ssh/file)",
        ).forEach { source ->
            Rendered(source).assertNoLinks()
        }
        val opened = mutableListOf<String>()
        listOf("443/TCP", "31.13.72.48:443/TCP", "javascript:alert(1)", "file://another-host/file",
            "//example.org", "999.13.72.48:443", "example.org:99999").forEach {
            openMarkdownLink(it, opened::add, opened::add)
        }
        assertEquals(emptyList<String>(), opened)
    }
}
