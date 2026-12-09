package com.openreplay.tracker


import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.google.gson.Gson
import com.openreplay.tracker.analytics.ORAnalytics
import com.openreplay.tracker.analytics.ORAnalyticsPreferences
import com.openreplay.tracker.analytics.safeUserID
import com.openreplay.tracker.listeners.Analytics
import com.openreplay.tracker.listeners.Crash
import com.openreplay.tracker.listeners.LifecycleManager
import com.openreplay.tracker.listeners.LogsListener
import com.openreplay.tracker.listeners.ORGestureListener
import com.openreplay.tracker.listeners.PerformanceListener
import com.openreplay.tracker.listeners.sendNetworkMessage
import com.openreplay.tracker.managers.NetworkManager
import com.openreplay.tracker.managers.ConditionsManager
import com.openreplay.tracker.managers.DebugUtils
import com.openreplay.tracker.managers.MessageCollector
import com.openreplay.tracker.managers.MessageHandler
import com.openreplay.tracker.managers.ScreenshotManager
import com.openreplay.tracker.managers.UserDefaults
import com.openreplay.tracker.models.OROptions
import com.openreplay.tracker.models.RecordingQuality
import com.openreplay.tracker.models.SessionRequest
import com.openreplay.tracker.models.script.ORMobileEvent
import com.openreplay.tracker.models.script.ORMobileMetadata
import com.openreplay.tracker.models.script.ORMobileUserID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.Date
import kotlin.math.max
import kotlin.math.min

enum class CheckState {
    UNCHECKED, CAN_START, CANT_START
}

object OpenReplay {
    var projectKey: String? = null
    var sessionStartTs: Long = 0
    var bufferingMode = false
    var options: OROptions = OROptions.defaults
    private var lifecycleManager: LifecycleManager? = null
    private var lateMessagesFile: File? = null

    var serverURL: String
        get() = NetworkManager.baseUrl
        set(value) {
            NetworkManager.baseUrl = value
        }

    private var appContext: Context? = null
    private var gestureDetector: GestureDetector? = null
    private var gestureListener: ORGestureListener? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var broadcastReceiver: BroadcastReceiver? = null
    private var connectivityManager: ConnectivityManager? = null
    
    // Reusable Gson instance to avoid creating new instances
    private val gson by lazy { Gson() }
    
    // Session state management
    @Volatile
    private var isSessionStarted = false
    // A /start request is in flight; the network callback and resume() must not send another.
    @Volatile
    private var isSessionStarting = false
    // onStarted callbacks waiting for the next successful /start. Only the first trigger
    // sends the request, and it may be resume()'s no-op, so later callers wait here
    // instead of being dropped.
    private val pendingOnStarted = mutableListOf<() -> Unit>() // guarded by sessionLock
    // start()'s own callback in pendingOnStarted. start() queues it directly because
    // resume() can finish /start before the network callback carrying it fires. A later
    // start() replaces it, matching the network callback that start() also replaces.
    private var startOnStarted: (() -> Unit)? = null // guarded by sessionLock
    private val noOpOnStarted: () -> Unit = {}
    // Bumped by stop(). A /start reply tagged with an older generation arrived after the
    // tracker was torn down (lifecycle callbacks gone) and must not start anything.
    @Volatile
    private var sessionGeneration = 0
    // Between pause() and resume(): capture stays paused, even for a session that starts meanwhile.
    private var inBackground = false // guarded by sessionLock
    private val sessionLock = Any()

    /**
     * Product analytics: events with super properties, and user profiles. Same API as the
     * web tracker's `tracker.analytics`.
     */
    val analytics: ORAnalytics = ORAnalytics().apply {
        willReset = { beginLogout() }
        shouldSwitchSession = { analyticsReady -> decideLogout(analyticsReady) }
        // Off the analytics thread: MessageCollector.stop() waits for its executor.
        onReset = { CoroutineScope(Dispatchers.IO).launch { newSessionAfterLogout() } }
        sendUserID = { sendUserIDMessage(it) }
    }

