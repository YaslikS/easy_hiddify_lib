package com.yasliks.hiddify_library_lib.service

import com.yasliks.easy_hiddify_lib.R

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.hiddify.core.CoreStoppedListener
import com.hiddify.core.clearCoreStoppedListener
import com.hiddify.core.setCoreStoppedListener
import com.yasliks.hiddify_library_lib.EasyHiddify
import com.yasliks.hiddify_library_lib.core.CoreMessage
import com.yasliks.hiddify_library_lib.core.CoreConfigRejected
import com.yasliks.hiddify_library_lib.core.CoreSession
import com.yasliks.hiddify_library_lib.core.HiddifyPlatform
import com.yasliks.hiddify_library_lib.model.VpnConnectionState
import com.yasliks.hiddify_library_lib.model.PreparedVpnRequest
import com.yasliks.hiddify_library_lib.model.OutboundGroup
import com.yasliks.hiddify_library_lib.model.OutboundGroupItem
import com.yasliks.hiddify_library_lib.model.VpnStartRequest
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs
import com.yasliks.hiddify_library_lib.utils.VpnRequestFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import androidx.core.content.edit
import java.io.File

@SuppressLint("VpnServicePolicy")
class HiddifyVpnService : VpnService() {

    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var coreSession: CoreSession? = null
    private var trafficJob: Job? = null
    private var logJob: Job? = null
    private var groupsJob: Job? = null
    private var platform: HiddifyPlatform? = null
    private val coreLock = Mutex()
    private val monitorBinder = Binder()
    private var activeRequest: PreparedVpnRequest? = null

    private var connectionState = VpnConnectionState.DISCONNECTED
    private var isServiceRunning = false
    private var latestStartId = 0
    private var currentServerId = 0
    private var currentServerName = ""

    private val sdk get() = EasyHiddify.instance

