package com.yasliks.hiddify_library_lib.utils

import android.util.Log
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.yasliks.hiddify_library_lib.core.CoreSession
import com.yasliks.hiddify_library_lib.core.HiddifyPlatform
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.io.path.createTempDirectory

sealed interface LatencyResult {
    data class Reachable(val milliseconds: Int) : LatencyResult
    data object NoResponse : LatencyResult
    data object Failed : LatencyResult
}

class HiddifyLatencyTest internal constructor(
    private val context: Context,
    private val generator: HiddifyConfigUtils,
) {
    private val lock = Mutex()
    private val httpClient = OkHttpClient.Builder().followRedirects(false).build()

    suspend fun measure(config: String): LatencyResult {
        var result: LatencyResult = LatencyResult.Failed
        measureBatch(
            configs = listOf(element = config),
            onResult = { _, value -> result = value },
        )
        return result
    }

    suspend fun measureBatch(
        configs: List<String>,
        onResult: suspend (index: Int, result: LatencyResult) -> Unit,
    ) = measureBatch(
        configs = configs,
        url = "https://www.gstatic.com/generate_204",
        timeoutMillis = PROBE_TIMEOUT_MS,
        onResult = onResult,
    )

    suspend fun measureBatch(
        configs: List<String>,
        url: String,
        timeoutMillis: Long,
        onResult: suspend (index: Int, result: LatencyResult) -> Unit,
    ) {
        require(timeoutMillis in 1_000L..15_000L)
        val address = java.net.URI(url)
        require(address.scheme.equals("https", ignoreCase = true) && address.host != null &&
            address.rawUserInfo == null && address.rawFragment == null)
        require(configs.size <= MAX_BATCH_SIZE)
        require(configs.size <= 1 || configs.none { it.trimStart().startsWith(char = '{') })
        if (configs.isEmpty()) return
        probeResults(configs = configs, url = url, timeoutMillis = timeoutMillis).collect { (index, result) ->
            onResult(index, result)
        }
    }

    private fun probeResults(
        configs: List<String>,
        url: String,
        timeoutMillis: Long,
    ) = channelFlow {
        val reported = ConcurrentHashMap.newKeySet<Int>()
        suspend fun report(
            index: Int,
            result: LatencyResult,
        ) {
            if (reported.add(index)) send(element = index to result)
        }
        lock.withLock {
            try {
                check(isMainProcess())
                val probe = if (configs.size == 1) {
                    singleProbe(config = configs.single())
                } else {
                    batchProbe(configs = configs)
                }
                configs.indices.filterNot { it in probe.targets.values }.forEach {
                    report(
                        index = it,
                        result = LatencyResult.Failed,
                    )
                }
                runProbe(
                    probe = probe,
                    url = url,
                    timeoutMillis = timeoutMillis,
                    onResult = ::report,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(
                    "HiddifyLatency",
                    "Could not complete latency batch (profiles: ${configs.size}, ${failure.javaClass.simpleName})",
                )
                configs.indices.forEach {
                    report(
                        index = it,
                        result = LatencyResult.Failed,
                    )
                }
            }
        }
    }.flowOn(context = Dispatchers.IO)

    private data class Probe(
        val config: JSONObject,
        val targets: Map<String, Int>,
    )

    private fun singleProbe(config: String): Probe {
        val generated = JSONObject(generator.generateConfig(configStr = config))
        val outbounds = generated.getJSONArray("outbounds")
        val originalRoute = generated.optJSONObject("route")
        val target = originalRoute?.optString("final")?.takeIf { it.isNotBlank() }
            ?: outbounds.optJSONObject(0)?.optString("tag").orEmpty()
        require(target.isNotBlank())
        val probeOutbounds = JSONArray()
        var targetSupported = false
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.getJSONObject(index)
            val type = outbound.optString("type")
            if (outbound.optString("tag") == target && type in SUPPORTED_TYPES) targetSupported = true
            if (type in SUPPORTED_TYPES || type == "direct") probeOutbounds.put(outbound)
        }
        require(targetSupported)
        val probeConfig = JSONObject().apply {
            put("log", JSONObject().put("disabled", true))
            generated.optJSONObject("dns")?.let { put("dns", it) }
            put("outbounds", probeOutbounds)
            put("route", JSONObject().apply {
                put("final", target)
                originalRoute?.opt("default_domain_resolver")?.let { put("default_domain_resolver", it) }
            })
        }
        return Probe(
            config = probeConfig,
            targets = mapOf(pair = target to 0),
        )
    }

    private fun batchProbe(configs: List<String>): Probe {
        val outbounds = JSONArray()
        val targets = linkedMapOf<String, Int>()
        var resolver: JSONObject? = null
        for ((index, config) in configs.withIndex()) {
            val generated = runCatching {
                JSONObject(generator.generateConfig(configStr = config))
            }.getOrNull() ?: continue
            val options = generated.optJSONArray("outbounds") ?: continue
            val proxy = options.optJSONObject(0)?.takeIf { it.optString("type") in SUPPORTED_TYPES } ?: continue
            val tag = "probe-$index"
            outbounds.put(proxy.put("tag", tag))
            targets[tag] = index
            if (resolver == null) {
                val servers = generated.optJSONObject("dns")?.optJSONArray("servers")
                resolver = (0 until (servers?.length() ?: 0))
                    .mapNotNull { servers?.optJSONObject(it) }
                    .firstOrNull { it.optString("tag") == "dns-direct" }
            }
        }
        require(targets.isNotEmpty())
        return Probe(
            config = JSONObject().apply {
                put("log", JSONObject().put("disabled", true))
                put("outbounds", outbounds)
                put("dns", JSONObject().put("servers", JSONArray().put(
                    resolver ?: JSONObject().put("type", "local").put("tag", "dns-direct"),
                )))
                put("route", JSONObject().put("final", targets.keys.first()).put("default_domain_resolver", "dns-direct"))
            },
            targets = targets,
        )
    }

    private suspend fun runProbe(
        probe: Probe,
        url: String,
        timeoutMillis: Long,
        onResult: suspend (index: Int, result: LatencyResult) -> Unit,
    ) {
        val network = checkNotNull(findPhysicalNetwork())
        val dir = createTempDirectory(
            directory = context.cacheDir.toPath(),
            prefix = "lt",
        ).toFile()
        try {
            val sockets = mutableListOf<ServerSocket>()
            val ports = try {
                probe.targets.mapValues {
                    ServerSocket().also { socket ->
                        sockets.add(socket)
                        socket.bind(InetSocketAddress("127.0.0.1", 0))
                    }.localPort
                }
            } finally {
                sockets.forEach { it.close() }
            }
            val inbounds = JSONArray()
            val rules = JSONArray()
            val password = UUID.randomUUID().toString()
            for ((target, port) in ports) {
                val inbound = "http-$port"
                inbounds.put(JSONObject().put("type", "http").put("tag", inbound)
                    .put("listen", "127.0.0.1").put("listen_port", port)
                    .put("users", JSONArray().put(JSONObject().put("username", PROBE_USER).put("password", password))))
                rules.put(JSONObject().put("inbound", JSONArray().put(inbound))
                    .put("action", "route").put("outbound", target))
            }
            probe.config.put("inbounds", inbounds)
            probe.config.getJSONObject("route").put("rules", rules)
            CoreSession.open(
                directory = dir,
                temporaryDirectory = dir,
                platform = HiddifyPlatform(
                    context = context,
                    probeNetwork = network,
                ),
            ).use { core ->
                core.start(config = probe.config.toString())
                coroutineScope {
                    for ((tag, port) in ports) launch {
                        onResult(
                            probe.targets.getValue(tag),
                            measureHttps(
                                url = url,
                                port = port,
                                password = password,
                                timeoutMillis = timeoutMillis,
                            ),
                        )
                    }
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun findPhysicalNetwork(): Network? {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        return (listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks).firstOrNull {
            val capabilities = connectivity.getNetworkCapabilities(it)
            capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }

    private fun isMainProcess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName() == context.applicationInfo.processName
        } else {
            context.getSystemService(ActivityManager::class.java)?.runningAppProcesses
                ?.any { it.pid == Process.myPid() && it.processName == context.applicationInfo.processName } == true
        }

    private fun measureHttps(
        url: String,
        port: Int,
        password: String,
        timeoutMillis: Long,
    ): LatencyResult {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        val client = httpClient.newBuilder()
            .proxy(proxy)
            .proxyAuthenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) null
                else response.request.newBuilder()
                    .header("Proxy-Authorization", Credentials.basic(username = PROBE_USER, password = password))
                    .build()
            }
            .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .build()
        val started = SystemClock.elapsedRealtime()
        return try {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                val elapsed = SystemClock.elapsedRealtime() - started
                if (response.code in 200..399 && elapsed <= timeoutMillis) {
                    LatencyResult.Reachable(milliseconds = elapsed.toInt().coerceAtLeast(minimumValue = 1))
                } else {
                    LatencyResult.NoResponse
                }
            }
        } catch (_: java.io.IOException) {
            LatencyResult.NoResponse
        }
    }

    companion object {
        const val MAX_BATCH_SIZE = 10
        private const val PROBE_USER = "probe"
        private const val PROBE_TIMEOUT_MS = 3_000L
        private val SUPPORTED_TYPES = setOf(
            HiddifyPrefs.VLESS_START_CONFIG,
            HiddifyPrefs.TROJAN_START_CONFIG,
            "shadowsocks",
            HiddifyPrefs.HYSTERIA2_START_CONFIG,
        )
    }
}
