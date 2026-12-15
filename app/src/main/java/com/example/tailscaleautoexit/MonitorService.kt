package com.example.tailscaleautoexit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.InputStream

class MonitorService : Service() {

    private lateinit var prefs: Prefs
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var deviceActions: DeviceActions
    private val mainHandler = Handler(Looper.getMainLooper())

    private var isCharging = false
    private var batteryLevelPercent = 0
    private var isWifiConnected = false
    private var isCellularConnected = false
    private val activeWifiNetworks = HashSet<Network>()
    private val activeCellularNetworks = HashSet<Network>()
    private var lastExitNodeActive: Boolean? = null
    private var chargeAlertFired = false
    private var lastNotificationText: String? = null

    private var graceDeadlineElapsedMs: Long? = null
    private var pendingGraceRunnable: Runnable? = null
    private var pendingEnableExitNodeRunnable: Runnable? = null
    private var pendingExitNodeAfterVpn: String? = null
    private var activeExitNodeName: String? = null

    private var webServer: TailscaleWebServer? = null
    private val cachedPanelHtml: String by lazy {
        assets.open("panel.html").bufferedReader().use { it.readText() }
    }

    private val panelBackend = object : PanelBackend {
        override fun getPin(): String = prefs.webPanelPin

        override fun getPanelHtml(): String = cachedPanelHtml

        override fun getStatusJson(): JSONObject = buildStatusJson()

        override fun handleExitNode(body: JSONObject): Pair<Int, JSONObject> {
            return processExitNodeCommand(body)
        }

        override fun handleChargeAlert(body: JSONObject): Pair<Int, JSONObject> {
            return processChargeAlertCommand(body)
        }

        override fun handleRing(body: JSONObject): Pair<Int, JSONObject> {
            val action = body.optString("action", "start").lowercase()
            return when (action) {
                "start" -> {
                    val duration = body.optInt("durationSeconds", 15)
                    val res = deviceActions.startRinging(duration) {
                        synchronized(this@MonitorService) { updateNotification() }
                    }
                    actionResultToResponse(res)
                }
                "stop" -> {
                    val res = deviceActions.stopRinging()
                    actionResultToResponse(res)
                }
                else -> 400 to JSONObject().put("ok", false).put("error", "Unknown ring action '$action'")
            }
        }

        override fun handleClipboard(body: JSONObject): Pair<Int, JSONObject> {
            if (!body.has("text")) {
                return 400 to JSONObject().put("ok", false).put("error", "Missing 'text' field")
            }
            val text = body.optString("text", "")
            return actionResultToResponse(deviceActions.setClipboard(text))
        }

        override fun handleFileDrop(
            filename: String?,
            contentType: String?,
            stream: InputStream,
            contentLength: Long
        ): Pair<Int, JSONObject> {
            val res = deviceActions.saveFileToDownloads(filename, contentType, stream, contentLength)
            return actionResultToResponse(res)
        }

        override fun handleNotify(body: JSONObject): Pair<Int, JSONObject> {
            val title = body.optString("title", "")
            val message = body.optString("message", "")
            val url = if (body.has("url") && !body.isNull("url")) body.optString("url", "") else null
            return actionResultToResponse(deviceActions.postPushNotification(title, message, url))
        }

        override fun handleVolume(body: JSONObject): Pair<Int, JSONObject> {
            val stream = body.optString("stream", "")
            val value = if (body.has("value") && !body.isNull("value")) body.optInt("value") else null
            val delta = if (body.has("delta") && !body.isNull("delta")) body.optInt("delta") else null
            val mute = if (body.has("mute") && !body.isNull("mute")) body.optBoolean("mute") else null
            return actionResultToResponse(deviceActions.adjustVolume(stream, value, delta, mute))
        }

        override fun handleMedia(body: JSONObject): Pair<Int, JSONObject> {
            val command = body.optString("command", "")
            return actionResultToResponse(deviceActions.dispatchMediaCommand(command))
        }

        override fun handleRinger(body: JSONObject): Pair<Int, JSONObject> {
            val mode = body.optString("mode", "")
            return actionResultToResponse(deviceActions.setRingerMode(mode))
        }

        override fun handleTermuxSsh(body: JSONObject): Pair<Int, JSONObject> {
            val action = body.optString("action", "start").lowercase()
            val result = when (action) {
                "start" -> TermuxController.startSshd(this@MonitorService)
                "stop" -> TermuxController.stopSshd(this@MonitorService)
                else -> return 400 to JSONObject()
                    .put("ok", false)
                    .put("error", "Invalid Termux SSH action '$action'")
            }
            val json = JSONObject()
                .put("ok", result.ok)
                .put("message", result.message)
            if (!result.ok) {
                json.put("error", result.message)
            }
            return result.statusCode to json
        }
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            synchronized(this@MonitorService) {
                when (intent.action) {
                    Intent.ACTION_POWER_CONNECTED -> {
                        isCharging = true
                        evaluateAutoExit()
                        updateNotification()
                    }
                    Intent.ACTION_POWER_DISCONNECTED -> {
                        isCharging = false
                        chargeAlertFired = false
                        evaluateAutoExit()
                        updateNotification()
                    }
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val telemetry = deviceActions.readBatteryTelemetry(intent)
                        val chargingChanged = isCharging != telemetry.isCharging
                        val levelChanged = batteryLevelPercent != telemetry.levelPercent
                        isCharging = telemetry.isCharging
                        batteryLevelPercent = telemetry.levelPercent
                        evaluateChargeAlert(telemetry)
                        if (chargingChanged || levelChanged) {
                            evaluateAutoExit()
                            updateNotification()
                        }
                    }
                }
            }
        }
    }

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(this@MonitorService) {
                activeWifiNetworks.add(network)
                isWifiConnected = true
                evaluateAutoExit()
                updateNotification()
            }
        }

        override fun onLost(network: Network) {
            synchronized(this@MonitorService) {
                activeWifiNetworks.remove(network)
                isWifiConnected = activeWifiNetworks.isNotEmpty() || checkCurrentWifi()
                evaluateAutoExit()
                updateNotification()
            }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            synchronized(this@MonitorService) {
                if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    activeWifiNetworks.add(network)
                }
                isWifiConnected = activeWifiNetworks.isNotEmpty() || checkCurrentWifi()
                evaluateAutoExit()
                updateNotification()
            }
        }
    }

    private val cellularCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(this@MonitorService) {
                activeCellularNetworks.add(network)
                isCellularConnected = true
                evaluateAutoExit()
                updateNotification()
            }
        }

        override fun onLost(network: Network) {
            synchronized(this@MonitorService) {
                activeCellularNetworks.remove(network)
                isCellularConnected = activeCellularNetworks.isNotEmpty() || checkCurrentCellular()
                evaluateAutoExit()
                updateNotification()
            }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            synchronized(this@MonitorService) {
                if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    !networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    activeCellularNetworks.add(network)
                }
                isCellularConnected = activeCellularNetworks.isNotEmpty() || checkCurrentCellular()
                evaluateAutoExit()
                updateNotification()
            }
        }
    }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onVpnChanged()
        override fun onLost(network: Network) = onVpnChanged()
        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) = onVpnChanged()
        override fun onLinkPropertiesChanged(
            network: Network,
            linkProperties: LinkProperties
        ) = onVpnChanged()

        private fun onVpnChanged() {
            synchronized(this@MonitorService) {
                reconcileWebServer()
                val pendingNode = pendingExitNodeAfterVpn
                if (pendingNode != null && TailscaleNetworkUtils.findTailscaleIpv4(connectivityManager) != null) {
                    pendingExitNodeAfterVpn = null
                    cancelPendingEnableExitNode()
                    TailscaleController.setExitNode(this@MonitorService, pendingNode)
                }
                evaluateAutoExit()
                updateNotification()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        notificationManager = getSystemService(NotificationManager::class.java)
        deviceActions = DeviceActions(this)

        createNotificationChannel()
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification("Starting monitor..."),
            fgType
        )
        isServiceRunning = true

        synchronized(this) {
            val telemetry = deviceActions.readBatteryTelemetry()
            isCharging = telemetry.isCharging
            batteryLevelPercent = telemetry.levelPercent
            isWifiConnected = checkCurrentWifi()
            isCellularConnected = checkCurrentCellular()
            evaluateChargeAlert(telemetry)
        }

        val powerFilter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        }
        ContextCompat.registerReceiver(
            this,
            powerReceiver,
            powerFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val wifiRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        connectivityManager.registerNetworkCallback(wifiRequest, wifiCallback)

        val cellularRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()
        connectivityManager.registerNetworkCallback(cellularRequest, cellularCallback)

        val vpnRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        connectivityManager.registerNetworkCallback(vpnRequest, vpnCallback)

        synchronized(this) {
            reconcileWebServer()
            evaluateAutoExit()
            updateNotification()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_RING -> {
                deviceActions.stopRinging()
            }
        }

        synchronized(this) {
            if (!prefs.shouldRunService) {
                stopSelf()
                return START_NOT_STICKY
            }
            reconcileWebServer()
            evaluateChargeAlert(deviceActions.readBatteryTelemetry())
            evaluateAutoExit()
            updateNotification()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isServiceRunning = false
        currentPanelUrl = null
        lastServerError = null

        cancelPendingEnableExitNode()
        cancelPendingGraceTimer()

        try {
            unregisterReceiver(powerReceiver)
        } catch (_: IllegalArgumentException) {
        }
        try {
            connectivityManager.unregisterNetworkCallback(wifiCallback)
        } catch (_: IllegalArgumentException) {
        }
        try {
            connectivityManager.unregisterNetworkCallback(cellularCallback)
        } catch (_: IllegalArgumentException) {
        }
        try {
            connectivityManager.unregisterNetworkCallback(vpnCallback)
        } catch (_: IllegalArgumentException) {
        }

        synchronized(this) {
            webServer?.stop()
            webServer = null
        }
        deviceActions.release()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun checkCurrentWifi(): Boolean {
        return try {
            val active = connectivityManager.activeNetwork
            val activeCaps = active?.let { connectivityManager.getNetworkCapabilities(it) }
            if (activeCaps != null && activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return true
            }
            @Suppress("DEPRECATION")
            for (network in connectivityManager.allNetworks) {
                val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun checkCurrentCellular(): Boolean {
        return try {
            val active = connectivityManager.activeNetwork
            val activeCaps = active?.let { connectivityManager.getNetworkCapabilities(it) }
            if (activeCaps != null && activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                return true
            }
            @Suppress("DEPRECATION")
            for (network in connectivityManager.allNetworks) {
                val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) {
                    return true
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun isTriggerConditionMet(): Boolean {
        val networkOk = when {
            prefs.triggerOnWifi && prefs.triggerOnCellular -> isWifiConnected || isCellularConnected
            prefs.triggerOnWifi -> isWifiConnected
            prefs.triggerOnCellular -> isCellularConnected
            else -> true
        }
        val chargingOk = !prefs.requireCharging || isCharging
        val batteryOk = batteryLevelPercent >= prefs.minBatteryPercent
        return networkOk && chargingOk && batteryOk
    }

    private fun evaluateChargeAlert(telemetry: DeviceActions.BatteryTelemetry) {
        val target = prefs.chargeAlertPercent
        if (!prefs.chargeAlertEnabled || !telemetry.isCharging || telemetry.levelPercent < target - 2) {
            chargeAlertFired = false
            return
        }
        if (telemetry.levelPercent >= target && !chargeAlertFired) {
            chargeAlertFired = true
            deviceActions.postChargeTargetAlert(telemetry.levelPercent, target)
        }
    }

    private fun resolveTargetExitNode(): String {
        val cellularNode = prefs.cellularExitNodeName.trim()
        val defaultNode = prefs.exitNodeName.trim()
        return if (!isWifiConnected && isCellularConnected && cellularNode.isNotEmpty()) {
            cellularNode
        } else {
            defaultNode
        }
    }

    private fun evaluateAutoExit() {
        if (!prefs.isEnabled) {
            cancelPendingEnableExitNode()
            cancelPendingGraceTimer()
            lastExitNodeActive = null
            activeExitNodeName = null
            return
        }

        val shouldEnable = isTriggerConditionMet()
        if (shouldEnable) {
            cancelPendingGraceTimer()
            if (prefs.runAsExitNodeMode) {
                if (lastExitNodeActive != true) {
                    lastExitNodeActive = true
                    activeExitNodeName = "this-device"
                    enableExitNodeNow()
                }
            } else {
                val desiredNode = resolveTargetExitNode()
                if (lastExitNodeActive != true || (desiredNode.isNotEmpty() && desiredNode != activeExitNodeName)) {
                    lastExitNodeActive = true
                    activeExitNodeName = desiredNode
                    enableExitNodeNow(desiredNode)
                }
            }
        } else {
            cancelPendingEnableExitNode()
            if (lastExitNodeActive == null) {
                // Avoid sending a clear broadcast on cold boot before Tailscale is initialized (#20884)
                lastExitNodeActive = false
            } else if (lastExitNodeActive == true) {
                val graceMinutes = prefs.exitNodeGraceMinutes
                if (graceMinutes > 0) {
                    if (pendingGraceRunnable == null) {
                        val delayMs = graceMinutes * 60_000L
                        graceDeadlineElapsedMs = SystemClock.elapsedRealtime() + delayMs
                        val runnable = Runnable {
                            synchronized(this@MonitorService) {
                                pendingGraceRunnable = null
                                graceDeadlineElapsedMs = null
                                if (prefs.isEnabled && !isTriggerConditionMet()) {
                                    lastExitNodeActive = false
                                    disableExitNodeNow()
                                }
                                updateNotification()
                            }
                        }
                        pendingGraceRunnable = runnable
                        mainHandler.postDelayed(runnable, delayMs)
                    }
                } else {
                    lastExitNodeActive = false
                    disableExitNodeNow()
                }
            }
        }
    }

    private fun enableExitNodeNow(overrideNode: String? = null) {
        cancelPendingEnableExitNode()
        if (prefs.runAsExitNodeMode) {
            TailscaleController.connectVpn(this)
            return
        }

        val exitNode = (overrideNode ?: resolveTargetExitNode()).trim()
        val vpnUp = TailscaleNetworkUtils.findTailscaleIpv4(connectivityManager) != null

        if (prefs.connectVpnOnTrigger && !vpnUp) {
            TailscaleController.connectVpn(this)
            if (exitNode.isNotEmpty()) {
                pendingExitNodeAfterVpn = exitNode
                val runnable = Runnable {
                    synchronized(this@MonitorService) {
                        pendingEnableExitNodeRunnable = null
                        val node = pendingExitNodeAfterVpn
                        pendingExitNodeAfterVpn = null
                        if (node != null) {
                            TailscaleController.setExitNode(this@MonitorService, node)
                        }
                    }
                }
                pendingEnableExitNodeRunnable = runnable
                mainHandler.postDelayed(runnable, 1500L)
            }
        } else {
            if (prefs.connectVpnOnTrigger) {
                TailscaleController.connectVpn(this)
            }
            if (exitNode.isNotEmpty()) {
                TailscaleController.setExitNode(this, exitNode)
            }
        }
    }

    private fun disableExitNodeNow() {
        cancelPendingEnableExitNode()
        activeExitNodeName = null
        if (prefs.runAsExitNodeMode) {
            TailscaleController.disconnectVpn(this)
            return
        }
        val vpnUp = TailscaleNetworkUtils.findTailscaleIpv4(connectivityManager) != null
        if (vpnUp) {
            TailscaleController.setExitNode(this, "")
        }
        if (prefs.disconnectVpnOnExit) {
            TailscaleController.disconnectVpn(this)
        }
    }

    private fun cancelPendingGraceTimer() {
        pendingGraceRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingGraceRunnable = null
        graceDeadlineElapsedMs = null
    }

    private fun cancelPendingEnableExitNode() {
        pendingEnableExitNodeRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingEnableExitNodeRunnable = null
        pendingExitNodeAfterVpn = null
    }

    private fun reconcileWebServer() {
        if (!prefs.webPanelEnabled) {
            webServer?.stop()
            webServer = null
            currentPanelUrl = null
            lastServerError = null
            return
        }

        val tsIp = TailscaleNetworkUtils.findTailscaleIpv4(connectivityManager)
        if (tsIp == null) {
            webServer?.stop()
            webServer = null
            currentPanelUrl = null
            lastServerError = "Waiting for Tailscale VPN (100.64.0.0/10)"
            return
        }

        val desiredPort = prefs.webPanelPort
        val current = webServer
        if (current != null &&
            current.isRunning &&
            current.bindIp == tsIp &&
            current.listeningPort == desiredPort
        ) {
            currentPanelUrl = "http://$tsIp:$desiredPort"
            lastServerError = null
            return
        }

        current?.stop()
        webServer = null
        try {
            val server = TailscaleWebServer(tsIp, desiredPort, panelBackend)
            server.start()
            webServer = server
            currentPanelUrl = "http://$tsIp:${server.listeningPort}"
            lastServerError = null
        } catch (t: Throwable) {
            webServer = null
            currentPanelUrl = null
            lastServerError = t.message ?: t.javaClass.simpleName
        }
    }

    private fun buildStatusJson(): JSONObject {
        val telemetry: DeviceActions.BatteryTelemetry
        val tsIp: String?
        val wifi: Boolean
        val cellular: Boolean
        val exitActive: Boolean
        val graceRemainingSec: Long

        synchronized(this) {
            telemetry = deviceActions.readBatteryTelemetry()
            tsIp = TailscaleNetworkUtils.findTailscaleIpv4(connectivityManager)
            wifi = isWifiConnected
            cellular = isCellularConnected
            exitActive = lastExitNodeActive == true
            val deadline = graceDeadlineElapsedMs
            graceRemainingSec = if (deadline != null) {
                ((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 999L) / 1000L
            } else {
                0L
            }
        }

        return JSONObject()
            .put("ok", true)
            .put("pinProtected", prefs.webPanelPin.isNotBlank())
            .put("tailscaleIp", tsIp ?: JSONObject.NULL)
            .put("tailscaleInstalled", TailscaleController.isTailscaleInstalled(this))
            .put("wifiConnected", wifi)
            .put("cellularConnected", cellular)
            .put("exitNodeActive", exitActive)
            .put("graceRemainingSeconds", graceRemainingSec)
            .put("ringing", deviceActions.isRinging)
            .put("ringerMode", deviceActions.getRingerModeString())
            .put("dndPolicyAccess", deviceActions.isDndPolicyAccessGranted())
            .put("volume", deviceActions.getVolumeState())
            .put(
                "battery",
                JSONObject()
                    .put("levelPercent", telemetry.levelPercent)
                    .put("isCharging", telemetry.isCharging)
                    .put("chargeSource", telemetry.chargeSource)
                    .put("temperatureCelsius", telemetry.temperatureCelsius)
                    .put("voltageMv", telemetry.voltageMv)
                    .put("health", telemetry.health)
            )
            .put(
                "config",
                JSONObject()
                    .put("autoExitEnabled", prefs.isEnabled)
                    .put("runAsExitNodeMode", prefs.runAsExitNodeMode)
                    .put("exitNodeName", prefs.exitNodeName)
                    .put("cellularExitNodeName", prefs.cellularExitNodeName)
                    .put("exitNodeGraceMinutes", prefs.exitNodeGraceMinutes)
                    .put("requireCharging", prefs.requireCharging)
                    .put("triggerOnWifi", prefs.triggerOnWifi)
                    .put("triggerOnCellular", prefs.triggerOnCellular)
                    .put("minBatteryPercent", prefs.minBatteryPercent)
                    .put("connectVpnOnTrigger", prefs.connectVpnOnTrigger)
                    .put("disconnectVpnOnExit", prefs.disconnectVpnOnExit)
                    .put("chargeAlertEnabled", prefs.chargeAlertEnabled)
                    .put("chargeAlertPercent", prefs.chargeAlertPercent)
                    .put("webPanelPort", prefs.webPanelPort)
            )
            .put(
                "termux",
                JSONObject()
                    .put("installed", TermuxController.isTermuxInstalled(this))
                    .put("permissionGranted", TermuxController.hasRunCommandPermission(this))
            )
    }

    private fun processExitNodeCommand(body: JSONObject): Pair<Int, JSONObject> {
        val action = body.optString("action", "save").lowercase()
        synchronized(this) {
            when (action) {
                "save" -> {
                    val requestedEnabled = if (body.has("enabled")) {
                        body.optBoolean("enabled")
                    } else {
                        prefs.isEnabled
                    }
                    val runAsExitNode = if (body.has("runAsExitNodeMode")) {
                        body.optBoolean("runAsExitNodeMode")
                    } else {
                        prefs.runAsExitNodeMode
                    }
                    val nodeName = if (body.has("exitNodeName")) {
                        body.optString("exitNodeName", "").trim()
                    } else {
                        prefs.exitNodeName
                    }

                    if (requestedEnabled && !runAsExitNode && nodeName.isEmpty()) {
                        return 400 to JSONObject()
                            .put("ok", false)
                            .put("error", "Enter an exit node name before enabling Remote Exit Node mode")
                    }

                    prefs.runAsExitNodeMode = runAsExitNode
                    prefs.exitNodeName = nodeName
                    if (body.has("cellularExitNodeName")) {
                        prefs.cellularExitNodeName = body.optString("cellularExitNodeName", "").trim()
                    }
                    prefs.isEnabled = requestedEnabled
                    if (body.has("graceMinutes")) {
                        prefs.exitNodeGraceMinutes = body.optInt("graceMinutes", prefs.exitNodeGraceMinutes)
                    }
                    if (body.has("requireCharging")) {
                        prefs.requireCharging = body.optBoolean("requireCharging")
                    }
                    if (body.has("triggerOnWifi")) {
                        prefs.triggerOnWifi = body.optBoolean("triggerOnWifi")
                    }
                    if (body.has("triggerOnCellular")) {
                        prefs.triggerOnCellular = body.optBoolean("triggerOnCellular")
                    }
                    if (body.has("minBatteryPercent")) {
                        prefs.minBatteryPercent = body.optInt("minBatteryPercent", prefs.minBatteryPercent)
                    }
                    if (body.has("connectVpnOnTrigger")) {
                        prefs.connectVpnOnTrigger = body.optBoolean("connectVpnOnTrigger")
                    }
                    if (body.has("disconnectVpnOnExit")) {
                        prefs.disconnectVpnOnExit = body.optBoolean("disconnectVpnOnExit")
                    }

                    evaluateAutoExit()
                    updateNotification()
                    return 200 to JSONObject()
                        .put("ok", true)
                        .put("message", "Saved Auto Exit settings")
                }

                "enable_now" -> {
                    if (prefs.runAsExitNodeMode) {
                        cancelPendingGraceTimer()
                        lastExitNodeActive = true
                        activeExitNodeName = "this-device"
                        enableExitNodeNow()
                        updateNotification()
                        return 200 to JSONObject()
                            .put("ok", true)
                            .put("message", "Connected Tailscale VPN (running this device as exit node)")
                    }
                    val providedNode = body.optString("exitNodeName", "").trim()
                    val targetNode = providedNode.ifEmpty { prefs.exitNodeName.trim() }
                    if (targetNode.isEmpty()) {
                        return 400 to JSONObject()
                            .put("ok", false)
                            .put("error", "Enter an exit node name first")
                    }
                    if (providedNode.isNotEmpty()) {
                        prefs.exitNodeName = providedNode
                    }
                    cancelPendingGraceTimer()
                    lastExitNodeActive = true
                    enableExitNodeNow()
                    updateNotification()
                    return 200 to JSONObject()
                        .put("ok", true)
                        .put("message", "Enabled exit node: $targetNode")
                }

                "disable_now" -> {
                    cancelPendingGraceTimer()
                    cancelPendingEnableExitNode()
                    lastExitNodeActive = false
                    disableExitNodeNow()
                    updateNotification()
                    return 200 to JSONObject()
                        .put("ok", true)
                        .put("message", "Disabled exit node")
                }

                "connect_vpn" -> {
                    TailscaleController.connectVpn(this)
                    return 200 to JSONObject()
                        .put("ok", true)
                        .put("message", "Sent CONNECT_VPN intent to Tailscale")
                }

                "disconnect_vpn" -> {
                    TailscaleController.disconnectVpn(this)
                    return 200 to JSONObject()
                        .put("ok", true)
                        .put("message", "Sent DISCONNECT_VPN intent to Tailscale")
                }

                else -> {
                    return 400 to JSONObject()
                        .put("ok", false)
                        .put("error", "Unknown exit-node action '$action'")
                }
            }
        }
    }

    private fun processChargeAlertCommand(body: JSONObject): Pair<Int, JSONObject> {
        synchronized(this) {
            if (body.has("enabled")) {
                prefs.chargeAlertEnabled = body.optBoolean("enabled")
            }
            if (body.has("percent")) {
                prefs.chargeAlertPercent = body.optInt("percent", prefs.chargeAlertPercent)
            }
            chargeAlertFired = false
            val telemetry = deviceActions.readBatteryTelemetry()
            evaluateChargeAlert(telemetry)
            return 200 to JSONObject()
                .put("ok", true)
                .put(
                    "message",
                    if (prefs.chargeAlertEnabled) {
                        "Charge alert set to ${prefs.chargeAlertPercent}%"
                    } else {
                        "Charge alert disabled"
                    }
                )
        }
    }

    private fun actionResultToResponse(res: DeviceActions.ActionResult): Pair<Int, JSONObject> {
        val json = JSONObject()
            .put("ok", res.ok)
            .put("message", res.message)
        if (!res.ok) {
            json.put("error", res.message)
        }
        for ((k, v) in res.extra) {
            json.put(k, v ?: JSONObject.NULL)
        }
        return res.statusCode to json
    }

    private fun updateNotification() {
        val exitStatus = when {
            !prefs.isEnabled -> "Auto-exit OFF"
            graceDeadlineElapsedMs != null -> {
                val remMin = (((graceDeadlineElapsedMs!! - SystemClock.elapsedRealtime())
                    .coerceAtLeast(0L) + 59_999L) / 60_000L).coerceAtLeast(1L)
                "Exit grace (${remMin}m)"
            }
            lastExitNodeActive == true -> "Exit ON"
            else -> "Exit OFF"
        }

        val netLabel = when {
            isWifiConnected && isCellularConnected -> "Wi-Fi+Cell"
            isWifiConnected -> "Wi-Fi"
            isCellularConnected -> "Cellular"
            else -> "No Net"
        }

        val statusText = buildString {
            append(if (isCharging) "Charging" else "Battery")
            append(" (").append(batteryLevelPercent).append("%)")
            append(" • ")
            append(netLabel)
            append(" • ")
            append(exitStatus)
            currentPanelUrl?.let { url ->
                append(" • ")
                append(url)
            }
        }

        if (statusText != lastNotificationText) {
            lastNotificationText = statusText
            notificationManager.notify(NOTIFICATION_ID, buildNotification(statusText))
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Tailscale Auto Exit Monitor",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Monitors charging, Wi-Fi, and VPN state and hosts the Tailscale-only control panel"
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Tailscale Auto Exit")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setSmallIcon(android.R.drawable.stat_sys_vp_phone_call)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "tailscale_auto_exit_monitor"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_REFRESH_CONFIG = "com.example.tailscaleautoexit.ACTION_REFRESH_CONFIG"
        const val ACTION_STOP_RING = "com.example.tailscaleautoexit.ACTION_STOP_RING"

        @Volatile
        var currentPanelUrl: String? = null
            private set

        @Volatile
        var lastServerError: String? = null
            private set

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, MonitorService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun refresh(context: Context) {
            val prefs = Prefs(context)
            if (isServiceRunning || prefs.shouldRunService) {
                val intent = Intent(context, MonitorService::class.java).apply {
                    action = ACTION_REFRESH_CONFIG
                }
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MonitorService::class.java)
            context.stopService(intent)
        }
    }
}
