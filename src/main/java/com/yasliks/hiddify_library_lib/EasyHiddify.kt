package com.yasliks.hiddify_library_lib

import com.yasliks.hiddify_library_lib.model.AppRoutingMode
import com.yasliks.hiddify_library_lib.model.BalancerStrategy
import android.content.Context
import android.content.Intent
import android.os.Process
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.hiddify.core.libbox.Libbox
import com.yasliks.easy_hiddify_lib.R
import com.yasliks.hiddify_library_lib.model.VpnConnectionState
import com.yasliks.hiddify_library_lib.model.VpnStartRequest
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs
import com.yasliks.hiddify_library_lib.service.HiddifyVpnService
import com.yasliks.hiddify_library_lib.utils.HiddifyConfigUtils
import com.yasliks.hiddify_library_lib.utils.HiddifyLoggerUtils
import com.yasliks.hiddify_library_lib.utils.HiddifyNotificationUtils
import com.yasliks.hiddify_library_lib.utils.HiddifyStateUtils
import com.yasliks.hiddify_library_lib.utils.HiddifyCoreUtils
import com.yasliks.hiddify_library_lib.utils.HiddifySettingsUtils
import com.yasliks.hiddify_library_lib.utils.HiddifyLatencyTest
import com.yasliks.hiddify_library_lib.utils.VpnRequestFiles
import go.Seq
import java.io.IOException

class EasyHiddify private constructor(context: Context) {
    val coreVersion: String get() = Libbox.version()

    private val appContext = context.applicationContext

    val state = HiddifyStateUtils(appContext)
    val logger = HiddifyLoggerUtils(appContext)
    val generator = HiddifyConfigUtils(appContext)
    val latency = HiddifyLatencyTest(context = appContext, generator = generator)
    val coreUtils = HiddifyCoreUtils(appContext)
    val notifications = HiddifyNotificationUtils(appContext)
    val settings = HiddifySettingsUtils(appContext)

    companion object {
        @Volatile
        private var INSTANCE: EasyHiddify? = null

        /**
         * Initializes `EasyHiddify`
         *
         * @param context for library needs
         */
        fun init(context: Context): EasyHiddify {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: run {
                    val ctx = context.applicationContext

                    // Initializing the Go layer
                    Seq.setContext(ctx)
                    Libbox.touch()

                    val instance = EasyHiddify(ctx)
                    INSTANCE = instance
                    instance.logger.append(2, "[SDK] EasyHiddify initialized")
                    instance.state.checkVpnState()
                    instance
                }
            }
        }

