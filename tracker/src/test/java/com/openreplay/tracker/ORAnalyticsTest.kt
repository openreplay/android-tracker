package com.openreplay.tracker

import com.google.gson.GsonBuilder
import com.google.gson.ToNumberPolicy
import com.google.gson.reflect.TypeToken
import com.openreplay.tracker.analytics.ORAnalytics
import com.openreplay.tracker.analytics.ORAnalyticsBatcher
import com.openreplay.tracker.analytics.ORAnalyticsItem
import com.openreplay.tracker.analytics.ORAnalyticsSend
import com.openreplay.tracker.analytics.ORAnalyticsStorage
import com.openreplay.tracker.analytics.squashUserActions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private val gson = GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create()
private val mapType = object : TypeToken<Map<String, Any?>>() {}.type

/** Records what would go to `/v1/sdk/i` and answers with queued statuses (200 once they run out). */
private class FakeIngest {
    val sent = mutableListOf<Map<String, Any?>>()
    val bodySizes = mutableListOf<Int>()
    val statuses = ArrayDeque<Int?>()

    /** Answers 413 to bodies over this size. */
    var limit: Int? = null

    /** Holds the next send's completion in [deferred] instead of answering. */
    var deferNext = false
    var deferred: ((Int?) -> Unit)? = null

