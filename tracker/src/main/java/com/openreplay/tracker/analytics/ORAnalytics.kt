package com.openreplay.tracker.analytics

import android.content.Context
import com.google.gson.GsonBuilder
import com.google.gson.ToNumberPolicy
import com.google.gson.reflect.TypeToken
import com.openreplay.tracker.managers.DebugUtils
import com.openreplay.tracker.managers.NetworkManager
import com.openreplay.tracker.managers.UserDefaults
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * `/` would break the profile URL. Same as `safeUserID` in the web tracker, which applies
 * it to `setUserID()` and `identify()` alike.
 */
fun safeUserID(id: String): String = id.replace('/', '_')

/** Where super properties are kept across app launches. */
internal interface ORAnalyticsStorage {
    fun get(): String?
    fun set(value: String)
}

internal class ORAnalyticsPreferences(context: Context) : ORAnalyticsStorage {
    private val prefs = context.getSharedPreferences("OpenReplayPreferences", Context.MODE_PRIVATE)

    override fun get(): String? = prefs.getString("analyticsSuperProperties", null)

    override fun set(value: String) = prefs.edit().putString("analyticsSuperProperties", value).apply()
}

/**
 * Product analytics: custom events with super properties, and user profiles. Same API and
 * payloads as the web tracker's `tracker.analytics`.
 *
 * Sent to `/v1/sdk/i` under the current session's token. Calls made before the session
 * starts are queued until it is running. Safe to call from any thread.
 */
class ORAnalytics internal constructor(
    send: ORAnalyticsSend? = null,
    maxBodyBytes: Int = 900 * 1024,
) {
    internal val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "openreplay-analytics").apply { isDaemon = true }
        }
    internal val batcher = ORAnalyticsBatcher(
        executor,
        send ?: { body, completion -> NetworkManager.sendAnalytics(body, completion) },
        maxBodyBytes,
    )

    /** Custom events and super properties. */
    val events = ORAnalyticsEvents(this)

    /** The identified user and their profile properties. */
    val people = ORAnalyticsPeople(this)

    /** Called on the caller's thread when [reset] is called, before anything else can set a user ID. */
    internal var willReset: (() -> Unit)? = null

    /**
     * Called on [executor]: whether [reset] ends the running session. The argument is false
     * when nothing is being sent (stopped, or a cold start).
     */
    internal var shouldSwitchSession: ((Boolean) -> Boolean)? = null

    /** The tracker's part of [reset]: moving recording to a new session. Called on [executor] once the cut is sent. */
    internal var onReset: (() -> Unit)? = null

    /** How [identify] sets the session's user ID. */
    internal var sendUserID: ((String) -> Unit)? = null

    /** Starts a new device id for the sessions that follow. */
    internal var newDeviceID: () -> Unit = { UserDefaults.userUUID = UUID.randomUUID().toString() }

    /** Shortcut for [ORAnalyticsEvents.track]. */
    @JvmOverloads
    fun track(name: String, properties: Map<String, Any?>? = null, sendImmediately: Boolean = false) =
        events.track(name, properties, sendImmediately)

    /** Shortcut for [ORAnalyticsPeople.identify]. */
    fun identify(userId: String) = people.identify(userId)

    /**
     * Logout: forgets the user and the super properties, and starts a new device id.
     *
     * The backend attributes events to the session's user, so a running session is ended:
     * what was queued so far goes out with it, and the rest of the run is recorded as a new,
     * anonymous session.
     */
    fun reset() {
        willReset?.invoke()
        onQueue {
            people.resetOnQueue(hard = true)
            events.resetOnQueue()
            // Asked every time: the tracker counts the resets it is waiting on. Not recording
            // (stopped, or a cold start): there is no session of this user to end, and the
            // queue waits for the next one.
            val switching = shouldSwitchSession?.invoke(batcher.running && !batcher.holding) ?: false
            val switchSession = onReset
            if (switching && switchSession != null) {
                batcher.sendQueuedAndHold(switchSession)
            } else {
                batcher.flush()
            }
        }
    }

    internal fun onQueue(block: () -> Unit) {
        executor.execute {
            try {
                block()
            } catch (e: Exception) {
                DebugUtils.error("analytics", e)
            }
        }
    }

    internal fun <T> read(block: () -> T): T = executor.submit(Callable { block() }).get()

    // Tracker hooks

    /** Reads the stored super properties; events queued before that get them too. */
    internal fun attachStorage(storage: ORAnalyticsStorage) = onQueue { events.load(storage) }

    /** A session started; [holding] for a cold start, whose session is not kept. */
    internal fun trackerStarted(holding: Boolean) = onQueue {
        batcher.holding = holding
        batcher.start()
        batcher.flush()
    }

    /** Before a cold start asks for its session: the token it installs must not carry anything. */
    internal fun hold() = onQueue { batcher.holding = true }

    /** A cold start was promoted to a recorded session, or a logout kept the session after all. */
    internal fun release() = onQueue {
        batcher.holding = false
        batcher.flush()
    }

    internal fun trackerStopped() = onQueue { batcher.stop() }

    internal fun flush(completion: (() -> Unit)? = null) = onQueue { batcher.flush(completion) }

    /** From `OpenReplay.setUserID`, which sends the user ID message itself. */
    internal fun identifyFromTracker(userId: String) = people.identify(userId, fromTracker = true)
}

