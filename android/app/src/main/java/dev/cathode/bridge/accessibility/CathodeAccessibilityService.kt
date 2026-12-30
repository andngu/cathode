package dev.cathode.bridge.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Path
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.cathode.bridge.R
import dev.cathode.bridge.config.BindAddressResult
import dev.cathode.bridge.config.BindAddressValidator
import dev.cathode.bridge.config.BridgeConfig
import dev.cathode.bridge.config.BridgeConfigStore
import dev.cathode.bridge.config.NetworkInterfaceDiscoverer
import dev.cathode.bridge.media.MediaPlaybackController
import dev.cathode.bridge.launcher.LauncherCard
import dev.cathode.bridge.mirror.MirrorSessionManager
import dev.cathode.bridge.mirror.TvMirrorSessionManager
import dev.cathode.bridge.mirror.ValidatedMirrorStart
import dev.cathode.bridge.mirror.ValidatedMirrorTvStart
import dev.cathode.bridge.model.AccessibilityBridgeEvent
import dev.cathode.bridge.model.ActionResponseDto
import dev.cathode.bridge.model.AppInfoDto
import dev.cathode.bridge.model.IntentRequestDto
import dev.cathode.bridge.model.IntentResponseDto
import dev.cathode.bridge.model.MirrorStartResponseDto
import dev.cathode.bridge.model.NodeAction
import dev.cathode.bridge.model.PlaybackStateDto
import dev.cathode.bridge.model.TapResponseDto
import dev.cathode.bridge.model.TreeNodeDto
import dev.cathode.bridge.runtime.BridgeRuntime
import dev.cathode.bridge.runtime.ServerState
import dev.cathode.bridge.server.BridgeBackend
import dev.cathode.bridge.server.BridgeHttpServer
import dev.cathode.bridge.ui.SetupActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume

class CathodeAccessibilityService : AccessibilityService(), BridgeBackend {

    private lateinit var configStore: BridgeConfigStore
    private lateinit var accessibilityExecutor: ExecutorService
    private lateinit var accessibilityDispatcher: ExecutorCoroutineDispatcher
    private lateinit var screenshotExecutor: ExecutorService
    private lateinit var screenshotCapturer: ScreenshotCapturer
    private lateinit var mediaPlaybackController: MediaPlaybackController
    private lateinit var overlayController: GoodnightOverlayController
    private lateinit var serviceScope: CoroutineScope

    private val nodeRegistry = NodeRegistry()
    private val eventHub = EventHub()
    private val goodnightKeyFilter = GoodnightKeyFilter(
        publishEvent = { type ->
            if (type == EventHub.TYPE_USER_ACTIVITY && ::overlayController.isInitialized) {
                overlayController.hide(animate = false)
            }
            eventHub.publish(type = type)
        },
    )

    // During launcher animations new events can interrupt Android's default
    // descendant prefetch. Only pay for a synchronous batch around transitions.
    @Volatile
    private var prefetchUntilMs = 0L
    private val lifecycleMutex = Mutex()

    private var server: BridgeHttpServer? = null
    private var activeBoundHost: String? = null
    private var activeBoundPort: Int? = null
    private var activeTokenDigest: ByteArray? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override val events: SharedFlow<AccessibilityBridgeEvent>
        get() = eventHub.events

