package dev.minios.ocremote.service

import android.content.Context
import android.util.AtomicFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileNotFoundException
import javax.inject.Inject
import javax.inject.Singleton

internal const val PUSH_REPLAY_WINDOW_MS = 24 * 60 * 60 * 1000L
private const val PUSH_CLOCK_SKEW_MS = 10 * 60 * 1000L
private const val MAX_ENTRIES = 4096

internal fun timelyPush(time: Long, now: Long): Boolean =
    time in (now - PUSH_REPLAY_WINDOW_MS)..(now + PUSH_CLOCK_SKEW_MS)

internal fun pushAlertKey(serverId: String, revision: String, id: String): String =
    permissionDigest("${serverId.length}:$serverId${revision.length}:$revision$id")

internal data class SharedAlertKey(val key: String, val wireKey: String = key, val attention: Boolean = false)

internal data class AlertClaim(val ledger: PushAlertsLedger, val post: Boolean, val cleared: Boolean = false)

/** Highest authenticated timestamp (show or clear) per saved-profile generation and opaque ID. */
@Serializable
internal data class PushAlertsLedger(
    val events: Map<String, PushAlertSeen> = emptyMap(),
    val overflowClearThrough: Long = 0,
    val wireAliases: Map<String, String> = emptyMap(),
) {
    fun accepts(key: String, time: Long, now: Long): Boolean =
        timelyPush(time, now) && time > (events[key]?.time ?: overflowClearThrough) &&
            (key in events || events.size < MAX_ENTRIES)

    fun stillShown(key: String, time: Long): Boolean = events[key]?.let { !it.clear && it.time == time } == true

    fun remember(key: String, time: Long, clear: Boolean = false, attention: Boolean = false): PushAlertsLedger {
        val latest = events[key]
        if (latest != null && (latest.time > time || latest.time == time && (!clear || latest.clear))) return this
        if (latest == null && events.size >= MAX_ENTRIES) {
            // Do not evict an unexpired tombstone. If full, fail closed for unknown IDs through this clear.
            return if (clear && time > overflowClearThrough) copy(overflowClearThrough = time) else this
        }
        return copy(events = events + (key to PushAlertSeen(time, clear, attention || latest?.attention == true)))
    }

    fun claim(alert: SharedAlertKey, time: Long, now: Long): AlertClaim {
        if (!timelyPush(time, now)) return AlertClaim(this, post = false)
        var saved = this
        var clearsPrevious = false
        if (alert.key != alert.wireKey) {
            val known = wireAliases[alert.wireKey]
            if (known != null && known != alert.key) return AlertClaim(this, post = false)
            if (known == null && wireAliases.size >= MAX_ENTRIES) return AlertClaim(this, post = false)
            saved = copy(wireAliases = wireAliases + (alert.wireKey to alert.key))
            // A legacy wire ID may have been cleared before its typed show revealed the
            // request/session ID. Transfer that marker in the same transaction.
            events[alert.wireKey]?.let { previous ->
                val latest = saved.events[alert.key]
                if (previous.clear && alert.attention) {
                    saved = saved.remember(alert.key, maxOf(latest?.time ?: 0, previous.time), clear = true, attention = true)
                    return AlertClaim(saved, post = false, cleared = true)
                }
                saved = saved.remember(alert.key, previous.time, previous.clear, alert.attention)
                clearsPrevious = previous.clear && latest != null && latest.time <= previous.time
            }
        }
        // A permission/form request is immutable and never reopens. SSE has no request clock,
        // so only the request ID, not local receipt time versus the server clock, orders it.
        if ((alert.attention && alert.key in saved.events) || !saved.accepts(alert.key, time, now)) {
            return AlertClaim(saved, post = false, cleared = clearsPrevious)
        }
        return AlertClaim(saved.remember(alert.key, time, attention = alert.attention), post = true, cleared = clearsPrevious)
    }

    fun clear(keys: Set<String>, time: Long, forceAttention: Boolean): Pair<PushAlertsLedger, Set<String>> {
        val addresses = keys + keys.mapNotNull(wireAliases::get)
        var next = this
        val retired = mutableSetOf<String>()
        addresses.forEach { key ->
            val previous = events[key]
            val attention = forceAttention || previous?.attention == true
            if (attention || (previous?.time ?: 0) <= time) {
                next = next.remember(key, maxOf(previous?.time ?: 0, time), clear = true, attention = attention)
                retired += key
            }
        }
        // Clear legacy cards that used an opaque pre-dedupe wire tag.
        wireAliases.forEach { (wire, canonical) -> if (canonical in retired) retired += wire }
        return next to retired
    }

    fun prune(now: Long): PushAlertsLedger {
        val oldest = now - PUSH_REPLAY_WINDOW_MS
        val current = events.filterValues { it.time >= oldest }
        return PushAlertsLedger(
            current, overflowClearThrough.takeIf { it >= oldest } ?: 0,
            wireAliases.filter { (wire, canonical) -> wire in current || canonical in current },
        )
    }
}

@Serializable
internal data class PushAlertSeen(val time: Long, val clear: Boolean, val attention: Boolean = false)

/** No push text, credentials, or raw server/request IDs are retained here or included in backup. */
@Singleton
internal class PushAlertsLedgerStore(
    path: File,
    private val json: Json,
) {
    @Inject constructor(@ApplicationContext context: Context, json: Json) :
        this(File(context.noBackupFilesDir, "push-alerts-ledger.json"), json)

    private val file = AtomicFile(path)
    private var cached: PushAlertsLedger? = null

    @Synchronized
    fun read(): PushAlertsLedger {
        cached?.let { return it }
        val loaded = try {
            file.openRead().bufferedReader().use { json.decodeFromString<PushAlertsLedger>(it.readText()) }
        } catch (e: FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            PushAlertsLedger()
        }
        cached = loaded
        return loaded
    }

    /** The journal update and platform publication share the same lock as clears and SSE claims. */
    @Synchronized
    fun show(
        alert: SharedAlertKey,
        time: Long,
        now: Long,
        onClear: () -> Unit = {},
        publish: () -> Unit,
    ) {
        val result = read().prune(now).claim(alert, time, now)
        write(result.ledger)
        if (result.cleared) onClear()
        if (result.post) publish()
    }

    /** Record a turn seen in the active chat before it can become an off-screen replay. */
    @Synchronized
    fun consumeIf(alert: SharedAlertKey, time: Long, now: Long, condition: () -> Boolean): Boolean {
        if (!condition()) return false
        val result = read().prune(now).claim(alert, time, now)
        write(result.ledger)
        return true
    }

    @Synchronized
    fun clear(
        keys: Set<String>,
        time: Long,
        now: Long,
        forceAttention: Boolean = false,
        cancel: (Set<String>) -> Unit,
    ) {
        if (!timelyPush(time, now)) return
        val (updated, retired) = read().prune(now).clear(keys, time, forceAttention)
        write(updated)
        cancel(retired)
    }

    private fun write(ledger: PushAlertsLedger) {
        if (ledger == cached) return
        val output = file.startWrite()
        try {
            output.write(json.encodeToString(ledger).toByteArray(Charsets.UTF_8))
            file.finishWrite(output)
            cached = ledger
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }
}