/** Custom events, and super properties added to every event. */
class ORAnalyticsEvents internal constructor(private val owner: ORAnalytics) {
    private companion object {
        const val MAX_EARLY_EVENTS = 1000
        val storedGson = GsonBuilder().setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE).create()
        val mapType = object : TypeToken<Map<String, Any?>>() {}.type
    }

    private var properties = LinkedHashMap<String, Any?>()
    private var storage: ORAnalyticsStorage? = null

    private class EarlyOp(val event: Boolean, val apply: (MutableMap<String, Any?>) -> Unit)

    /** Changes and events from before the stored properties were read, replayed on them in order. */
    private val beforeLoad = ArrayList<EarlyOp>()
    private var earlyEvents = 0

    /** Current super properties. */
    val superProperties: Map<String, Any?>
        get() = owner.read { LinkedHashMap(properties) }

    /**
     * Queues an event. [properties] are merged over the super properties; values that are
     * not JSON are sent as their `toString()`.
     *
     * [sendImmediately] sends the queue now instead of on the next 5 s tick.
     */
    @JvmOverloads
    fun track(name: String, properties: Map<String, Any?>? = null, sendImmediately: Boolean = false) {
        if (name.isBlank()) {
            DebugUtils.error("analytics: track() needs an event name")
            return
        }
        val own = cleanProperties(properties, drop = DEFAULT_KEYS)
        val timestamp = System.currentTimeMillis()
        owner.onQueue {
            val enqueue = { superProperties: Map<String, Any?> ->
                owner.batcher.addEvent(
                    mapOf("name" to name, "payload" to superProperties + own, "timestamp" to timestamp)
                )
            }
            if (storage != null) {
                enqueue(this.properties)
                if (sendImmediately) owner.batcher.flush()
                return@onQueue
            }
            // Built once the super properties saved by an earlier launch are known.
            beforeLoad.add(EarlyOp(event = true) { props -> enqueue(props) })
            if (++earlyEvents > MAX_EARLY_EVENTS) {
                beforeLoad.removeAt(beforeLoad.indexOfFirst { it.event })
                earlyEvents--
            }
        }
    }

    /** Adds super properties, overwriting existing ones. They are kept across app launches. */
    fun register(properties: Map<String, Any?>) {
        val clean = cleanProperties(properties, drop = DEFAULT_KEYS)
        if (clean.isEmpty()) return
        change { it.putAll(clean) }
    }

    /** Adds the super properties that are not set yet. */
    fun registerOnce(properties: Map<String, Any?>) {
        val clean = cleanProperties(properties, drop = DEFAULT_KEYS + RESERVED_KEYS)
        if (clean.isEmpty()) return
        change { props -> clean.forEach { (k, v) -> if (!props.containsKey(k)) props[k] = v } }
    }

    /** Removes super properties. */
    fun unregister(keys: Collection<String>) {
        val list = keys.filter { it !in RESERVED_KEYS }
        if (list.isEmpty()) return
        change { props -> list.forEach { props.remove(it) } }
    }

    /** Removes all super properties. */
    fun reset() = owner.onQueue { resetOnQueue() }

    internal fun resetOnQueue() = applyChange { it.clear() }

    private fun change(change: (MutableMap<String, Any?>) -> Unit) = owner.onQueue { applyChange(change) }

    private fun applyChange(change: (MutableMap<String, Any?>) -> Unit) {
        change(properties)
        if (storage != null) save() else beforeLoad.add(EarlyOp(event = false, apply = change))
    }

    /** On the executor. */
    internal fun load(storage: ORAnalyticsStorage) {
        if (this.storage != null) return
        val stored = LinkedHashMap<String, Any?>()
        val raw = try {
            storage.get()
        } catch (e: Exception) {
            DebugUtils.error("analytics: stored super properties", e)
            null
        }
        if (!raw.isNullOrEmpty()) {
            try {
                storedGson.fromJson<Map<String, Any?>>(raw, mapType)?.let { stored.putAll(it) }
            } catch (e: Exception) {
                DebugUtils.error("analytics: stored super properties are not a JSON object, ignored")
            }
        }
        properties = stored
        for (op in beforeLoad) op.apply(stored)
        val changed = beforeLoad.any { !it.event }
        beforeLoad.clear()
        earlyEvents = 0
        this.storage = storage
        if (changed) save()
    }

    private fun save() {
        try {
            storage?.set(analyticsGson.toJson(properties))
        } catch (e: Exception) {
            DebugUtils.error("analytics: saving super properties", e)
        }
    }
}

