package com.yasliks.hiddify_library_lib.utils

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.AtomicFile
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import com.hiddify.core.libbox.Notification
import com.hiddify.core.libbox.OutboundGroup
import com.hiddify.core.libbox.StatusMessage
import com.yasliks.hiddify_library_lib.model.TrafficStats
import com.yasliks.hiddify_library_lib.model.VpnConnectionState
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs
import com.yasliks.hiddify_library_lib.service.HiddifyVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class HiddifyStateUtils(private val context: Context) {

    private val _connected = MutableStateFlow(checkInitialConnected())
    val connected = _connected.asStateFlow()

    private val _connectionState = MutableStateFlow(
        if (_connected.value) VpnConnectionState.CONNECTED else VpnConnectionState.DISCONNECTED,
    )
    val connectionState = _connectionState.asStateFlow()

    private val _activeServerId = MutableStateFlow(checkInitialServerId())
    val activeServerId = _activeServerId.asStateFlow()

    private val _activeServerName = MutableStateFlow(checkInitialServerName())
    val activeServerName = _activeServerName.asStateFlow()

    private val _status = MutableStateFlow<StatusMessage?>(null)
    val status = _status.asStateFlow()

    private val _trafficStats = MutableStateFlow(TrafficStats())
    val trafficStats = _trafficStats.asStateFlow()

    private val _notification = MutableStateFlow<Notification?>(null)
    val notification = _notification.asStateFlow()

    private val _groups = MutableStateFlow<List<OutboundGroup>>(emptyList())
    val groups = _groups.asStateFlow()

    private val history = AtomicFile(File(context.noBackupFilesDir, "hiddify-last-successful-server"))
    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var timedOutTransition: VpnConnectionState? = null
    private var serviceBound = false
    private var monitorRegistered = false
    private val initialStateDeadline = Runnable {
        if (!serviceBound && _connectionState.value == VpnConnectionState.CONNECTED) {
            resetLocal()
            setPhase(value = VpnConnectionState.DISCONNECTED)
        }
    }
    private val transitionDeadline = Runnable {
        val phase = _connectionState.value
        if (phase.isTransitioning) {
            timedOutTransition = phase
            setPhase(value = VpnConnectionState.FAILED)
            checkVpnState()
        }
    }
    private val serviceMonitor = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            serviceBound = true
            checkVpnState()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            serviceBound = false
            handler.postDelayed({
                if (!serviceBound && (_connected.value || _connectionState.value.isTransitioning)) {
                    resetLocal()
                    setPhase(value = VpnConnectionState.FAILED)
                }
            }, 500L)
        }

        override fun onBindingDied(name: ComponentName) {
            onServiceDisconnected(name)
            context.unbindService(this)
            monitorRegistered = false
            monitorService()
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(HiddifyPrefs.ACTION_VPN_STATE)
            addAction(HiddifyPrefs.ACTION_VPN_TRAFFIC)
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(p0: Context?, intent: Intent?) {
                when (intent?.action) {
                    HiddifyPrefs.ACTION_VPN_STATE -> {
                        handler.removeCallbacks(initialStateDeadline)
                        val isConnected = intent.getBooleanExtra(
                            /* name = */ HiddifyPrefs.EXTRA_IS_CONNECTED,
                            /* defaultValue = */ false,
                        )
                        val serverId = intent.getIntExtra(HiddifyPrefs.EXTRA_SERVER_ID, 0)
                        val serverName = intent.getStringExtra(HiddifyPrefs.EXTRA_SERVER_NAME) ?: ""

                        val reportedPhase = intent.getStringExtra(HiddifyPrefs.EXTRA_CONNECTION_STATE)
                        val phase = VpnConnectionState.entries.firstOrNull { it.name == reportedPhase }
                            ?: if (isConnected) VpnConnectionState.CONNECTED else VpnConnectionState.DISCONNECTED
                        if (phase == timedOutTransition) return
                        if (!phase.isTransitioning) {
                            timedOutTransition = null
                        }
                        _connected.value = isConnected
                        if (isConnected) {
                            _activeServerId.value = serverId.takeIf { it != 0 }
                            _activeServerName.value = serverName
                        } else {
                            resetLocal()
                        }
                        setPhase(value = phase)
                    }
                    HiddifyPrefs.ACTION_VPN_TRAFFIC -> {
                        if (!_connected.value) return
                        val uplink = intent.getLongExtra(HiddifyPrefs.EXTRA_UPLINK_SPEED, 0L)
                        val downlink = intent.getLongExtra(HiddifyPrefs.EXTRA_DOWNLINK_SPEED, 0L)
                        val uplinkTotal = intent.getLongExtra(HiddifyPrefs.EXTRA_UPLINK_TOTAL, 0L)
                        val downlinkTotal = intent.getLongExtra(HiddifyPrefs.EXTRA_DOWNLINK_TOTAL, 0L)

                        _trafficStats.value = TrafficStats(
                            uplinkSpeed = uplink,
                            downlinkSpeed = downlink,
                            uplinkTotal = uplinkTotal,
                            downlinkTotal = downlinkTotal,
                        )
                    }
                }
            }
        }

        ContextCompat.registerReceiver(
            /* context = */ context,
            /* receiver = */ receiver,
            /* filter = */ filter,
            /* flags = */ ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        if (_connected.value) handler.postDelayed(initialStateDeadline, 2_000L)
        checkVpnState()
    }

    fun checkVpnState() {
        handler.post { monitorService() }
        try {
            val intent = Intent(HiddifyPrefs.ACTION_REQUEST_VPN_STATE).apply {
                setPackage(context.packageName)
            }
            context.sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    private fun monitorService() {
        if (monitorRegistered) return
        val intent = Intent(context, HiddifyVpnService::class.java).apply {
            action = HiddifyPrefs.ACTION_MONITOR_VPN
        }
        monitorRegistered = runCatching { context.bindService(intent, serviceMonitor, 0) }.getOrDefault(false)
    }

    suspend fun getLastSuccessfulServerId(): Int? = withContext(context = Dispatchers.IO) {
        try {
            history.baseFile.readText().toIntOrNull()?.takeIf { it > 0 }
        } catch (_: IOException) {
            null
        }
    }

    internal fun recordSuccessfulServer(serverId: Int) {
        if (serverId <= 0) return
        val output = history.startWrite()
        try {
            output.write(serverId.toString().encodeToByteArray())
            history.finishWrite(output)
        } catch (error: Throwable) {
            history.failWrite(output)
            throw error
        }
    }

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    private fun isVpnActiveOnSystem(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    private fun checkInitialConnected(): Boolean {
        val prefs = context.getSharedPreferences(HiddifyPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        val isRunning = prefs.getBoolean(HiddifyPrefs.KEY_IS_RUNNING, false)
        return isRunning && isVpnActiveOnSystem()
    }

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    private fun checkInitialServerId(): Int? {
        if (!checkInitialConnected()) return null
        val prefs = context.getSharedPreferences(HiddifyPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        val id = prefs.getInt(HiddifyPrefs.KEY_SERVER_ID, 0)
        return if (id != 0) id else null
    }

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    private fun checkInitialServerName(): String {
        if (!checkInitialConnected()) return ""
        val prefs = context.getSharedPreferences(HiddifyPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(HiddifyPrefs.KEY_SERVER_NAME, "") ?: ""
    }

    internal fun updateNotification(value: Notification?) {
        _notification.value = value
    }

    internal fun updateConnectionState(value: VpnConnectionState) {
        timedOutTransition = null
        setPhase(value = value)
        if (value.isTransitioning) handler.post { monitorService() }
    }

    private fun setPhase(value: VpnConnectionState) {
        if (_connectionState.getAndUpdate { value } == value) return
        handler.post {
            if (_connectionState.value != value) return@post
            handler.removeCallbacks(transitionDeadline)
            if (value.isTransitioning) handler.postDelayed(transitionDeadline, 30_000L)
        }
    }

    internal fun updateStatus(message: StatusMessage?) {
        _status.value = message
    }

    internal fun updateGroups(list: List<OutboundGroup>) {
        _groups.value = list
    }

    private fun resetLocal() {
        _connected.value = false
        _activeServerId.value = null
        _activeServerName.value = ""
        _status.value = null
        _trafficStats.value = TrafficStats()
        _groups.value = emptyList()
    }
}
