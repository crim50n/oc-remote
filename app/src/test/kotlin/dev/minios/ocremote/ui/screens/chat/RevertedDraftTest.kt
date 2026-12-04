package dev.minios.ocremote.ui.screens.chat

import dev.minios.ocremote.data.api.PromptPart
import dev.minios.ocremote.data.api.V2Protocol
import dev.minios.ocremote.data.api.v2PromptBody
import dev.minios.ocremote.di.NetworkModule
import dev.minios.ocremote.domain.model.Part
import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RevertedDraftTest {
    @get:Rule val temp = TemporaryFolder()
    private val json = NetworkModule.provideJson()

    @Test
    fun v2KeepsInlineAndMediaImagesInOrderButExcludesWorkspaceAndOtherSessions() = runBlocking {
        val media = "media:${"a".repeat(64)}"
        val message = v2Message("user", """
            {"mime":"image/png","name":"first.png","data":"AAEC","source":{"type":"inline"}},
            {"mime":"image/gif","name":"second.gif","uri":"$media","source":{"type":"inline"}},
            {"mime":"image/png","name":"workspace.png","data":"BAUG","source":{"type":"uri","uri":"file:///workspace/picture.png"}},
            {"mime":"image/gif","name":"duplicate.gif","uri":"$media"}
        """.trimIndent())
        val foreign = Part.File("foreign", "other-session", "msg", "image/png", url = "data:image/png;base64,BAUG")
        val payload = snapshotRevertedDraft(message.copy(parts = message.parts + foreign), temp.root)

        assertEquals("First line\nSecond line", payload.text)
        assertEquals(listOf("data:image/png;base64,AAEC", media, media), payload.attachmentUris)
        assertEquals(listOf("image/png", "image/gif", "image/gif"), payload.imageDetails.map { it?.mime })
        assertEquals(listOf("first.png", "second.gif", "duplicate.gif"), payload.imageDetails.map { it?.filename })
        val parts = payload.attachmentUris.zip(payload.imageDetails) { uri, details ->
            PromptPart(type = "file", url = uri, mime = details?.mime, filename = details?.filename, source = details?.source)
        }
        assertEquals(
            json.parseToJsonElement("""[
                {"uri":"data:image/png;base64,AAEC","name":"first.png","source":{"type":"inline"}},
                {"uri":"$media","name":"second.gif","source":{"type":"inline"}},
                {"uri":"$media","name":"duplicate.gif"}
            ]"""),
            v2PromptBody("new", parts).getValue("files"),
        )
    }

    @Test
    fun v1CachedImageReturnsLosslessDataAndSyntheticTextDoesNotEnterDraft() = runBlocking {
        val bytes = byteArrayOf(0, 11, 32, -3)
        val cached = File(temp.newFolder("message-images"), "cached.img").apply { writeBytes(bytes) }
        val other = temp.newFile("not-a-message-cache.img").apply { writeBytes(bytes) }
        val message = json.decodeFromString<dev.minios.ocremote.domain.model.MessageWithParts>("""
            {"info":{"role":"user","id":"msg","sessionID":"ses","time":{"created":1}},"parts":[
                {"type":"text","id":"t","sessionID":"ses","messageID":"msg","text":"Original"},
                {"type":"text","id":"s","sessionID":"ses","messageID":"msg","text":"Synthetic context","synthetic":true},
                {"type":"text","id":"i","sessionID":"ses","messageID":"msg","text":"Hidden","ignored":true},
                {"type":"file","id":"f","sessionID":"ses","messageID":"msg","mime":"image/webp","filename":"pic.webp","url":"${cached.toURI()}"},
                {"type":"file","id":"outside","sessionID":"ses","messageID":"msg","mime":"image/webp","url":"${other.toURI()}"}
            ]}
        """.trimIndent())
        val payload = snapshotRevertedDraft(ChatMessage(message.info, message.parts), temp.root)
        assertEquals("Original", payload.text)
        assertEquals(listOf("data:image/webp;base64,${Base64.getEncoder().encodeToString(bytes)}"), payload.attachmentUris)
        assertEquals("image/webp", payload.imageDetails.single()?.mime)
        assertEquals("pic.webp", payload.imageDetails.single()?.filename)
    }

    @Test
    fun syntheticV2MessageIsNotAnEditablePromptEvenIfItContainsFiles() {
        val message = v2Message("synthetic", """{"mime":"image/png","data":"AAEC","source":{"type":"inline"}}""")
        assertFalse(message.isRevertibleUserPrompt)
        assertEquals("", revertedPromptText(message))
    }

    private fun v2Message(type: String, files: String): ChatMessage {
        val parsed = V2Protocol.message(json, json.parseToJsonElement("""
            {"id":"msg","type":"$type","time":{"created":1},"text":"First line\nSecond line",
             "files":[$files],"skills":[{"name":"review","text":"Generated context"}]}
        """.trimIndent()).jsonObject, "ses")!!
        return ChatMessage(parsed.info, parsed.parts)
    }
}