    override fun onServiceConnected() {
        super.onServiceConnected()
        configStore = BridgeConfigStore(applicationContext)
        accessibilityExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "cathode-a11y-worker").apply { isDaemon = true }
        }
        accessibilityDispatcher = accessibilityExecutor.asCoroutineDispatcher()
        screenshotExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "cathode-shot-worker").apply { isDaemon = true }
        }
        screenshotCapturer = ScreenshotCapturer(this, screenshotExecutor)
        overlayController = GoodnightOverlayController(this)
        mediaPlaybackController = MediaPlaybackController(applicationContext)
        mediaPlaybackController.startListening { state, pkg ->
            eventHub.publish(
                type = EventHub.TYPE_PLAYBACK_CHANGED,
                packageName = pkg,
                text = state,
            )
        }
        serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        ensureNotificationChannel()
        BridgeRuntime.setAccessibilityConnected(true)

        serviceScope.launch {
            BridgeRuntime.configChanges.collect {
                reconcileServerState()
            }
        }

        registerNetworkObserver()

        serviceScope.launch {
            reconcileServerState()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            prefetchUntilMs = SystemClock.uptimeMillis() + TRANSITION_PREFETCH_MS
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // Invalidate cached snapshot handles immediately when foreground window changes.
            nodeRegistry.invalidate()
        }
        if (event.packageName?.toString() != packageName && !event.isPassword) {
            eventHub.onAccessibilityEvent(event)
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        val device = event.device
        return goodnightKeyFilter.onKeyEvent(
            action = event.action,
            keyCode = event.keyCode,
            repeatCount = event.repeatCount,
            deviceId = event.deviceId,
            devicePresent = device != null,
            deviceVirtual = device?.isVirtual ?: true,
            deviceName = device?.name,
            source = event.source,
            flags = event.flags,
            hasSubscribers = eventHub.subscriberCount.value > 0,
        )
    }

    override fun onInterrupt() {
        nodeRegistry.invalidate()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    override suspend fun getTree(focusOnly: Boolean, afterKey: Boolean): List<TreeNodeDto> {
        if (!::accessibilityDispatcher.isInitialized) return emptyList()
        return withTimeoutOrNull(TREE_TIMEOUT_MS) {
            withContext(accessibilityDispatcher) {
                // FOCUS_INPUT asks Android for the current keyboard target. Never infer focus
                // from a queued event or a previously retained accessibility handle.
                val root = if (focusOnly) {
                    try {
                        findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    } catch (_: IllegalStateException) {
                        null
                    }
                } else {
                    obtainBestActiveRoot(afterKey)
                }
                // Keep provisioning controls and revealed tokens out of remote snapshots.
                if (root?.packageName?.toString() == packageName ||
                    (focusOnly && root != null && (!root.isFocused || !root.isVisibleToUser))
                ) {
                    AndroidAccessibilityNodeHandle.safeRecycle(root)
                    nodeRegistry.invalidate()
                    emptyList()
                } else {
                    AccessibilityTreeExtractor.extract(root, nodeRegistry, focusOnly)
                }
            }
        } ?: emptyList()
    }

    override suspend fun performAction(id: String, action: NodeAction, value: Float?): Boolean =
        performActionDetailed(id, action, value).ok

    override suspend fun performActionDetailed(id: String, action: NodeAction, value: Float?): ActionResponseDto {
        if (!::accessibilityDispatcher.isInitialized) return ActionResponseDto(ok = false)
        return withTimeoutOrNull(ACTION_TIMEOUT_MS) {
            withContext(accessibilityDispatcher) {
                val outcome = nodeRegistry.performActionDetailed(id, action, value)
                ActionResponseDto(ok = outcome.ok, focused = outcome.focused)
            }
        } ?: ActionResponseDto(ok = false)
    }

    override fun publishLauncherResume(card: LauncherCard): Boolean {
        // A SharedFlow with no collectors silently drops events. Let the receiver open the app instead.
        val macro = card.macro ?: return false
        if (eventHub.subscriberCount.value == 0) return false
        return eventHub.publish(type = EventHub.TYPE_LAUNCHER_RESUME, text = macro, media = card)
    }

    override suspend fun launchApp(target: String): Boolean {
        // Never expose the Bridge's own setup/provisioning UI to remote launch calls.
        if (target == packageName) return false
        return withContext(Dispatchers.Main) {
            try {
                val pm = applicationContext.packageManager
                val intent = pm.getLeanbackLaunchIntentForPackage(target)
                    ?: pm.getLaunchIntentForPackage(target)
                    ?: return@withContext false
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                applicationContext.startActivity(intent)
                true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to launch package $target: ${e.message}")
                false
            }
        }
    }

    override suspend fun getApps(includeAll: Boolean): List<AppInfoDto> =
        withContext(Dispatchers.IO) {
            IntentLauncher.listApps(applicationContext.packageManager, packageName, includeAll)
        }

    override suspend fun launchIntent(request: IntentRequestDto): IntentResponseDto =
        withContext(Dispatchers.Main) {
            IntentLauncher.launchIntent(applicationContext, request, packageName)
        }

    override suspend fun captureScreenshot(maxWidth: Int?): ScreenshotOutcome {
        return screenshotCapturer.capture(maxWidth)
    }

    override suspend fun getPlayback(): PlaybackStateDto {
        if (!::mediaPlaybackController.isInitialized) return PlaybackStateDto(available = false)
        return withContext(Dispatchers.IO) {
            mediaPlaybackController.getPlaybackState()
        }
    }

    override suspend fun seekTo(positionMs: Long): Boolean {
        if (!::mediaPlaybackController.isInitialized) return false
        return withContext(Dispatchers.IO) {
            mediaPlaybackController.seekTo(positionMs)
        }
    }

    override suspend fun updateOverlay(state: ValidatedOverlayState): Boolean {
        if (!::overlayController.isInitialized) return false
        return withContext(Dispatchers.Main) {
            overlayController.update(state)
        }
    }

    override suspend fun startMirror(config: ValidatedMirrorStart): MirrorStartResponseDto {
        val host = activeBoundHost
            ?: return MirrorStartResponseDto(ok = false, error = "bridge_not_bound")
        return withContext(Dispatchers.IO) {
            MirrorSessionManager.startSession(applicationContext, host, config)
        }
    }

    override suspend fun stopMirror(): Boolean {
        return withContext(Dispatchers.IO) {
            MirrorSessionManager.stopSession(notifyRemote = true)
        }
    }

    override suspend fun startTvMirror(config: ValidatedMirrorTvStart): MirrorStartResponseDto {
        val host = activeBoundHost
            ?: return MirrorStartResponseDto(ok = false, error = "bridge_not_bound")
        return withContext(Dispatchers.IO) {
            TvMirrorSessionManager.startSession(applicationContext, host, config)
        }
    }

    override suspend fun stopTvMirror(): Boolean {
        return withContext(Dispatchers.IO) {
            TvMirrorSessionManager.stopSession(notifyRemote = true)
        }
    }

    override suspend fun performTap(xNorm: Float, yNorm: Float): TapResponseDto {
        if (!::accessibilityDispatcher.isInitialized) {
            return TapResponseDto(ok = false, error = "unavailable")
        }
        val dm = resources.displayMetrics
        val nodeResult = withTimeoutOrNull(ACTION_TIMEOUT_MS) {
            withContext(accessibilityDispatcher) {
                val root = obtainBestActiveRoot(false)
                val rootPkg = root?.packageName?.toString()
                if (rootPkg == packageName || (rootPkg != null && rootPkg in PROTECTED_TAP_PACKAGES)) {
                    AndroidAccessibilityNodeHandle.safeRecycle(root)
                    return@withContext Triple(true, 0 to 0, 0f to 0f)
                }
                val rootRect = Rect()
                if (root != null) {
                    root.getBoundsInScreen(rootRect)
                }
                val screenW = rootRect.width().takeIf { it > 1 } ?: dm.widthPixels
                val screenH = rootRect.height().takeIf { it > 1 } ?: dm.heightPixels
                val maxX = (screenW - 1).coerceAtLeast(1).toFloat()
                val maxY = (screenH - 1).coerceAtLeast(1).toFloat()
                val px = (xNorm * screenW.toFloat()).coerceIn(1f, maxX)
                val py = (yNorm * screenH.toFloat()).coerceIn(1f, maxY)
                val clicked = if (root != null) tapNodeAt(root, px.toInt(), py.toInt()) else false
                if (clicked) {
                    Log.i(TAG, "performTap($xNorm,$yNorm)->(${px.toInt()},${py.toInt()}) in ${screenW}x${screenH}: node_action ok")
                    Triple(false, screenW to screenH, -(px + 1f) to -(py + 1f))
                } else {
                    Triple(false, screenW to screenH, px to py)
                }
            }
        } ?: return TapResponseDto(ok = false, error = "timeout")

        val (isProtected, screenDims, coords) = nodeResult
        if (isProtected) return TapResponseDto(ok = false, error = "protected_window")
        if (coords.first < 0f) return TapResponseDto(ok = true)

        val (screenW, screenH) = screenDims
        val (px, py) = coords
        var outcome = "timeout"
        val gestureOk = withTimeoutOrNull(TAP_TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val path = Path().apply { moveTo(px, py) }
                    val stroke = GestureDescription.StrokeDescription(path, 0L, TAP_DURATION_MS)
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    val callback = object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            outcome = "completed"
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            outcome = "cancelled"
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                    val dispatched = try {
                        dispatchGesture(gesture, callback, null)
                    } catch (e: Exception) {
                        outcome = "exception:${e.javaClass.simpleName}"
                        false
                    }
                    if (!dispatched) {
                        if (outcome == "timeout") outcome = "dispatched_false"
                        if (cont.isActive) cont.resume(false)
                    }
                }
            }
        } ?: false
        Log.i(TAG, "performTap($xNorm,$yNorm)->(${px.toInt()},${py.toInt()}) in ${screenW}x${screenH}: gesture=$outcome")
        return if (gestureOk) {
            TapResponseDto(ok = true)
        } else {
            TapResponseDto(ok = false, error = "no_target_at_point")
        }
    }

    private fun tapNodeAt(root: AccessibilityNodeInfo, px: Int, py: Int): Boolean {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var bestNode: AccessibilityNodeInfo? = null
        var bestArea = Long.MAX_VALUE
        var bestClickable = false
        val rect = Rect()
        try {
            while (stack.isNotEmpty()) {
                val node = stack.removeLast()
                var keepNode = false
                try {
                    if (node.isVisibleToUser) {
                        node.getBoundsInScreen(rect)
                        if (rect.contains(px, py)) {
                            if (node.isClickable || node.isFocusable) {
                                val area = rect.width().toLong().coerceAtLeast(1L) *
                                    rect.height().toLong().coerceAtLeast(1L)
                                if (area < bestArea || (area == bestArea && node.isClickable && !bestClickable)) {
                                    bestArea = area
                                    bestClickable = node.isClickable
                                    AndroidAccessibilityNodeHandle.safeRecycle(bestNode)
                                    bestNode = node
                                    keepNode = true
                                }
                            }
                            for (i in 0 until node.childCount) {
                                val child = node.getChild(i) ?: continue
                                stack.addLast(child)
                            }
                        }
                    }
                } finally {
                    if (!keepNode) AndroidAccessibilityNodeHandle.safeRecycle(node)
                }
            }
            val target = bestNode ?: return false
            val focusedOk = if (target.isFocusable && !target.isFocused) {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            } else {
                target.isFocused
            }
            return if (target.isClickable) {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } else {
                focusedOk
            }
        } finally {
            AndroidAccessibilityNodeHandle.safeRecycle(bestNode)
            while (stack.isNotEmpty()) {
                AndroidAccessibilityNodeHandle.safeRecycle(stack.removeLast())
            }
        }
    }

    private fun obtainBestActiveRoot(afterKey: Boolean): AccessibilityNodeInfo? {
        val activeRoot = try {
            if (Build.VERSION.SDK_INT >= 33 && (afterKey || SystemClock.uptimeMillis() < prefetchUntilMs)) {
                getRootInActiveWindow(
                    AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_DEPTH_FIRST or
                        AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE,
                )
            } else {
                rootInActiveWindow
            }
        } catch (_: Exception) {
            null
        }
        if (activeRoot != null) return activeRoot

        val windowsList = try {
            windows
        } catch (_: Exception) {
            emptyList()
        }
        val preferred = windowsList.firstOrNull {
            it.isFocused && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: windowsList.firstOrNull {
            it.isActive && it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        } ?: windowsList.firstOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        }
        return try {
            preferred?.root
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun reconcileServerState() = lifecycleMutex.withLock {
        val config = configStore.loadConfig()
        val token = configStore.loadToken()

        if (!config.enabled) {
            stopServerLocked("Bridge is disabled in setup")
            return@withLock
        }

        val validationError = config.validationError()
        if (validationError != null || token == null) {
            stopServerLocked(validationError ?: "Bearer token is not configured")
            return@withLock
        }

        val hostResult = BindAddressValidator.validateHost(config.bindHost)
        if (hostResult !is BindAddressResult.Valid) {
            stopServerLocked((hostResult as BindAddressResult.Invalid).reason)
            return@withLock
        }

        val targetHost = hostResult.normalizedHost
        val targetPort = config.port

        if (!NetworkInterfaceDiscoverer.isHostAssignedLocally(targetHost)) {
            stopServerLocked(
                reason = "Waiting for interface $targetHost",
                waitingHost = targetHost,
                waitingPort = targetPort,
            )
            return@withLock
        }

        // Restart on rotation to disconnect sockets opened with the old bearer token.
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
        val alreadyBoundSame =
            server?.isRunning() == true &&
                activeBoundHost == targetHost &&
                activeBoundPort == targetPort &&
                digest.contentEquals(activeTokenDigest)
        if (alreadyBoundSame) {
            goodnightKeyFilter.setGoodnightKeyCode(config.goodnightKeyCode)
            updateKeyEventFiltering(config.goodnightKeyCode != null)
            updateForegroundNotification(config, running = true)
            BridgeRuntime.setServerState(ServerState.Running(targetHost, targetPort))
            return@withLock
        }

        // Restart cleanly on new host/port or fresh start.
        stopServerOnlyLocked()
        try {
            startMinimalForeground(buildNotification("Listening on ${config.endpointDisplayUrl()}"))
            val newServer = BridgeHttpServer(
                host = targetHost,
                port = targetPort,
                backend = this,
                tokenProvider = { configStore.loadToken() },
                onWsClientCountChanged = { count ->
                    BridgeRuntime.setActiveWsClients(count)
                    if (count == 0 && ::overlayController.isInitialized) {
                        overlayController.hide(animate = false)
                    }
                },
                bridgePackageName = packageName,
            )
            newServer.start()
            server = newServer
            activeBoundHost = targetHost
            activeBoundPort = targetPort
            activeTokenDigest = digest
            goodnightKeyFilter.setGoodnightKeyCode(config.goodnightKeyCode)
            updateKeyEventFiltering(config.goodnightKeyCode != null)
            BridgeRuntime.setServerState(ServerState.Running(targetHost, targetPort))
            Log.i(TAG, "Bridge server started on ${config.endpointDisplayUrl()}")
        } catch (e: Exception) {
            goodnightKeyFilter.reset()
            updateKeyEventFiltering(false)
            stopServerOnlyLocked()
            stopForegroundQuietly()
            val message = "Bind failed on ${config.endpointDisplayUrl()}: ${e.message ?: "unknown"}"
            Log.e(TAG, message, e)
            BridgeRuntime.setServerState(ServerState.Error(message))
        }
    }

    private fun stopServerLocked(
        reason: String,
        waitingHost: String? = null,
        waitingPort: Int? = null,
    ) {
        MirrorSessionManager.stopSession(notifyRemote = true)
        TvMirrorSessionManager.stopSession(notifyRemote = true)
        if (::overlayController.isInitialized) {
            overlayController.hide(animate = false)
        }
        goodnightKeyFilter.reset()
        updateKeyEventFiltering(false)
        stopServerOnlyLocked()
        stopForegroundQuietly()
        if (waitingHost != null && waitingPort != null) {
            BridgeRuntime.setServerState(ServerState.WaitingForInterface(waitingHost, waitingPort))
        } else {
            BridgeRuntime.setServerState(ServerState.Stopped(reason))
        }
    }

    private fun stopServerOnlyLocked() {
        server?.stop()
        server = null
        activeBoundHost = null
        activeBoundPort = null
        activeTokenDigest = null
    }

    private fun teardown() {
        unregisterNetworkObserver()
        MirrorSessionManager.stopSession(notifyRemote = true)
        TvMirrorSessionManager.stopSession(notifyRemote = false)
        if (::overlayController.isInitialized) {
            overlayController.hide(animate = false)
        }
        if (::serviceScope.isInitialized) {
            serviceScope.cancel()
        }
        goodnightKeyFilter.reset()
        updateKeyEventFiltering(false)
        stopServerOnlyLocked()
        nodeRegistry.clear()
        eventHub.clearState()
        if (::mediaPlaybackController.isInitialized) {
            mediaPlaybackController.stopListening()
        }
        if (::accessibilityDispatcher.isInitialized) {
            accessibilityDispatcher.close()
        }
        if (::accessibilityExecutor.isInitialized && !accessibilityExecutor.isShutdown) {
            accessibilityExecutor.shutdownNow()
        }
        if (::screenshotExecutor.isInitialized && !screenshotExecutor.isShutdown) {
            screenshotExecutor.shutdownNow()
        }
        stopForegroundQuietly()
        BridgeRuntime.setAccessibilityConnected(false)
    }

    private fun registerNetworkObserver() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                triggerReconcile()
            }

            override fun onLost(network: Network) {
                triggerReconcile()
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: android.net.LinkProperties,
            ) {
                triggerReconcile()
            }

            private fun triggerReconcile() {
                if (::serviceScope.isInitialized) {
                    serviceScope.launch { reconcileServerState() }
                }
            }
        }

        try {
            val request = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register network observer", e)
        }
    }

    private fun unregisterNetworkObserver() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
            // Already unregistered.
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val openSetupIntent = Intent(this, SetupActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openSetupIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun startMinimalForeground(notification: Notification) {
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        } catch (e: Exception) {
            // Do not crash the accessibility service if OEM/OS restricts foreground transition.
            Log.w(TAG, "Could not promote accessibility service to foreground", e)
        }
    }

    private fun updateForegroundNotification(config: BridgeConfig, running: Boolean) {
        if (!running) return
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIFICATION_ID, buildNotification("Listening on ${config.endpointDisplayUrl()}"))
        } catch (_: Exception) {
            // Best-effort notification update.
        }
    }

    private fun updateKeyEventFiltering(enabled: Boolean) {
        val info = try {
            serviceInfo
        } catch (_: Exception) {
            null
        } ?: return
        val currentFlags = info.flags
        val nextFlags = if (enabled) {
            currentFlags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        } else {
            currentFlags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
        }
        if (nextFlags == currentFlags) return
        info.flags = nextFlags
        try {
            serviceInfo = info
        } catch (e: Exception) {
            Log.w(TAG, "Could not update key event filter flag: ${e.message}")
        }
    }

    private fun stopForegroundQuietly() {
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
            // Not in foreground.
        }
    }

    companion object {
        private const val TAG = "CathodeA11yService"
        private const val NOTIFICATION_CHANNEL_ID = "cathode_bridge_service"
        private const val NOTIFICATION_ID = 4201
        private const val TRANSITION_PREFETCH_MS = 350L
        private const val TREE_TIMEOUT_MS = 3_000L
        private const val ACTION_TIMEOUT_MS = 3_000L
        private const val TAP_TIMEOUT_MS = 600L
        private const val TAP_DURATION_MS = 40L
        private val PROTECTED_TAP_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "android",
        )
    }
}