/**
 * The identified user and their profile.
 *
 * `email`, `name`, `first_name`, `last_name`, `phone` and `avatar` fill the matching profile
 * fields; other keys become custom user properties.
 */
class ORAnalyticsPeople internal constructor(private val owner: ORAnalytics) {
    private var currentUserId: String? = null

    /** The identified user, or null. */
    val userId: String?
        get() = owner.read { currentUserId }

    /** Binds this device and its events to [userId], and sets it as the session's user ID. Call [ORAnalytics.reset] on logout. */
    fun identify(userId: String) = identify(userId, fromTracker = false)

    internal fun identify(rawUserId: String, fromTracker: Boolean) {
        val userId = safeUserID(rawUserId)
        if (userId.isBlank()) {
            DebugUtils.error("analytics: identify() needs a user id")
            return
        }
        val timestamp = System.currentTimeMillis()
        owner.onQueue {
            currentUserId?.let { if (it != userId) resetOnQueue(hard = false) }
            currentUserId = userId
            if (!fromTracker) owner.sendUserID?.invoke(userId)
            owner.batcher.addUserAction(mapOf("type" to "identity", "user_id" to userId, "timestamp" to timestamp))
        }
    }

    /** Sets profile properties, overwriting existing ones. */
    fun set(properties: Map<String, Any?>) = action("set_property", cleanProperties(properties))

    /** Sets profile properties that are not set yet. */
    fun setOnce(properties: Map<String, Any?>) = action("set_property_once", cleanProperties(properties))

    /** Adds [by] (negative to subtract) to a numeric profile property. */
    @JvmOverloads
    fun increment(key: String, by: Number = 1) = action("increment_property", cleanProperties(mapOf(key to by)))

    // Profile keys are not filtered: the web SDK sends them all, and the backend keeps any
    // key as a custom property.

    /** Forgets the identified user. [hard] also starts a new device id, used from the next session on. */
    @JvmOverloads
    fun reset(hard: Boolean = false) = owner.onQueue { resetOnQueue(hard) }

    internal fun resetOnQueue(hard: Boolean) {
        currentUserId = null
        if (hard) owner.newDeviceID()
    }

    private fun action(type: String, payload: Map<String, Any?>) {
        val timestamp = System.currentTimeMillis()
        owner.onQueue {
            val userId = currentUserId
            if (userId == null) {
                // The backend drops profile changes that carry no user.
                DebugUtils.error("analytics: call identify() before people.$type")
                return@onQueue
            }
            if (payload.isEmpty()) return@onQueue
            owner.batcher.addUserAction(
                mapOf("type" to type, "user_id" to userId, "payload" to payload, "timestamp" to timestamp)
            )
        }
    }
}

/** Keys the web SDK fills in itself. Event and super property values for them are dropped on every platform, so they keep one meaning. */
internal val DEFAULT_KEYS = setOf(
    "os", "os_version", "browser", "browser_version", "platform",
    "screen_height", "screen_width", "initial_referrer",
    "utm_source", "utm_medium", "utm_campaign",
    "user_id", "distinct_id", "sdk_edition", "sdk_version", "timezone", "search_engine",
)

/** Never set once or removed as super properties (web `reservedProps`). */
internal val RESERVED_KEYS = setOf("properties", "token", "timestamp")

/** JSON-safe copy without empty keys and the keys in [drop]. */
internal fun cleanProperties(properties: Map<String, Any?>?, drop: Set<String> = emptySet()): Map<String, Any?> {
    if (properties == null) return emptyMap()
    val out = LinkedHashMap<String, Any?>()
    for ((key, value) in properties) {
        if (key.isNotEmpty() && key !in drop) out[key] = jsonSafe(value, 0)
    }
    return out
}

/** Deeper values (or a map that contains itself) are sent as null. */
private const val MAX_DEPTH = 32

/** A value that will encode: anything else would fail the whole batch. */
internal fun jsonSafe(value: Any?, depth: Int): Any? {
    if (depth > MAX_DEPTH) return null
    val next = depth + 1
    return when (value) {
        null, is String, is Boolean -> value
        is Double -> if (value.isFinite()) value else value.toString()
        is Float -> if (value.isFinite()) value else value.toString()
        is Int, is Long, is Short, is Byte -> value
        is Number -> value.toString().toBigDecimalOrNull() ?: value.toString()
        is Map<*, *> -> LinkedHashMap<String, Any?>().apply {
            value.forEach { (k, v) -> put(k.toString(), jsonSafe(v, next)) }
        }
        is Iterable<*> -> value.map { jsonSafe(it, next) }
        is Array<*> -> value.map { jsonSafe(it, next) }
        is IntArray -> value.toList()
        is LongArray -> value.toList()
        is DoubleArray -> value.map { jsonSafe(it, next) }
        is FloatArray -> value.map { jsonSafe(it, next) }
        is BooleanArray -> value.toList()
        // Same form as the web SDK's JSON.stringify(new Date())
        is Date -> SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(value)
        else -> value.toString()
    }
}
