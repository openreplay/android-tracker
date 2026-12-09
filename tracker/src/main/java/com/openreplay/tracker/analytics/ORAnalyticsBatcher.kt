package com.openreplay.tracker.analytics

import com.google.gson.GsonBuilder
import com.openreplay.tracker.managers.DebugUtils
import java.io.ByteArrayOutputStream
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal typealias ORAnalyticsItem = Map<String, Any?>

/**
 * Sends a JSON body to `/v1/sdk/i` and reports the HTTP status, or null when there was
 * no session or no response. The completion may run on any thread.
 */
internal typealias ORAnalyticsSend = (body: ByteArray, completion: (Int?) -> Unit) -> Unit

internal val analyticsGson = GsonBuilder().serializeNulls().create()

/** The queue [ORAnalyticsBatcher] drains; shared so a send in flight also takes what is queued meanwhile. */
internal class ORAnalyticsQueue {
    val userActions = ArrayList<ORAnalyticsItem>()
    val events = ArrayList<ORAnalyticsItem>()

    fun isEmpty() = userActions.isEmpty() && events.isEmpty()
}

/**
 * Queues events and user actions and sends them to `/v1/sdk/i`. Port of batcher.ts in the
 * web tracker's analytics module, by way of the Flutter and iOS SDKs.
 *
 * Not thread-safe: every call must be made on [executor], which send completions return to.
 */
internal class ORAnalyticsBatcher(
    private val executor: ScheduledExecutorService,
    private val send: ORAnalyticsSend,
    maxBodyBytes: Int = 900 * 1024,
) {
    companion object {
        const val AUTOSEND_INTERVAL_MS = 5_000L
        const val MAX_QUEUED = 1000
        const val MIN_BODY_BYTES = 1024

        /** 401 is retried: the batch goes out under the next session's token. */
        fun isRetryable(status: Int) = status == 401 || status == 429 || status >= 500

        fun body(actions: List<ByteArray>, events: List<ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            fun list(items: List<ByteArray>) = items.forEachIndexed { i, item ->
                if (i > 0) out.write(','.code)
                out.write(item)
            }
            out.write("""{"data":{"user_actions":[""".toByteArray())
            list(actions)
            out.write("""],"events":[""".toByteArray())
            list(events)
            out.write("]}}".toByteArray())
            return out.toByteArray()
        }

        private fun trim(queue: MutableList<ORAnalyticsItem>) {
            if (queue.size <= MAX_QUEUED) return
            queue.subList(0, queue.size - MAX_QUEUED).clear()
            DebugUtils.warn("analytics queue full, oldest entries dropped")
        }
    }

    /**
     * Ingest rejects a body over `BEACON_SIZE_LIMIT` (1 MB by default, counted after gzip is
     * undone). Halved on a 413 from a server set lower.
     */
    var maxBodyBytes = maxBodyBytes
        private set

    val pending = ORAnalyticsQueue()
    private var timer: ScheduledFuture<*>? = null
    private var inFlight = false
    private val idleWaiters = ArrayList<() -> Unit>()

    /** Bumped by start() and stop(), so the final send of a stop() ends at the next start(). */
    private var runId = 0

    /** Between the tracker's start and stop. */
    var running = false
        private set

    /** Set during a cold start: its session is not recorded, so the backend would drop anything sent under its token. */
    var holding = false

    fun addUserAction(action: ORAnalyticsItem) {
        pending.userActions.add(action)
        trim(pending.userActions)
    }

    fun addEvent(event: ORAnalyticsItem) {
        pending.events.add(event)
        trim(pending.events)
    }

    fun start() {
        running = true
        runId++
        timer?.cancel(false)
        timer = executor.scheduleWithFixedDelay(
            { flush() }, AUTOSEND_INTERVAL_MS, AUTOSEND_INTERVAL_MS, TimeUnit.MILLISECONDS
        )
    }

    /** Sends what is queued under the session that is ending, then sends nothing until the next start(). */
    fun stop() {
        timer?.cancel(false)
        timer = null
        running = false
        val id = ++runId
        // A send in flight ends after its current batch; the rest goes out after it.
        whenIdle {
            if (runId != id || holding || pending.isEmpty()) return@whenIdle
            inFlight = true
            sendLoop(pending, { runId == id && !holding }) { endFlight() }
        }
    }

    /**
     * One send at a time, so a failed batch can go back to the front of the queue without
     * overtaking anything queued after it. A send in flight also takes what is queued
     * meanwhile; [completion] runs once it is done.
     */
    fun flush(completion: (() -> Unit)? = null) {
        if (inFlight) {
            completion?.let { idleWaiters.add(it) }
            return
        }
        if (!running || holding || pending.isEmpty()) {
            completion?.invoke()
            return
        }
        inFlight = true
        sendLoop(pending, { running && !holding }) {
            endFlight()
            completion?.invoke()
        }
    }

    /**
     * Logout: what is queued now goes out under the current session, and what is queued from
     * here on waits for [holding] to be lifted. The cut is made when this is called;
     * [completion] runs once that send settles.
     */
    fun sendQueuedAndHold(completion: () -> Unit) {
        val cut = ORAnalyticsQueue()
        cut.userActions.addAll(pending.userActions)
        cut.events.addAll(pending.events)
        pending.userActions.clear()
        pending.events.clear()
        holding = true
        whenIdle {
            inFlight = true
            sendLoop(cut, { true }) {
                // Not delivered: better under the next session than not at all.
                pending.userActions.addAll(0, cut.userActions)
                pending.events.addAll(0, cut.events)
                trim(pending.userActions)
                trim(pending.events)
                endFlight()
                completion()
            }
        }
    }

    private fun whenIdle(block: () -> Unit) {
        if (inFlight) idleWaiters.add { whenIdle(block) } else block()
    }

    private fun endFlight() {
        inFlight = false
        val waiters = idleWaiters.toList()
        idleWaiters.clear()
        waiters.forEach { it() }
    }

    private fun sendLoop(q: ORAnalyticsQueue, canSend: () -> Boolean, done: () -> Unit) {
        if (!canSend() || q.isEmpty()) {
            done()
            return
        }
        val squashed = squashUserActions(q.userActions)
        q.userActions.clear()
        q.userActions.addAll(squashed)

        // Items from the front while the body stays under the limit, and at least one, so an
        // oversized item cannot block the queue.
        var size = 0
        fun take(items: List<ORAnalyticsItem>): Pair<Int, List<ByteArray>> {
            var count = 0
            val out = ArrayList<ByteArray>()
            for (item in items) {
                val bytes = try {
                    analyticsGson.toJson(item).toByteArray()
                } catch (e: Exception) {
                    // Values are made JSON-safe when queued, so this is not expected.
                    DebugUtils.error("analytics: item is not JSON, dropped: ${e.message}")
                    count++
                    continue
                }
                if (size > 0 && size + bytes.size > maxBodyBytes) break
                size += bytes.size + 1
                out.add(bytes)
                count++
            }
            return count to out
        }

        val (actionCount, actionBytes) = take(q.userActions)
        // Events wait until every user action before them has gone out.
        val (eventCount, eventBytes) =
            if (actionCount == q.userActions.size) take(q.events) else 0 to emptyList()
        val sentActions = ArrayList(q.userActions.subList(0, actionCount))
        val sentEvents = ArrayList(q.events.subList(0, eventCount))
        q.userActions.subList(0, actionCount).clear()
        q.events.subList(0, eventCount).clear()

        send(body(actionBytes, eventBytes)) { status ->
            executor.execute {
                fun requeue() {
                    q.userActions.addAll(0, sentActions)
                    q.events.addAll(0, sentEvents)
                    trim(q.userActions)
                    trim(q.events)
                }
                when {
                    status != null && status in 200..299 -> sendLoop(q, canSend, done)
                    status == 413 && sentActions.size + sentEvents.size > 1 && maxBodyBytes > MIN_BODY_BYTES -> {
                        maxBodyBytes /= 2
                        requeue()
                        sendLoop(q, canSend, done)
                    }
                    status != null && !isRetryable(status) -> {
                        DebugUtils.error("analytics batch rejected ($status), dropped")
                        sendLoop(q, canSend, done)
                    }
                    else -> {
                        requeue()
                        done()
                    }
                }
            }
        }
    }
}