    val send: ORAnalyticsSend = { body, completion ->
        val limit = limit
        if (limit != null && body.size > limit) {
            completion(413)
        } else {
            val status = if (statuses.isEmpty()) 200 else statuses.removeFirst()
            bodySizes.add(body.size)
            val json: Map<String, Any?> = gson.fromJson(String(body), mapType)
            @Suppress("UNCHECKED_CAST")
            sent.add(json["data"] as Map<String, Any?>)
            if (deferNext) {
                deferNext = false
                deferred = completion
            } else {
                completion(status)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun eventNames(): List<List<String>> =
        sent.map { data -> (data["events"] as List<Map<String, Any?>>).map { it["name"] as String } }
}

private fun action(type: String, payload: Map<String, Any?>, user: String = "u"): ORAnalyticsItem =
    mapOf("type" to type, "user_id" to user, "payload" to payload)

class SquashUserActionsTest {
    @Test
    fun `merges a burst of the same action for one user`() {
        val out = squashUserActions(
            listOf(
                action("set_property", mapOf("a" to 1, "b" to 1)),
                action("set_property", mapOf("b" to 2)),
                action("set_property_once", mapOf("c" to 1)),
                action("set_property_once", mapOf("c" to 2, "d" to 2)),
                action("increment_property", mapOf("n" to 1)),
                action("increment_property", mapOf("n" to 2, "m" to 1)),
            )
        )
        assertEquals(
            listOf(
                mapOf("a" to 1, "b" to 2),
                mapOf("c" to 1, "d" to 2),
                mapOf("n" to 3L, "m" to 1L),
            ),
            out.map { it["payload"] },
        )
    }

    @Test
    fun `keeps order when something in between touches the same key`() {
        val out = squashUserActions(
            listOf(
                action("set_property", mapOf("a" to 1)),
                action("increment_property", mapOf("a" to 1)),
                action("set_property", mapOf("a" to 5)),
            )
        )
        assertEquals(listOf(mapOf("a" to 1), mapOf("a" to 1), mapOf("a" to 5)), out.map { it["payload"] })
    }

    @Test
    fun `fractional increments stay fractional`() {
        val out = squashUserActions(
            listOf(
                action("increment_property", mapOf("n" to 1)),
                action("increment_property", mapOf("n" to java.math.BigDecimal("0.5"))),
            )
        )
        assertEquals(mapOf("n" to 1.5), out.single()["payload"])
    }

    @Test
    fun `does not merge across users or identity actions`() {
        val out = squashUserActions(
            listOf(
                action("set_property", mapOf("a" to 1), "u1"),
                action("set_property", mapOf("a" to 2), "u2"),
                mapOf("type" to "identity", "user_id" to "u1"),
                action("set_property", mapOf("a" to 3), "u1"),
            )
        )
        assertEquals(
            listOf("set_property u1", "set_property u2", "identity u1", "set_property u1"),
            out.map { "${it["type"]} ${it["user_id"]}" },
        )
    }
}

class ORAnalyticsBatcherTest {
    private val ingest = FakeIngest()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private lateinit var batcher: ORAnalyticsBatcher

    private fun <T> onQueue(block: () -> T): T = executor.submit<T> { block() }.get()

    private fun makeBatcher(maxBodyBytes: Int = 900 * 1024) {
        batcher = ORAnalyticsBatcher(executor, ingest.send, maxBodyBytes)
        onQueue { batcher.start() }
    }

    @Before
    fun setUp() = makeBatcher()

    @After
    fun tearDown() {
        onQueue { batcher.stop() }
        executor.shutdownNow()
    }

    private fun add(vararg names: String) = onQueue { names.forEach { batcher.addEvent(mapOf("name" to it)) } }

    private fun flush() {
        val done = CountDownLatch(1)
        executor.execute { batcher.flush { done.countDown() } }
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `a failed send goes back ahead of what was queued since`() {
        add("a")
        ingest.statuses.add(null)
        flush()
        add("b")
        flush()
        assertEquals(listOf(listOf("a"), listOf("a", "b")), ingest.eventNames())
    }

    @Test
    fun `a 401 is kept for the next session, a 400 is dropped`() {
        add("a")
        ingest.statuses.addAll(listOf(401, 400))
        flush()
        flush()
        flush()
        assertEquals(listOf(listOf("a"), listOf("a")), ingest.eventNames())
    }

    @Test
    fun `a logout cut sends what was queued before it and holds the rest`() {
        add("a", "b")
        val cut = CountDownLatch(1)
        onQueue {
            batcher.sendQueuedAndHold { cut.countDown() }
            batcher.addEvent(mapOf("name" to "c"))
        }
        assertTrue(cut.await(5, TimeUnit.SECONDS))
        flush()
        assertEquals(listOf(listOf("a", "b")), ingest.eventNames())
        onQueue { batcher.holding = false }
        flush()
        assertEquals(listOf(listOf("a", "b"), listOf("c")), ingest.eventNames())
    }

    @Test
    fun `holds everything during a cold start`() {
        onQueue { batcher.holding = true }
        add("a")
        flush()
        assertTrue(ingest.sent.isEmpty())
        onQueue { batcher.holding = false }
        flush()
        assertEquals(1, ingest.sent.size)
    }

    @Test
    fun `sends nothing while stopped`() {
        onQueue { batcher.stop() }
        add("a")
        flush()
        assertTrue(ingest.sent.isEmpty())
        onQueue { batcher.start() }
        flush()
        assertEquals(listOf(listOf("a")), ingest.eventNames())
    }

    @Test
    fun `stop sends what is queued even with a send in flight`() {
        add("a")
        ingest.deferNext = true
        onQueue { batcher.flush() }
        add("b")
        onQueue { batcher.stop() }
        ingest.deferred!!(200)
        onQueue {}
        onQueue {}
        assertEquals(listOf(listOf("a"), listOf("b")), ingest.eventNames())
    }

    @Test
    fun `splits the queue by body size, keeping order`() {
        makeBatcher(maxBodyBytes = 200)
        val names = (0 until 60).map { "e$it" }
        onQueue { names.forEach { batcher.addEvent(mapOf("name" to it)) } }
        flush()
        assertTrue(ingest.sent.size > 1)
        assertTrue(ingest.bodySizes.toString(), ingest.bodySizes.all { it <= 200 + 40 })
        assertEquals(names, ingest.eventNames().flatten())
    }

    @Test
    fun `a 413 halves the request size instead of dropping`() {
        ingest.limit = 2000
        val names = (0 until 300).map { "e$it" }
        onQueue { names.forEach { batcher.addEvent(mapOf("name" to it)) } }
        flush()
        assertTrue(ingest.sent.size > 1)
        assertEquals(names, ingest.eventNames().flatten())
    }
}

class ORAnalyticsKitTest {
    private val ingest = FakeIngest()
    private val stored = StoredValue()
    private lateinit var analytics: ORAnalytics
    private var deviceIDResets = 0

    private class StoredValue : ORAnalyticsStorage {
        @Volatile
        var value: String? = null
        override fun get() = value
        override fun set(value: String) {
            this.value = value
        }
    }

    private fun makeAnalytics() = ORAnalytics(send = ingest.send).apply {
        newDeviceID = { deviceIDResets++ }
    }

    @Before
    fun setUp() {
        analytics = makeAnalytics()
    }

    @After
    fun tearDown() {
        analytics.trackerStopped()
        analytics.read {}
        analytics.executor.shutdownNow()
    }

    @Suppress("UNCHECKED_CAST")
    private fun flushed(): Map<String, Any?> {
        val done = CountDownLatch(1)
        analytics.flush { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        return ingest.sent.lastOrNull() ?: emptyMap()
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.list(key: String) = this[key] as List<Map<String, Any?>>

    @Test
    fun `events carry super properties under their own`() {
        analytics.attachStorage(stored)
        analytics.trackerStarted(holding = false)
        analytics.events.register(mapOf("plan" to "pro", "os" to "spoofed"))
        analytics.track("purchase", mapOf("plan" to "team", "amount" to 10, "nan" to Double.NaN, "missing" to null))
        val event = flushed().list("events").single()
        assertEquals("purchase", event["name"])
        assertEquals(mapOf("plan" to "team", "amount" to 10L, "nan" to "NaN", "missing" to null), event["payload"])
        assertEquals(mapOf("plan" to "pro"), analytics.events.superProperties)
    }

    @Test
    fun `changes made before the stored properties load are kept`() {
        stored.value = """{"a":1,"b":2}"""
        analytics.events.register(mapOf("c" to 3))
        analytics.events.registerOnce(mapOf("b" to 9, "d" to 4))
        analytics.events.unregister(listOf("a"))
        analytics.attachStorage(stored)
        val expected = mapOf<String, Any?>("b" to 2L, "c" to 3, "d" to 4)
        assertEquals(expected, analytics.events.superProperties)
        assertEquals(mapOf("b" to 2L, "c" to 3L, "d" to 4L), gson.fromJson<Map<String, Any?>>(stored.value, mapType))
    }

    @Test
    fun `events tracked before the load get the saved properties`() {
        stored.value = """{"app":"demo"}"""
        analytics.track("early")
        analytics.events.register(mapOf("x" to 1))
        analytics.track("early2", mapOf("app" to "own"))
        analytics.attachStorage(stored)
        analytics.trackerStarted(holding = false)
        val events = flushed().list("events")
        assertEquals(
            listOf("early" to mapOf("app" to "demo"), "early2" to mapOf("app" to "own", "x" to 1L)),
            events.map { it["name"] to it["payload"] },
        )
    }

    @Test
    fun `profile changes need an identified user`() {
        analytics.attachStorage(stored)
        analytics.trackerStarted(holding = false)
        analytics.people.set(mapOf("name" to "nobody"))
        analytics.identify("team/alice")
        analytics.people.set(mapOf("email" to "a@example.com", "name" to "Alice"))
        analytics.people.setOnce(mapOf("first_seen" to "today"))
        analytics.people.increment("logins")
        analytics.people.increment("logins", 2)
        val actions = flushed().list("user_actions")
        assertEquals(
            listOf(
                "identity" to null,
                "set_property" to mapOf("email" to "a@example.com", "name" to "Alice"),
                "set_property_once" to mapOf("first_seen" to "today"),
                "increment_property" to mapOf("logins" to 3L),
            ),
            actions.map { it["type"] to it["payload"] },
        )
        assertTrue(actions.all { it["user_id"] == "team_alice" })
        assertEquals("team_alice", analytics.people.userId)
    }

    @Test
    fun `profile keys go out as given, event keys follow the web filters`() {
        analytics.attachStorage(stored)
        analytics.trackerStarted(holding = false)
        analytics.identify("alice")
        analytics.track("e", mapOf("platform" to "x", "timestamp" to 1, "a" to 1))
        analytics.people.set(mapOf("platform" to "partner", "timestamp" to 1))
        analytics.events.registerOnce(mapOf("timestamp" to 1, "b" to 2))
        analytics.events.unregister(listOf("timestamp"))
        val data = flushed()
        val set = data.list("user_actions").first { it["type"] == "set_property" }
        assertEquals(mapOf("platform" to "partner", "timestamp" to 1L), set["payload"])
        assertEquals(mapOf("timestamp" to 1L, "a" to 1L), data.list("events").single()["payload"])
        assertEquals(mapOf("b" to 2), analytics.events.superProperties)
    }

    @Test
    fun `identify sets the session user unless it came from the tracker`() {
        val sessionUserIDs = mutableListOf<String>()
        analytics.sendUserID = { sessionUserIDs.add(it) }
        analytics.identify("a/b")
        analytics.identifyFromTracker("c")
        analytics.read {}
        assertEquals(listOf("a_b"), sessionUserIDs)
        assertEquals("c", analytics.people.userId)
    }

    @Test
    fun `reset forgets the user and the super properties`() {
        analytics.attachStorage(stored)
        analytics.trackerStarted(holding = false)
        analytics.identify("alice")
        analytics.events.register(mapOf("plan" to "pro"))
        analytics.reset()
        assertNull(analytics.people.userId)
        assertTrue(analytics.events.superProperties.isEmpty())
        assertEquals(1, deviceIDResets)
    }

    @Test
    fun `reset cuts the queue and holds the rest for the next session`() {
        val switched = CountDownLatch(1)
        analytics.onReset = { switched.countDown() }
        analytics.shouldSwitchSession = { it }
        analytics.attachStorage(stored)
        analytics.trackerStarted(holding = false)
        analytics.identify("alice")
        analytics.track("before")
        analytics.reset()
        analytics.track("after")
        assertTrue(switched.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(listOf("before")), ingest.eventNames())

        analytics.trackerStopped()
        analytics.trackerStarted(holding = false)
        flushed()
        assertEquals(listOf(listOf("before"), listOf("after")), ingest.eventNames())
    }

    @Test
    fun `reset marks the logout before a user ID can be set`() {
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        analytics.willReset = { calls.add("willReset") }
        analytics.shouldSwitchSession = { ready ->
            calls.add("decide $ready")
            false
        }
        analytics.sendUserID = { calls.add("user $it") }
        analytics.trackerStarted(holding = false)
        analytics.reset()
        assertEquals("reset() marks the logout before it returns", "willReset", calls.first())
        analytics.identify("bob")
        analytics.read {}
        assertEquals(listOf("willReset", "decide true", "user bob"), calls.toList())
    }

    @Test
    fun `reset during a cold start does not end the session`() {
        analytics.onReset = { throw AssertionError("a cold session is not ended") }
        analytics.shouldSwitchSession = { it }
        analytics.attachStorage(stored)
        analytics.hold()
        analytics.trackerStarted(holding = true)
        analytics.track("a")
        analytics.reset()
        assertTrue(flushed().isEmpty())
        analytics.release()
        flushed()
        assertEquals(listOf(listOf("a")), ingest.eventNames())
    }
}