    // Logout (`analytics.reset()`): from the reset until the new session starts (or the reset
    // turns out not to end one), user IDs are held for the new session. Guarded by logoutLock,
    // which may be taken inside sessionLock but never the other way round.
    private val logoutLock = Any()
    private var pendingResets = 0 // reset() calls whose analytics side has not decided yet
    private var switchingSession = false // between a logout's session end and the new session
    private var userIDAfterLogout: String? = null
    private var sessionNumber = 0 // bumped by every session start
    private var logoutSessionNumber = 0


    fun start(context: Context, projectKey: String, options: OROptions, onStarted: () -> Unit) {
        // Use application context to avoid leaks
        val appContext = context.applicationContext
        NetworkManager.initialize(appContext)
        CoroutineScope(Dispatchers.IO).launch {
            UserDefaults.init(appContext)
        }
        this.appContext = appContext
        this.options = options
        this.projectKey = projectKey
        analytics.attachStorage(ORAnalyticsPreferences(appContext))

        // Initialize LifecycleManager immediately to capture current activity
        if (this.lifecycleManager == null) {
            this.lifecycleManager = LifecycleManager(appContext, context as? Activity)
        }

        synchronized(sessionLock) {
            startOnStarted?.let { previous -> pendingOnStarted.removeAll { it === previous } }
            startOnStarted = null
            if (!isSessionStarted) {
                pendingOnStarted.add(onStarted)
                startOnStarted = onStarted
            }
        }

        this.connectivityManager =
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // Unregister previous callback if exists
            networkCallback?.let {
                try {
                    connectivityManager?.unregisterNetworkCallback(it)
                } catch (e: Exception) {
                    // Ignore if not registered
                }
            }
            
            this.networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(
                    network: android.net.Network,
                    capabilities: NetworkCapabilities
                ) {
                    super.onCapabilitiesChanged(network, capabilities)
                    handleNetworkChange(capabilities, onStarted)
                }
            }

