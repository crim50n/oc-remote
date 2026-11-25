package dev.minios.ocremote.data.api

import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import java.util.concurrent.atomic.AtomicBoolean

/** Empty on the wire; Ktor's OkHttp engine marks read-channel bodies as one-shot. */
internal class OneShotEmptyRequestBody : OutgoingContent.ReadChannelContent() {
    private val consumed = AtomicBoolean(false)
    override val contentLength = 0L

    override fun readFrom(): ByteReadChannel {
        check(consumed.compareAndSet(false, true)) { "Request cannot be replayed" }
        return ByteReadChannel(ByteArray(0))
    }
}