/**
 * Merges user actions of the same type and user between identity actions, so a burst of
 * `set` calls goes out as one. Port of `dedupePeopleEvents`.
 */
internal fun squashUserActions(actions: List<ORAnalyticsItem>): List<ORAnalyticsItem> {
    val out = ArrayList<ORAnalyticsItem>()
    val part = ArrayList<ORAnalyticsItem>()
    for (action in actions) {
        if (action["type"] == "identity") {
            out.addAll(squash(part))
            out.add(action)
            part.clear()
        } else {
            part.add(action)
        }
    }
    out.addAll(squash(part))
    return out
}

private fun squash(actions: List<ORAnalyticsItem>): List<ORAnalyticsItem> {
    val squashed = ArrayList<ORAnalyticsItem>()
    // Keyed by user as well: merging actions aimed at different users would misattribute them.
    val indexByKey = HashMap<String, Int>()
    for (action in actions) {
        val type = action["type"] as? String ?: ""
        val key = "$type|${action["user_id"] ?: ""}"
        val prevIndex = indexByKey[key]
        // Merging moves this action back to where the earlier one was queued, so it is
        // skipped when something in between touches the same keys.
        if (prevIndex == null || touchedAfter(squashed, prevIndex, action)) {
            indexByKey[key] = squashed.size
            squashed.add(action)
            continue
        }
        val prev = payloadOf(squashed[prevIndex])
        val next = payloadOf(action)
        val merged: Map<String, Any?> = when (type) {
            "increment_property" -> (prev.keys + next.keys).associateWith { addNumbers(prev[it], next[it]) }
            // The backend keeps the first value for a key.
            "set_property_once" -> next + prev
            else -> prev + next
        }
        squashed[prevIndex] = action + ("payload" to merged)
    }
    return squashed
}

private fun touchedAfter(actions: List<ORAnalyticsItem>, index: Int, action: ORAnalyticsItem): Boolean {
    val keys = payloadOf(action).keys
    val user = action["user_id"] ?: ""
    for (i in index + 1 until actions.size) {
        val other = actions[i]
        if ((other["user_id"] ?: "") != user) continue
        val payload = other["payload"] as? Map<*, *> ?: return true
        if (keys.any { payload.containsKey(it) }) return true
    }
    return false
}

@Suppress("UNCHECKED_CAST")
private fun payloadOf(action: ORAnalyticsItem): Map<String, Any?> =
    action["payload"] as? Map<String, Any?> ?: emptyMap()

private fun addNumbers(a: Any?, b: Any?): Number {
    val l = a as? Number ?: 0
    val r = b as? Number ?: 0
    fun Number.isWhole() = this is Int || this is Long || this is Short || this is Byte
    return if (l.isWhole() && r.isWhole()) l.toLong() + r.toLong() else l.toDouble() + r.toDouble()
}