            val callback = this.networkCallback
            if (callback != null) {
                this.connectivityManager?.registerDefaultNetworkCallback(callback)
            }
        } else {
            // Unregister previous receiver if exists
            broadcastReceiver?.let {
                try {
                    appContext.unregisterReceiver(it)
                } catch (e: Exception) {
                    // Ignore if not registered
                }
            }
            
            // For API levels below 24, listen for connectivity changes using BroadcastReceiver
            val intentFilter = IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION)
            this.broadcastReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val activeNetworkInfo = connectivityManager?.activeNetworkInfo
                    if (activeNetworkInfo != null && activeNetworkInfo.isConnected) {
                        // Call your method to handle connectivity change
                        startSession(onStarted)
                    }
                }
            }
            appContext.registerReceiver(this.broadcastReceiver, intentFilter)
        }
        checkForLateMessages()
    }

    private fun handleNetworkChange(capabilities: NetworkCapabilities, onStarted: () -> Unit) {
        when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !options.wifiOnly -> {
                startSession(onStarted)
            }
        }
    }

    fun startSession(onStarted: () -> Unit) {
        synchronized(sessionLock) {
            if (isSessionStarted) {
                if (options.debugLogs) {
                    DebugUtils.log("Session already started, skipping duplicate start")
                }
                return
            }
            // Stopped (or never started). A network callback already running when stop()
            // unregistered it can get here once stop() releases the lock; starting now would
            // record with no LifecycleManager, so every screenshot would be skipped.
            if (lifecycleManager == null) {
                DebugUtils.log("Tracker is not started, not starting a session")
                return
            }
            
            val context = appContext
            if (context == null) {
                DebugUtils.error("App context is null, cannot start session")
                return
            }
            // The network callback passes the same lambda on every capabilities change.
            if (pendingOnStarted.none { it === onStarted }) pendingOnStarted.add(onStarted)
            if (isSessionStarting) {
                if (options.debugLogs) {
                    DebugUtils.log("Session start already in flight, waiting for it")
                }
                return
            }
            
            sessionStartTs = Date().time
            if (options.screen) {
                ScreenshotManager.setSettings(
                    settings = getCaptureSettings(
                        fps = 1,
                        quality = options.screenshotQuality
                    )
                )
                // Capture the first frame at the session start instant, before the
                // /start round trip, so the replay isn't blank until the response.
                if (!inBackground) ScreenshotManager.captureFirstFrame(context, sessionStartTs)
            }
            val activityContext = lifecycleManager?.currentActivity
            val generation = sessionGeneration
            isSessionStarting = true
            SessionRequest.create(context, activityContext, false) { sessionResponse ->
                val callbacks = synchronized(sessionLock) {
                    if (isStaleStart(generation)) return@create
                    isSessionStarting = false

                    if (sessionResponse == null) {
                        // Callbacks stay queued for the next attempt (next network change).
                        DebugUtils.error("Openreplay: no response from /start request")
                        sessionStartFinished(started = false)
                        return@create
                    }

                    MessageCollector.start(context)

                    with(options) {
                        if (screen) {
                            ScreenshotManager.setSettings(
                                settings = getCaptureSettings(
                                    fps = 1,
                                    quality = options.screenshotQuality
                                )
                            )
                            ScreenshotManager.start(context, sessionStartTs)
                        }
                        if (logs) LogsListener.start()
                        if (crashes) {
                            Crash.init(context)
                            Crash.start()
                        }
                        if (performances) PerformanceListener.getInstance(context).start()
                        if (analytics) Analytics.start()
                    }

                    isSessionStarted = true
                    analytics.trackerStarted(holding = false)
                    if (inBackground) pauseCapture()
                    startOnStarted = null
                    pendingOnStarted.toList().also { pendingOnStarted.clear() }
                }
                callbacks.forEach { it() }
                sessionStartFinished(started = true)
            }
        }
    }

    // stop() ran while the /start request for [generation] was in flight. Starting the
    // subsystems now would revive a session whose LifecycleManager is already gone, so
    // every screenshot tick would be skipped for the rest of the process.
    private fun isStaleStart(generation: Int): Boolean {
        if (generation == sessionGeneration) return false
        DebugUtils.warn("Ignoring /start response: stop() was called while it was in flight")
        return true
    }

    fun getLateMessagesFile(context: Context): File {
        return lateMessagesFile ?: File(context.cacheDir, "lateMessages.dat").also {
            lateMessagesFile = it
        }
    }

    fun coldStart(context: Context, projectKey: String, options: OROptions, onStarted: () -> Unit) {
        // Use application context to avoid leaks
        val appContext = context.applicationContext
        NetworkManager.initialize(appContext)
        this.appContext = appContext
        this.options = options
        this.projectKey = projectKey
        this.bufferingMode = true
        analytics.attachStorage(ORAnalyticsPreferences(appContext))
        analytics.hold()
        sessionStartTs = Date().time
        if (options.screen) {
            ScreenshotManager.setSettings(
                settings = getCaptureSettings(
                    fps = 1,
                    quality = options.screenshotQuality
                )
            )
            ScreenshotManager.captureFirstFrame(appContext, sessionStartTs)
        }

        // Initialize LifecycleManager immediately to capture current activity
        if (this.lifecycleManager == null) {
            this.lifecycleManager = LifecycleManager(appContext, context as? Activity)
        }

        CoroutineScope(Dispatchers.IO).launch {
            UserDefaults.init(appContext)
        }

        val context = appContext
        if (context == null) {
            DebugUtils.error("App context is null, cannot start cold start")
            return
        }
        
        val activityContext = lifecycleManager?.currentActivity
        // In flight, then started, like startSession(): otherwise the first resume()
        // (onActivityStarted) sees no session and calls startSession(), which sends a
        // second /start or starts normal ingestion while still in buffering mode.
        val generation = synchronized(sessionLock) {
            isSessionStarting = true
            sessionGeneration
        }
        SessionRequest.create(context, activityContext, false) { sessionResponse ->
            val callbacks = synchronized(sessionLock) {
                if (isStaleStart(generation)) return@create
                isSessionStarting = false
                if (sessionResponse == null) {
                    DebugUtils.error("Openreplay: no response from /start request")
                    sessionStartFinished(started = false)
                    return@create
                }
                ConditionsManager.getConditions()
                MessageCollector.cycleBuffer()

                with(this.options) {
                    if (screen) {
                        ScreenshotManager.setSettings(
                            settings = getCaptureSettings(
                                fps = 1,
                                quality = OpenReplay.options.screenshotQuality
                            )
                        )
                        ScreenshotManager.start(context, sessionStartTs)
                    }
                    if (logs) LogsListener.start()
                    if (crashes) {
                        Crash.init(context)
                        Crash.start()
                    }
                    if (performances) PerformanceListener.getInstance(context).start()
                    if (analytics) Analytics.start()
                }

                isSessionStarted = true
                // triggerRecording() may already have run and cleared bufferingMode
                analytics.trackerStarted(holding = bufferingMode)
                pendingOnStarted.toList().also { pendingOnStarted.clear() }
            }
            onStarted()
            callbacks.forEach { it() }
            sessionStartFinished(started = true)
        }
    }

    fun triggerRecording(condition: String?) {
        this.bufferingMode = false
        if (options.debugLogs) {
            DebugUtils.log("Triggering recording with condition: $condition")
        }
        
        val context = appContext
        if (context == null) {
            DebugUtils.error("App context is null, cannot trigger recording")
            return
        }
        
        val activityContext = lifecycleManager?.currentActivity
        val generation = sessionGeneration
        SessionRequest.create(context = context, activityContext = activityContext, doNotRecord = false) { sessionResponse ->
            // No sessionLock here: this can run synchronously on a MessageCollector
            // executor thread, which stop() waits on while holding the lock.
            if (isStaleStart(generation)) return@create
            if (sessionResponse != null) {
                MessageCollector.syncBuffers()
                MessageCollector.start(context)
                analytics.release()
            } else {
                DebugUtils.error("Openreplay: no response from /start request")
            }
        }
    }

    private fun checkForLateMessages() {
        val context = appContext ?: run {
            DebugUtils.log("appContext is null. Cannot check for late messages.")
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            val lateMessagesFile = File(context.filesDir, "lateMessages.dat")
            if (lateMessagesFile.exists()) {
                try {
                    val crashData = lateMessagesFile.readBytes()
                    NetworkManager.sendLateMessage(crashData) { success ->
                        if (success) {
                            CoroutineScope(Dispatchers.IO).launch {
                                lateMessagesFile.delete()
                            }
                        }
                    }
                } catch (e: Exception) {
                    DebugUtils.log("Error processing late messages: ${e.message}")
                }
            }
        }
    }

    /**
     * Pause the tracker when app goes to background.
     * This pauses analytics collection but maintains the session.
     */
    fun pause() {
        synchronized(sessionLock) {
            inBackground = true
            if (!isSessionStarted) {
                if (options.debugLogs) {
                    DebugUtils.log("Cannot pause - session not started")
                }
                return
            }
            
            if (options.debugLogs) {
                DebugUtils.log("Pausing OpenReplay tracker")
            }
            pauseCapture()
        }
    }

    /** Under sessionLock. Pauses capture without destroying it; the session stays active. */
    private fun pauseCapture() {
        ScreenshotManager.stop(clearSanitized = false)
        Analytics.stop()
        LogsListener.stop()
        appContext?.let {
            PerformanceListener.getInstance(it).stop()
        }
        MessageCollector.pause()
        analytics.flush()
    }
    
    /**
     * Resume the tracker when app returns to foreground.
     * This resumes analytics collection.
     */
    fun resume() {
        synchronized(sessionLock) {
            inBackground = false
            if (!isSessionStarted) {
                // If session was never started, start it now
                if (options.debugLogs) {
                    DebugUtils.log("Session not started, starting new session")
                }
                startSession(onStarted = noOpOnStarted)
                return
            }
            
            if (options.debugLogs) {
                DebugUtils.log("Resuming OpenReplay tracker")
            }
            
            val context = appContext
            if (context == null) {
                DebugUtils.error("App context is null, cannot resume")
                return
            }
            
            // Drop any image-upload throttle built up while the app was backgrounded:
            // those failures were the transport going away, not the server pushing back,
            // and keeping the delay stalls screenshot uploads for minutes after resume.
            NetworkManager.resetImageBackoff()

            // Resume message collector
            MessageCollector.resume()
            
            // Restart components
            with(options) {
                if (screen) {
                    ScreenshotManager.setSettings(
                        settings = getCaptureSettings(
                            fps = 1,
                            quality = screenshotQuality
                        )
                    )
                    ScreenshotManager.start(context, sessionStartTs)
                }
                if (logs) LogsListener.start()
                if (performances) {
                    PerformanceListener.getInstance(context).start()
                }
                if (analytics) Analytics.start()
            }
        }
    }

    fun stop(closeSession: Boolean = true) {
        synchronized(sessionLock) {
            analytics.trackerStopped()
            ScreenshotManager.stop()
            Analytics.stop()
            LogsListener.stop()
            appContext?.let {
                PerformanceListener.getInstance(it).stop()
            }
            Crash.stop()
            MessageCollector.stop()
            ConditionsManager.cleanup()
            
            // Clean up gesture listener
            gestureListener?.cleanup()
            gestureListener = null
            
            // Unregister network callbacks to prevent memory leaks
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                networkCallback?.let {
                    try {
                        connectivityManager?.unregisterNetworkCallback(it)
                    } catch (e: IllegalArgumentException) {
                        // Already unregistered
                        if (options.debugLogs) {
                            DebugUtils.log("Network callback already unregistered")
                        }
                    }
                }
                networkCallback = null
            } else {
                broadcastReceiver?.let {
                    try {
                        appContext?.unregisterReceiver(it)
                    } catch (e: IllegalArgumentException) {
                        // Receiver was already unregistered
                        if (options.debugLogs) {
                            DebugUtils.log("Broadcast receiver already unregistered")
                        }
                    }
                }
                broadcastReceiver = null
            }
            
            // Unregister lifecycle callbacks
            lifecycleManager?.unregister()
            lifecycleManager = null
            
            // Clear gesture detector references
            gestureDetector = null
            
            if (closeSession) {
                SessionRequest.clear()
            }
            
            connectivityManager = null
            
            // Reset session state; invalidate any /start still in flight
            isSessionStarted = false
            isSessionStarting = false
            pendingOnStarted.clear()
            startOnStarted = null
            sessionGeneration++
            // The next start()'s LifecycleManager may never call resume() for an activity
            // that has already started.
            inBackground = false
        }
    }

    /**
     * Sets the session's user ID and identifies the analytics user.
     *
     * `/` is replaced with `_`, as in the web tracker, so the session and the analytics
     * profile get the same id.
     */
    fun setUserID(userID: String) {
        val id = safeUserID(userID)
        sendUserIDMessage(id)
        analytics.identifyFromTracker(id)
    }

    private fun sendUserIDMessage(userID: String) {
        synchronized(logoutLock) {
            if (pendingResets > 0 || switchingSession) {
                userIDAfterLogout = userID
                return
            }
        }
        MessageCollector.sendMessage(ORMobileUserID(id = userID))
    }

    // `analytics.reset()` is a logout, and the backend attributes events to the session's
    // user. What was queued so far goes out with this session; the rest of the run is
    // recorded as a new, anonymous one.

    /** Synchronous with reset(), so a user ID set right after it waits. */
    private fun beginLogout() {
        synchronized(logoutLock) {
            if (pendingResets == 0 && !switchingSession) logoutSessionNumber = sessionNumber
            pendingResets++
        }
    }

    /**
     * On the analytics thread, before the cut is sent. [analyticsReady] is false when
     * analytics is not sending (stopped, or a cold start).
     */
    private fun decideLogout(analyticsReady: Boolean): Boolean {
        val running = synchronized(sessionLock) { isSessionStarted }
        val switching: Boolean
        val userID = synchronized(logoutLock) {
            pendingResets--
            switching = analyticsReady && running && !bufferingMode && appContext != null &&
                !switchingSession && logoutSessionNumber == sessionNumber
            if (switching) switchingSession = true
            takeUserIDAfterLogout()
        }
        userID?.let { MessageCollector.sendMessage(ORMobileUserID(id = it)) }
        return switching
    }

    /**
     * Once the cut has been sent. Ends the session and starts a new one, keeping what
     * outlives a session: lifecycle and network callbacks, gesture detectors, masked views
     * and listeners (their start() is idempotent).
     */
    private fun newSessionAfterLogout() {
        val context = appContext
        val running = synchronized(sessionLock) { isSessionStarted }
        val sameSession: Boolean
        val userID = synchronized(logoutLock) {
            // The app stopped or restarted the tracker meanwhile: this user's session is over.
            sameSession = running && context != null && logoutSessionNumber == sessionNumber
            if (!sameSession) switchingSession = false
            takeUserIDAfterLogout()
        }
        if (!sameSession) {
            analytics.release()
            userID?.let { MessageCollector.sendMessage(ORMobileUserID(id = it)) }
            return
        }
        val startNow = synchronized(sessionLock) {
            ScreenshotManager.stop(clearSanitized = false)
            MessageCollector.stop()
            SessionRequest.clear()
            isSessionStarted = false
            isSessionStarting = false
            sessionGeneration++
            analytics.trackerStopped()
            // In the background, resume() starts the new session.
            !inBackground
        }
        if (startNow) startSession(noOpOnStarted)
    }

    private fun sessionStartFinished(started: Boolean) {
        val userID = synchronized(logoutLock) {
            if (started) sessionNumber++
            switchingSession = false
            takeUserIDAfterLogout()
        }
        userID?.let { MessageCollector.sendMessage(ORMobileUserID(id = it)) }
    }

    /** Under logoutLock: the held user ID, once no logout is in progress. */
    private fun takeUserIDAfterLogout(): String? {
        if (pendingResets > 0 || switchingSession) return null
        return userIDAfterLogout.also { userIDAfterLogout = null }
    }

    fun setMetadata(key: String, value: String) {
        val message = ORMobileMetadata(key = key, value = value)
        MessageCollector.sendMessage(message)
    }

    fun userAnonymousID(id: String) {
        val message = ORMobileUserID(id = id)
        MessageCollector.sendMessage(message)
    }

    fun addIgnoredView(view: View) {
        ScreenshotManager.addSanitizedElement(view)
    }

    fun sanitizeView(view: View) {
        ScreenshotManager.addSanitizedElement(view)
    }

    fun event(name: String, `object`: Any?) {
        val jsonPayload = `object`?.let { gson.toJson(it) } ?: ""
        eventStr(name, jsonPayload)
    }

    fun networkRequest(
        url: String,
        method: String,
        requestJSON: String,
        responseJSON: String,
        status: Int,
        duration: ULong
    ) {
        sendNetworkMessage(url, method, requestJSON, responseJSON, status, duration)
    }

    fun sendMessage(type: String, msg: Any) {
        MessageHandler.sendMessage(type, msg)
    }

    fun eventStr(name: String, jsonPayload: String) {
        val message = ORMobileEvent(name, payload = jsonPayload)
        MessageCollector.sendMessage(message)
    }

    /**
     * Setup gesture detector for a specific activity.
     * This method should be called from LifecycleManager when an activity is resumed.
     * Using WeakReference pattern through LifecycleManager prevents memory leaks.
     * 
     * The gesture detector is triggered via the activity's dispatchTouchEvent() method,
     * ensuring ALL touch events are captured without interference with normal touch handling.
     */
    fun setupGestureDetectorForActivity(activity: Activity) {
        val rootView = activity.window.decorView.rootView
        val listener = ORGestureListener(rootView)
        this.gestureListener = listener
        this.gestureDetector = GestureDetector(activity, listener)
        
        if (options.debugLogs) {
            DebugUtils.log("Gesture detector setup for activity: ${activity.localClassName}")
        }
    }

    /**
     * Process touch events through the gesture detector.
     * This should be called from the activity's dispatchTouchEvent() method.
     * 
     * @param event The MotionEvent to process
     * @return true if the gesture detector processed the event, false otherwise
     */
    fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = this.gestureDetector?.onTouchEvent(event) ?: false
        
        // Optional debug logging for touch events
        if (options.debugLogs && event.action == MotionEvent.ACTION_DOWN) {
            DebugUtils.log("Touch event captured at (${event.x}, ${event.y})")
        }
        
        return handled
    }

    fun getSessionID(): String {
        return SessionRequest.getSessionId() ?: ""
    }

    /**
     * Get the current active activity.
     * Returns null if no activity is currently active.
     */
    fun getCurrentActivity(): Activity? {
        return lifecycleManager?.currentActivity
    }

    /**
     * Check if gesture tracking is properly initialized.
     * Useful for debugging gesture tracking issues.
     */
    fun isGestureTrackingEnabled(): Boolean {
        val isEnabled = gestureDetector != null && options.analytics
        if (options.debugLogs) {
            DebugUtils.log("Gesture tracking enabled: $isEnabled (detector: ${gestureDetector != null}, analytics: ${options.analytics})")
        }
        return isEnabled
    }
}