    private val stateRequestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == HiddifyPrefs.ACTION_REQUEST_VPN_STATE) {
                notifyStateChange()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(
            /* context = */ this,
            /* receiver = */ stateRequestReceiver,
            /* filter = */ IntentFilter(HiddifyPrefs.ACTION_REQUEST_VPN_STATE),
            /* flags = */ ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == HiddifyPrefs.ACTION_MONITOR_VPN) monitorBinder else super.onBind(intent)

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        latestStartId = startId
        if (!isServiceRunning) {
            startForeground(
                HiddifyPrefs.NOTIFICATION_ID,
                sdk.notifications.createNotification(serverName = ""),
            )
        }

        serviceScope.launch {
            coreLock.withLock {
                if (intent?.action != HiddifyPrefs.ACTION_START_VPN) {
                    stopVpnInternal(startId = startId)
                    return@withLock
                }
                connectionState = VpnConnectionState.CONNECTING
                notifyStateChange()
                val previous = activeRequest
                var replacementStarted = false
                try {
                    val prepared = withContext(context = Dispatchers.IO) {
                        val token = requireNotNull(intent.getStringExtra(HiddifyPrefs.EXTRA_REQUEST_TOKEN))
                        val request = VpnRequestFiles(context = this@HiddifyVpnService).take(token = token)
                        applySettings(preparedRequest = request)
                        val proxyOnly = sdk.settings.proxyOnly.value
                        check(!proxyOnly || !request.config.trimStart().startsWith(char = '{')) {
                            "Proxy-only mode requires a supported server link."
                        }
                        val subscriptionConfig = try {
                            sdk.generator.generateSubscriptionConfig(
                                config = request.config,
                                alternatives = request.alternativeConfigs,
                                balancerStrategy = request.balancerStrategy,
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            sdk.logger.append(3, "[SERVICE] Auto-selection config rejected; using the selected server.")
                            null
                        }
                        val config = subscriptionConfig ?: sdk.generator.generateConfig(configStr = request.config)
                        val inbounds = JSONObject(config).optJSONArray("inbounds")
                        checkNotNull(inbounds) { "The configuration has no inbounds." }
                        val hasTun = (0 until inbounds.length()).any {
                            inbounds.optJSONObject(it)?.optString("type") == "tun"
                        }
                        check(hasTun != proxyOnly) { "The configuration does not match the service mode." }
                        if (proxyOnly) {
                            check((0 until inbounds.length()).any {
                                inbounds.optJSONObject(it)?.optString("tag") == "loopback-proxy"
                            }) { "The configuration has no local proxy inbound." }
                        }
                        val serverName = if (subscriptionConfig == null) request.serverName
                            else getString(R.string.subscription_auto_server_name, request.serverName)
                        PreparedVpnRequest(
                            request = if (proxyOnly) {
                                request.copy(serverName = getString(R.string.proxy_only_server_name, serverName))
                            } else {
                                request.copy(serverName = serverName)
                            },
                            coreConfig = config,
                            proxyOnly = proxyOnly,
                            fallbackConfig = subscriptionConfig?.let { sdk.generator.generateConfig(configStr = request.config) },
                            fallbackServerName = request.serverName.takeIf { subscriptionConfig != null },
                        )
                    }
                    replacementStarted = true
                    val started = withContext(context = Dispatchers.IO) { startWithFallback(prepared = prepared) }
                    val request = started.request
                    currentServerId = request.serverId
                    currentServerName = request.serverName
                    isServiceRunning = true
                    connectionState = VpnConnectionState.CONNECTED
                    startForeground(
                        HiddifyPrefs.NOTIFICATION_ID,
                        sdk.notifications.createNotification(
                            serverName = request.serverName,
                            icon = request.icon,
                            disconnectText = request.disconnectText,
                        ),
                    )
                    activeRequest = started
                    withContext(context = Dispatchers.IO) {
                        runCatching { sdk.state.recordSuccessfulServer(serverId = request.serverId) }
                            .onFailure { sdk.logger.append(3, "[SERVICE] Failed to save VPN connection history.") }
                    }
                    notifyStateChange()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val reason = if (error is CoreConfigRejected) "config rejection code ${error.code}"
                        else error.javaClass.simpleName
                    sdk.logger.append(
                        level = 4,
                        message = "[SERVICE] VPN startup failed ($reason).",
                    )
                    if (previous != null && restoreTunnel(
                            previous = previous,
                            reload = replacementStarted,
                        )
                    ) {
                        activeRequest = previous
                        currentServerId = previous.request.serverId
                        currentServerName = previous.request.serverName
                        isServiceRunning = true
                        connectionState = VpnConnectionState.FAILED
                        notifyStateChange()
                    } else {
                        stopVpnInternal(
                            startId = startId,
                            terminalState = VpnConnectionState.FAILED,
                        )
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun applySettings(preparedRequest: VpnStartRequest) {
        if (preparedRequest.callerPid != Process.myPid()) {
            sdk.settings.applySnapshot(snapshot = preparedRequest.settings)
        }
    }

    private fun startTunnel(prepared: PreparedVpnRequest) {
        val startedAt = SystemClock.elapsedRealtime()
        val request = prepared.request
        closeCore()
        val vpnPlatform = HiddifyPlatform(service = this)
        platform = vpnPlatform
        val previousGeneration = vpnPlatform.tunnelGeneration
        vpnPlatform.updateApps(
            mode = request.appRoutingMode,
            apps = request.apps,
        )
        val core = CoreSession.open(
            directory = File(sdk.coreUtils.getWorkingDir()),
            temporaryDirectory = File(sdk.coreUtils.getTempDir()),
            platform = vpnPlatform,
        )
        coreSession = core
        core.start(config = prepared.coreConfig)
        setCoreStoppedListener(object : CoreStoppedListener {
            override fun onCoreStopped(code: Int, message: String) {
                serviceScope.launch {
                    coreLock.withLock {
                        if (coreSession === core) {
                            sdk.logger.append(4, "[SERVICE] The core stopped unexpectedly (code $code).")
                            stopVpnInternal(startId = latestStartId, terminalState = VpnConnectionState.FAILED)
                        }
                    }
                }
            }
        })
        if (prepared.proxyOnly) {
            vpnPlatform.closeTunnel()
        } else {
            check(vpnPlatform.tunnelGeneration > previousGeneration) {
                "The core did not establish a TUN interface."
            }
        }
        observeCore(core = core)
        sdk.logger.append(
            level = 2,
            message = "[SERVICE] ${if (prepared.proxyOnly) "Proxy" else "VPN"} started in " +
                "${SystemClock.elapsedRealtime() - startedAt} ms (app routing: ${request.appRoutingMode}).",
        )
        saveVpnState(
            isRunning = true,
            serverId = request.serverId,
            serverName = request.serverName,
        )
    }

    private fun startWithFallback(prepared: PreparedVpnRequest): PreparedVpnRequest {
        try {
            startTunnel(prepared = prepared)
            return prepared
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val config = prepared.fallbackConfig ?: throw failure
            sdk.logger.append(3, "[SERVICE] Auto-selection config rejected; using the selected server.")
            val fallback = PreparedVpnRequest(
                request = prepared.request.copy(serverName = prepared.fallbackServerName ?: prepared.request.serverName),
                coreConfig = config,
                proxyOnly = prepared.proxyOnly,
            )
            startTunnel(prepared = fallback)
            return fallback
        }
    }

    private suspend fun restoreTunnel(
        previous: PreparedVpnRequest,
        reload: Boolean,
    ): Boolean = withContext(context = Dispatchers.IO) {
        try {
            applySettings(preparedRequest = previous.request)
            if (reload) startTunnel(prepared = previous)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            sdk.logger.append(4, "[SERVICE] Failed to restore the previous VPN tunnel.")
            false
        }
    }

    private fun observeCore(core: CoreSession) {
        trafficJob = serviceScope.launch(context = Dispatchers.IO) {
            var consecutiveFailures = 0
            while (isActive) {
                delay(timeMillis = 1_000)
                val traffic = try {
                    core.traffic()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (isActive && consecutiveFailures < 3) {
                        consecutiveFailures++
                        if (consecutiveFailures == 3) {
                            sdk.logger.append(3, "[SERVICE] Traffic statistics unavailable (${failure.javaClass.simpleName}).")
                        }
                    }
                    continue
                }
                if (consecutiveFailures == 3) {
                    sdk.logger.append(2, "[SERVICE] Traffic statistics recovered.")
                }
                consecutiveFailures = 0
                withContext(context = Dispatchers.Main.immediate) {
                    if (coreSession !== core || !isServiceRunning) return@withContext
                    sdk.state.updateStatus(message = traffic)
                    sdk.notifications.updateNotificationTraffic(
                        downlinkSpeed = traffic.downlinkSpeed,
                        uplinkSpeed = traffic.uplinkSpeed,
                        downlinkTotal = traffic.downlinkTotal,
                        uplinkTotal = traffic.uplinkTotal,
                    )
                    sendBroadcast(Intent(HiddifyPrefs.ACTION_VPN_TRAFFIC).apply {
                        putExtra(HiddifyPrefs.EXTRA_UPLINK_SPEED, traffic.uplinkSpeed)
                        putExtra(HiddifyPrefs.EXTRA_DOWNLINK_SPEED, traffic.downlinkSpeed)
                        putExtra(HiddifyPrefs.EXTRA_UPLINK_TOTAL, traffic.uplinkTotal)
                        putExtra(HiddifyPrefs.EXTRA_DOWNLINK_TOTAL, traffic.downlinkTotal)
                        setPackage(packageName)
                    })
                }
            }
        }
        logJob = serviceScope.launch(context = Dispatchers.IO) {
            try {
                val messages = core.logs()
                while (isActive && messages.hasNext()) {
                    val message = CoreMessage(messages.next())
                    sdk.logger.append(level = message.number(1).toInt(), message = message.text(3))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isActive) sdk.logger.append(level = 3, message = "[SERVICE] Core log stream closed.")
            }
        }
        groupsJob = serviceScope.launch(context = Dispatchers.IO) {
            try {
                val updates = core.groups()
                while (isActive && updates.hasNext()) {
                    val groups = CoreMessage(updates.next()).children(1).map { group ->
                        OutboundGroup(
                            tag = group.text(1),
                            type = group.text(2),
                            selected = group.text(3),
                            selectable = group.number(4) != 0L,
                            items = group.children(6).map { item ->
                                OutboundGroupItem(
                                    tag = item.text(1),
                                    type = item.text(2),
                                    urlTestDelay = item.number(4).toInt(),
                                )
                            },
                        )
                    }
                    if (isActive) sdk.state.updateGroups(groups = groups)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isActive) sdk.logger.append(level = 3, message = "[SERVICE] Core outbound stream closed.")
            }
        }
    }

    private fun saveVpnState(
        isRunning: Boolean,
        serverId: Int,
        serverName: String,
    ) {
        val prefs = getSharedPreferences(HiddifyPrefs.PREFS_NAME, MODE_PRIVATE)
        prefs.edit(commit = true) {
            putBoolean(HiddifyPrefs.KEY_IS_RUNNING, isRunning)
                .putInt(HiddifyPrefs.KEY_SERVER_ID, serverId)
                .putString(HiddifyPrefs.KEY_SERVER_NAME, serverName)
        }
    }

    private fun notifyStateChange() {
        val intent = Intent(HiddifyPrefs.ACTION_VPN_STATE).apply {
            putExtra(HiddifyPrefs.EXTRA_IS_CONNECTED, isServiceRunning)
            putExtra(HiddifyPrefs.EXTRA_CONNECTION_STATE, connectionState.name)
            putExtra(HiddifyPrefs.EXTRA_SERVER_ID, currentServerId)
            putExtra(HiddifyPrefs.EXTRA_SERVER_NAME, currentServerName)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private suspend fun stopVpnInternal(
        startId: Int,
        terminalState: VpnConnectionState = VpnConnectionState.DISCONNECTED,
    ) {
        connectionState = VpnConnectionState.DISCONNECTING
        notifyStateChange()
        withContext(context = Dispatchers.IO) { closeCore() }
        isServiceRunning = false
        activeRequest = null
        currentServerId = 0
        currentServerName = ""
        connectionState = terminalState
        notifyStateChange()
        if (startId == latestStartId && stopSelfResult(startId)) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    private fun closeCore() {
        val core = coreSession
        val oldPlatform = platform
        coreSession = null
        platform = null
        trafficJob?.cancel()
        logJob?.cancel()
        groupsJob?.cancel()
        trafficJob = null
        logJob = null
        groupsJob = null
        sdk.state.updateGroups(groups = emptyList())
        if (core != null) clearCoreStoppedListener()
        runCatching { core?.close() }.onFailure {
            sdk.logger.append(3, "[SERVICE] Failed to close the core.")
        }
        oldPlatform?.closeTunnel()
        runCatching {
            saveVpnState(
                isRunning = false,
                serverId = 0,
                serverName = "",
            )
        }.onFailure { sdk.logger.append(3, "[SERVICE] Failed to clear saved VPN state.") }
    }

    override fun onRevoke() {
        sdk.logger.append(2, "[SERVICE] VPN revoked by system")
        serviceScope.launch {
            coreLock.withLock { stopVpnInternal(startId = latestStartId) }
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(stateRequestReceiver)
        } catch (_: Exception) {}
        serviceScope.cancel()
        if (connectionState.isTransitioning || isServiceRunning) {
            CoroutineScope(Dispatchers.Main.immediate).launch {
                coreLock.withLock {
                    withContext(context = Dispatchers.IO) { closeCore() }
                    isServiceRunning = false
                    currentServerId = 0
                    currentServerName = ""
                    connectionState = VpnConnectionState.DISCONNECTED
                    notifyStateChange()
                }
            }
        }
        super.onDestroy()
    }
}