        /**
         * Global access `EasyHiddify`
         */
        val instance: EasyHiddify
            get() = INSTANCE ?: throw IllegalStateException(
                "EasyHiddify must be initialized in Application.onCreate using EasyHiddify.init(this)"
            )
    }

    /**
     * Requests a VPN start. Call from an I/O dispatcher: the request is staged
     * in private storage before the foreground service is launched.
     *
     * @param configStr connection configuration string
     * @param serverName the name of the notification server
     * @param icon notification icon
     * @param appsList list of tunneling applications
     * @param isEnabledApps enable the list of tunneling applications
     */
    fun startVpn(
        configStr: String,
        serverName: String = HiddifyPrefs.SERVER,
        @DrawableRes icon: Int = 0,
        serverId: Int = 0,
        appsList: List<String> = emptyList(),
        isEnabledApps: Boolean = false,
        disconnectText: String = appContext.getString(R.string.disconnect_push_button_text),
    ) = startVpnWithAppRouting(
        configStr = configStr,
        serverName = serverName,
        icon = icon,
        serverId = serverId,
        appsList = appsList,
        appRoutingMode = if (isEnabledApps) AppRoutingMode.ONLY_SELECTED else AppRoutingMode.ALL,
        disconnectText = disconnectText,
    )

    fun startVpnWithAppRouting(
        configStr: String,
        appRoutingMode: AppRoutingMode,
        serverName: String = HiddifyPrefs.SERVER,
        @DrawableRes icon: Int = 0,
        serverId: Int = 0,
        appsList: List<String> = emptyList(),
        disconnectText: String = appContext.getString(R.string.disconnect_push_button_text),
    ) = startVpnWithSubscriptionRouting(
        configStr = configStr,
        appRoutingMode = appRoutingMode,
        serverName = serverName,
        icon = icon,
        serverId = serverId,
        appsList = appsList,
        disconnectText = disconnectText,
        alternativeConfigs = emptyList(),
    )

    fun startVpnWithSubscriptionRouting(
        configStr: String,
        appRoutingMode: AppRoutingMode,
        alternativeConfigs: List<String>,
        serverName: String = HiddifyPrefs.SERVER,
        @DrawableRes icon: Int = 0,
        serverId: Int = 0,
        appsList: List<String> = emptyList(),
        disconnectText: String = appContext.getString(R.string.disconnect_push_button_text),
        roundRobin: Boolean = false,
    ) = startVpnWithSubscriptionRouting(
        configStr = configStr,
        appRoutingMode = appRoutingMode,
        alternativeConfigs = alternativeConfigs,
        balancerStrategy = if (roundRobin) BalancerStrategy.ROUND_ROBIN else null,
        serverName = serverName,
        icon = icon,
        serverId = serverId,
        appsList = appsList,
        disconnectText = disconnectText,
    )

    fun startVpnWithSubscriptionRouting(
        configStr: String,
        appRoutingMode: AppRoutingMode,
        alternativeConfigs: List<String>,
        balancerStrategy: BalancerStrategy?,
        serverName: String = HiddifyPrefs.SERVER,
        @DrawableRes icon: Int = 0,
        serverId: Int = 0,
        appsList: List<String> = emptyList(),
        disconnectText: String = appContext.getString(R.string.disconnect_push_button_text),
    ) = startVpnWithSubscriptionRouting(
        configStr = configStr,
        appRoutingMode = appRoutingMode,
        alternativeConfigs = alternativeConfigs,
        balancerStrategy = balancerStrategy,
        subscriptionRules = emptyList(),
        serverName = serverName,
        icon = icon,
        serverId = serverId,
        appsList = appsList,
        disconnectText = disconnectText,
    )

    fun startVpnWithSubscriptionRouting(
        configStr: String,
        appRoutingMode: AppRoutingMode,
        alternativeConfigs: List<String>,
        balancerStrategy: BalancerStrategy?,
        subscriptionRules: List<com.yasliks.hiddify_library_lib.model.RoutingRule>,
        serverName: String = HiddifyPrefs.SERVER,
        @DrawableRes icon: Int = 0,
        serverId: Int = 0,
        appsList: List<String> = emptyList(),
        disconnectText: String = appContext.getString(R.string.disconnect_push_button_text),
    ) {
        logger.append(2, "[SDK] Requesting VPN start. Apps count: ${appsList.size}, routing mode: $appRoutingMode")

        state.updateConnectionState(value = VpnConnectionState.CONNECTING)
        val files = VpnRequestFiles(context = appContext)
        var token: String? = null
        try {
            require(configStr.isNotBlank()) { "Missing VPN configuration." }
            require(appRoutingMode != AppRoutingMode.ONLY_SELECTED || appsList.isNotEmpty()) {
                "No applications selected for VPN."
            }
            token = files.write(request = VpnStartRequest(
                config = configStr,
                serverName = serverName,
                icon = icon,
                serverId = serverId,
                apps = appsList,
                appRoutingMode = appRoutingMode,
                disconnectText = disconnectText,
                settings = settings.snapshot(subscriptionRules = subscriptionRules),
                callerPid = Process.myPid(),
                alternativeConfigs = alternativeConfigs,
                balancerStrategy = balancerStrategy,
            ))
            val intent = Intent(appContext, HiddifyVpnService::class.java).apply {
                action = HiddifyPrefs.ACTION_START_VPN
                putExtra(HiddifyPrefs.EXTRA_REQUEST_TOKEN, token)
            }
            ContextCompat.startForegroundService(appContext, intent)
        } catch (error: Exception) {
            token?.let { files.discard(token = it) }
            state.updateConnectionState(value = VpnConnectionState.FAILED)
            logger.append(4, "[SDK] VPN start request failed: ${error.javaClass.simpleName}")
            if (error is IOException) throw IllegalStateException("Could not prepare the VPN start request.", error)
            throw error
        }
    }

    /**
     * Stopping VPN via Intent
     */
    fun stopVpn() {
        logger.append(2, "[SDK] Requesting VPN stop")
        val intent = Intent(
            /* packageContext = */ appContext,
            /* cls = */ HiddifyVpnService::class.java,
        ).apply {
            action = HiddifyPrefs.ACTION_STOP_VPN
        }
        dispatchVpnCommand(
            intent = intent,
            phase = VpnConnectionState.DISCONNECTING,
        )
    }

    private fun dispatchVpnCommand(
        intent: Intent,
        phase: VpnConnectionState,
    ) {
        state.updateConnectionState(value = phase)
        try {
            ContextCompat.startForegroundService(appContext, intent)
        } catch (error: RuntimeException) {
            state.updateConnectionState(value = VpnConnectionState.FAILED)
            logger.append(4, "[SDK] VPN command could not be dispatched: ${error.javaClass.simpleName}")
            throw error
        }
    }
}