fun getCaptureSettings(fps: Int, quality: RecordingQuality): Triple<Int, Int, Int> {
    val limitedFPS = min(max(fps, 1), 99)
    val captureRate = 1000 / limitedFPS // Milliseconds per frame

    // JPEG quality, aligned with the iOS tracker (0.4 / 0.5 / 0.6).
    val imgCompression = when (quality) {
        RecordingQuality.Low -> 40
        RecordingQuality.Standard -> 50
        RecordingQuality.High -> 60
    }
    val imgResolution = when (quality) {
        RecordingQuality.Low -> 480
        RecordingQuality.Standard -> 720
        RecordingQuality.High -> 1080
    }

    return Triple(captureRate, imgCompression, imgResolution)
}

class SanitizableViewGroup(context: Context) : ViewGroup(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var maxHeight = 0
        var maxWidth = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            measureChild(child, widthMeasureSpec, heightMeasureSpec)
            maxWidth = maxOf(maxWidth, child.measuredWidth)
            maxHeight = maxOf(maxHeight, child.measuredHeight)
        }

        val width = resolveSize(maxWidth, widthMeasureSpec)
        val height = resolveSize(maxHeight, heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.layout(0, 0, child.measuredWidth, child.measuredHeight)
        }
    }
}


@Composable
fun Sanitized(
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    AndroidView(
        factory = {
            SanitizableViewGroup(context).apply {
                val frameLayout = FrameLayout(context)
                addView(frameLayout)

                frameLayout.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .wrapContentHeight(),
        update = { viewGroup ->
            // Update the content inside the frame layout
            val frameLayout = viewGroup.getChildAt(0) as FrameLayout
            frameLayout.removeAllViews()

            ComposeView(context).apply {
                setContent {
                    content()
                }
                frameLayout.addView(this)
            }
        }
    )
}
