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
import androidx.core.content.ContextCompat
import com.hiddify.core.libbox.CommandClient
import com.hiddify.core.libbox.CommandClientOptions
import com.hiddify.core.libbox.CommandServer
import com.hiddify.core.libbox.Libbox
import com.hiddify.core.libbox.OverrideOptions
import com.hiddify.core.libbox.SetupOptions
import com.yasliks.hiddify_library_lib.EasyHiddify
import com.yasliks.hiddify_library_lib.core.HiddifyClientHandler
import com.yasliks.hiddify_library_lib.core.HiddifyCommandHandler
import com.yasliks.hiddify_library_lib.core.HiddifyPlatform
import com.yasliks.hiddify_library_lib.model.VpnConnectionState
import com.yasliks.hiddify_library_lib.model.PreparedVpnRequest
import com.yasliks.hiddify_library_lib.model.VpnStartRequest
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs
import com.yasliks.hiddify_library_lib.utils.VpnRequestFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import androidx.core.content.edit

@SuppressLint("VpnServicePolicy")
class HiddifyVpnService : VpnService() {

    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var commandServer: CommandServer? = null
    private var commandClient: CommandClient? = null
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
                            )?.also { Libbox.checkConfig(it) }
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
                        )
                    }
                    replacementStarted = true
                    withContext(context = Dispatchers.IO) { startTunnel(prepared = prepared) }
                    val request = prepared.request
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
                    activeRequest = prepared
                    withContext(context = Dispatchers.IO) {
                        runCatching { sdk.state.recordSuccessfulServer(serverId = request.serverId) }
                            .onFailure { sdk.logger.append(3, "[SERVICE] Failed to save VPN connection history.") }
                    }
                    notifyStateChange()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    sdk.logger.append(
                        level = 4,
                        message = "[SERVICE ERROR] Failed to load VPN config: ${error.message}",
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
        val request = prepared.request
        val core = commandServer ?: createCommandServer()
        val vpnPlatform = checkNotNull(platform)
        val previousGeneration = vpnPlatform.tunnelGeneration
        vpnPlatform.updateApps(
            mode = request.appRoutingMode,
            apps = request.apps,
        )
        core.startOrReloadService(prepared.coreConfig, OverrideOptions())
        if (prepared.proxyOnly) {
            vpnPlatform.closeTunnel()
        } else {
            check(vpnPlatform.tunnelGeneration > previousGeneration) {
                "The core did not establish a TUN interface."
            }
        }
        if (commandClient == null) setupCommandClient()
        saveVpnState(
            isRunning = true,
            serverId = request.serverId,
            serverName = request.serverName,
        )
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

    private fun createCommandServer(): CommandServer {
        Libbox.setup(SetupOptions().apply {
            basePath = sdk.coreUtils.getWorkingDir()
            workingPath = sdk.coreUtils.getWorkingDir()
            tempPath = sdk.coreUtils.getTempDir()
            commandServerListenPort = HiddifyPrefs.COMMAND_SERVER_LISTEN_PORT
            commandServerSecret = sdk.coreUtils.generateSecret()
            fixAndroidStack = true
        })
        val vpnPlatform = HiddifyPlatform(service = this)
        platform = vpnPlatform
        return Libbox.newCommandServer(
            HiddifyCommandHandler(context = this),
            vpnPlatform,
        ).also {
            commandServer = it
            it.start()
        }
    }

    private fun setupCommandClient() {
        try {
            commandClient?.disconnect()
            commandClient = null

            sdk.logger.append(2, "[SERVICE] Connecting CommandClient...")
            val options = CommandClientOptions().apply {
                statusInterval = HiddifyPrefs.STATUS_INTERVAL
                addCommand(Libbox.CommandStatus)
            }
            commandClient = Libbox.newCommandClient(
                /* handler = */ HiddifyClientHandler(this),
                /* options = */ options,
            )
            commandClient?.connect()
            sdk.logger.append(2, "[SERVICE] CommandClient connected")
        } catch (e: Exception) {
            sdk.logger.append(4, "[SERVICE ERROR] CommandClient failed: ${e.message}")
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
        val client = commandClient
        val server = commandServer
        val oldPlatform = platform
        commandClient = null
        commandServer = null
        platform = null

        runCatching { client?.disconnect() }.onFailure {
            sdk.logger.append(3, "[SERVICE] Failed to disconnect the core client.")
        }
        runCatching { server?.closeService() }.onFailure {
            sdk.logger.append(3, "[SERVICE] Failed to close the core service.")
        }
        runCatching { server?.close() }.onFailure {
            sdk.logger.append(3, "[SERVICE] Failed to close the command server.")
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
