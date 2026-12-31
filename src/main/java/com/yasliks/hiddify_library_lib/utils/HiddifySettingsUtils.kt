package com.yasliks.hiddify_library_lib.utils

import android.content.Context
import android.util.AtomicFile
import androidx.core.content.edit
import com.yasliks.hiddify_library_lib.model.DnsOptions
import com.yasliks.hiddify_library_lib.model.DnsStrategy
import com.yasliks.hiddify_library_lib.model.LanProxyCredentials
import com.yasliks.hiddify_library_lib.model.RoutingRule
import com.yasliks.hiddify_library_lib.model.RoutingRegion
import com.yasliks.hiddify_library_lib.model.TunnelIpMode
import com.yasliks.hiddify_library_lib.model.TunStack
import com.yasliks.hiddify_library_lib.model.ProxyOptions
import com.yasliks.hiddify_library_lib.model.TlsFragmentation
import com.yasliks.hiddify_library_lib.model.TlsPadding
import com.yasliks.hiddify_library_lib.model.BuiltInRoutingRule
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.Base64
import org.json.JSONObject
import org.json.JSONArray

/**
 * Utility class to manage and observe VPN user settings.
 * Saves preferences locally via SharedPreferences and exposes them as [StateFlow]
 * for reactive UI updates in Jetpack Compose or ViewModels.
 */
class HiddifySettingsUtils(private val context: Context) {

    internal fun snapshot(subscriptionRules: List<RoutingRule> = emptyList()): JSONObject = JSONObject().apply {
        put(HiddifyPrefs.KEY_DNS_SERVER, dnsServer.value)
        put(DNS_OPTIONS, dnsOptions.value.toJson())
        put(ROUTING_RULES, (subscriptionRules + routingRules.value).toRoutingRulesJson())
        put(ROUTING_ORDER, JSONArray(subscriptionRules.map { it.id } + routingOrder.value))
        put(DIRECT_DOMAINS_ENABLED, directDomainsEnabled.value)
        put(ANDROID_SERVICES, androidServices.value)
        put(ROUTING_REGION, routingRegion.value.code)
        put(BYPASS_REGION, bypassRegion.value)
        put(HiddifyPrefs.KEY_MTU, mtu.value)
        put(HiddifyPrefs.KEY_ENABLE_IPV6, enableIPv6.value)
        put(TUNNEL_IP_MODE, tunnelIpMode.value.name)
        put(HiddifyPrefs.KEY_BYPASS_LAN, bypassLan.value)
        put(HiddifyPrefs.KEY_LOG_LEVEL, logLevel.value)
        put(HiddifyPrefs.KEY_STRICT_ROUTE, strictRoute.value)
        put(TUN_STACK, tunStack.value.name)
        put(PROXY_OPTIONS, proxyOptions.value.toJson())
        put(EXCLUDED_ROUTES, excludedRoutes.value)
        put(PROXY_ONLY, proxyOnly.value)
        put(TLS_FRAGMENTATION, tlsFragmentation.value.toJson())
        put(MIXED_CASE_SNI, mixedCaseSni.value)
        put(TLS_PADDING, tlsPadding.value.toJson())
        put(HiddifyPrefs.KEY_ENABLE_MUX, enableMux.value)
        put(HiddifyPrefs.KEY_ENABLE_LOCAL_PROXY, enableLocalProxy.value)
        put(HiddifyPrefs.KEY_ENABLE_ADBLOCK, enableAdBlock.value)
        put(HiddifyPrefs.KEY_CUSTOM_DIRECT_DOMAINS, customDirectDomains.value)
        put(HiddifyPrefs.KEY_ENABLE_FAKE_IP, enableFakeIp.value)
        put(RESOLVE_DESTINATION, resolveDestination.value)
    }

    internal fun applySnapshot(snapshot: JSONObject) {
        _dnsServer.value = DnsServerAddress.normalize(input = snapshot.getString(HiddifyPrefs.KEY_DNS_SERVER))
            ?: HiddifyPrefs.DEFAULT_DNS
        _dnsOptions.value = readDnsOptions(
            json = snapshot.optJSONObject(DNS_OPTIONS),
            legacyAddress = _dnsServer.value,
        )
        _routingRules.value = snapshot.optJSONArray(ROUTING_RULES)?.toRoutingRules().orEmpty()
        _routingOrder.value = snapshot.optJSONArray(ROUTING_ORDER).readRoutingOrder()
        _directDomainsEnabled.value = snapshot.optBoolean(DIRECT_DOMAINS_ENABLED, true)
        _androidServices.value = snapshot.optBoolean(ANDROID_SERVICES, false)
        _routingRegion.value = readRoutingRegion(code = snapshot.optString(ROUTING_REGION))
        _bypassRegion.value = snapshot.optBoolean(BYPASS_REGION, true)
        _mtu.value = snapshot.getInt(HiddifyPrefs.KEY_MTU)
        applyTunnelIpMode(mode = readTunnelIpMode(
            name = snapshot.optString(TUNNEL_IP_MODE),
            legacyIpv6 = snapshot.optBoolean(HiddifyPrefs.KEY_ENABLE_IPV6, true),
        ))
        _bypassLan.value = snapshot.getBoolean(HiddifyPrefs.KEY_BYPASS_LAN)
        _logLevel.value = snapshot.getString(HiddifyPrefs.KEY_LOG_LEVEL)
        _strictRoute.value = snapshot.getBoolean(HiddifyPrefs.KEY_STRICT_ROUTE)
        _tunStack.value = readTunStack(name = snapshot.optString(TUN_STACK))
        _proxyOptions.value = readProxyOptions(json = snapshot.optJSONObject(PROXY_OPTIONS))
        _excludedRoutes.value = snapshot.optString(EXCLUDED_ROUTES)
        _proxyOnly.value = snapshot.optBoolean(PROXY_ONLY, false)
        _tlsFragmentation.value = readTlsFragmentation(json = snapshot.optJSONObject(TLS_FRAGMENTATION))
        _mixedCaseSni.value = snapshot.optBoolean(MIXED_CASE_SNI, false)
        _tlsPadding.value = readTlsPadding(json = snapshot.optJSONObject(TLS_PADDING))
        _enableMux.value = snapshot.getBoolean(HiddifyPrefs.KEY_ENABLE_MUX)
        _enableLocalProxy.value = snapshot.getBoolean(HiddifyPrefs.KEY_ENABLE_LOCAL_PROXY)
        _enableAdBlock.value = snapshot.getBoolean(HiddifyPrefs.KEY_ENABLE_ADBLOCK)
        _customDirectDomains.value = snapshot.getString(HiddifyPrefs.KEY_CUSTOM_DIRECT_DOMAINS)
        _enableFakeIp.value = snapshot.getBoolean(HiddifyPrefs.KEY_ENABLE_FAKE_IP)
        _resolveDestination.value = snapshot.optBoolean(RESOLVE_DESTINATION, false)
    }

    suspend fun getLanProxyCredentials(): LanProxyCredentials = withContext(context = Dispatchers.IO) {
        readOrCreateLanProxyCredentials()
    }

    @Synchronized
    internal fun readOrCreateLanProxyCredentials(): LanProxyCredentials {
        val directory = context.noBackupFilesDir
        val credentials = AtomicFile(File(directory, "hiddify-lan-proxy-password"))
        // The UI and the VPN service can read these credentials from different processes.
        return RandomAccessFile(File(directory, "hiddify-lan-proxy.lock"), "rw").use { lockFile ->
            lockFile.channel.lock().use {
                val password = try {
                    credentials.readFully().decodeToString().also { check(it.isNotBlank()) }
                } catch (_: FileNotFoundException) {
                    val bytes = ByteArray(size = 24).also { SecureRandom().nextBytes(it) }
                    val generated = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
                    val output = credentials.startWrite()
                    try {
                        output.write(generated.encodeToByteArray())
                        credentials.finishWrite(output)
                    } catch (error: Throwable) {
                        credentials.failWrite(output)
                        throw error
                    }
                    generated
                }
                LanProxyCredentials(
                    username = "hiddify",
                    password = password,
                )
            }
        }
    }

    private val prefs = context.getSharedPreferences(
        HiddifyPrefs.SETTINGS_PREFS_NAME,
        Context.MODE_PRIVATE,
    )

    private val _routingRules = MutableStateFlow(
        prefs.getString(ROUTING_RULES, null)?.let { stored ->
            runCatching { JSONArray(stored).toRoutingRules() }.getOrNull()
        }.orEmpty(),
    )
    val routingRules = _routingRules.asStateFlow()

    private val _routingOrder = MutableStateFlow(
        prefs.getString(ROUTING_ORDER, null)?.let { stored ->
            runCatching { JSONArray(stored).readRoutingOrder() }.getOrNull()
        }.orEmpty(),
    )
    val routingOrder = _routingOrder.asStateFlow()

    private val _directDomainsEnabled = MutableStateFlow(prefs.getBoolean(DIRECT_DOMAINS_ENABLED, true))
    val directDomainsEnabled = _directDomainsEnabled.asStateFlow()

    fun setDirectDomainsEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(DIRECT_DOMAINS_ENABLED, enabled) }
        _directDomainsEnabled.value = enabled
    }

    private val _androidServices = MutableStateFlow(prefs.getBoolean(ANDROID_SERVICES, false))
    val androidServices = _androidServices.asStateFlow()

    fun setAndroidServices(enabled: Boolean) {
        prefs.edit { putBoolean(ANDROID_SERVICES, enabled) }
        _androidServices.value = enabled
    }

    private val _routingRegion = MutableStateFlow(readRoutingRegion(code = prefs.getString(ROUTING_REGION, null)))
    val routingRegion = _routingRegion.asStateFlow()
    private val _bypassRegion = MutableStateFlow(prefs.getBoolean(BYPASS_REGION, true))
    val bypassRegion = _bypassRegion.asStateFlow()

    fun setRoutingRegion(region: RoutingRegion) {
        prefs.edit { putString(ROUTING_REGION, region.code) }
        _routingRegion.value = region
    }

    fun setBypassRegion(enabled: Boolean) {
        prefs.edit { putBoolean(BYPASS_REGION, enabled) }
        _bypassRegion.value = enabled
    }

    private fun readRoutingRegion(code: String?): RoutingRegion =
        RoutingRegion.entries.firstOrNull { it.code == code } ?: RoutingRegion.NONE

    fun orderedRoutingIds(): List<String> {
        val defaults = routingRules.value.map { it.id } + BuiltInRoutingRule.entries.map { it.id }
        val current = defaults.toSet()
        return (routingOrder.value.filter { it in current } + defaults).distinct()
    }

    @Synchronized
    fun moveRoutingRule(
        id: String,
        earlier: Boolean,
    ) {
        val order = orderedRoutingIds().toMutableList()
        val visible = order.indices.filter {
            when (order[it]) {
                BuiltInRoutingRule.DIRECT_DOMAINS.id -> customDirectDomains.value.isNotBlank()
                BuiltInRoutingRule.BYPASS_REGION.id -> routingRegion.value != RoutingRegion.NONE
                else -> true
            }
        }
        val position = visible.indexOfFirst { order[it] == id }
        val target = position + if (earlier) -1 else 1
        if (position !in visible.indices || target !in visible.indices) return
        val fromIndex = visible[position]
        val toIndex = visible[target]
        order.removeAt(fromIndex)
        order.add(index = toIndex, element = id)
        prefs.edit { putString(ROUTING_ORDER, JSONArray(order).toString()) }
        _routingOrder.value = order
    }

    private fun JSONArray?.readRoutingOrder(): List<String> =
        if (this == null) emptyList() else List(size = length(), init = ::getString)

    @Synchronized
    fun updateRoutingRules(transform: (List<RoutingRule>) -> List<RoutingRule>): Boolean {
        val updated = transform(_routingRules.value).map { rule ->
            val normalized = RoutingRuleValue.normalize(
                match = rule.match,
                input = rule.value,
            ) ?: return false
            rule.copy(value = normalized)
        }
        if (updated.any { it.id.isBlank() || BuiltInRoutingRule.entries.any { entry -> entry.id == it.id } } ||
            updated.distinctBy { it.id }.size != updated.size
        ) return false
        if (updated == _routingRules.value) return true
        prefs.edit { putString(ROUTING_RULES, updated.toRoutingRulesJson().toString()) }
        _routingRules.value = updated
        return true
    }

    /**
     * Custom DNS server address.
     * Overrides the default DNS used by the core (e.g., 8.8.8.8, 1.1.1.1).
     */
    private val _dnsServer = MutableStateFlow(
        prefs.getString(HiddifyPrefs.KEY_DNS_SERVER, null)
            ?.let { DnsServerAddress.normalize(input = it) }
            ?: HiddifyPrefs.DEFAULT_DNS,
    )
    val dnsServer = _dnsServer.asStateFlow()
    private val _dnsOptions = MutableStateFlow(
        readDnsOptions(
            json = prefs.getString(DNS_OPTIONS, null)?.let { runCatching { JSONObject(it) }.getOrNull() },
            legacyAddress = _dnsServer.value,
        ),
    )
    val dnsOptions = _dnsOptions.asStateFlow()

    fun setDnsOptions(options: DnsOptions): Boolean {
        val remote = DnsEndpoint.normalize(input = options.remote) ?: return false
        val direct = DnsEndpoint.normalize(input = options.direct) ?: return false
        val normalized = options.copy(
            remote = remote,
            direct = direct,
        )
        prefs.edit { putString(DNS_OPTIONS, normalized.toJson().toString()) }
        _dnsOptions.value = normalized
        return true
    }

    private fun readDnsOptions(
        json: JSONObject?,
        legacyAddress: String,
    ): DnsOptions {
        val host = if (':' in legacyAddress) "[$legacyAddress]" else legacyAddress
        return DnsOptions(
            remote = json?.optString("remote")?.let { DnsEndpoint.normalize(input = it) }
                ?: "https://$host/dns-query",
            direct = json?.optString("direct")?.let { DnsEndpoint.normalize(input = it) }
                ?: "udp://$host",
            remoteStrategy = readDnsStrategy(value = json?.optString("remoteStrategy")),
            directStrategy = readDnsStrategy(value = json?.optString("directStrategy")),
        )
    }

    private fun readDnsStrategy(value: String?): DnsStrategy =
        DnsStrategy.entries.firstOrNull { it.name == value } ?: DnsStrategy.IPV4_ONLY

    private fun DnsOptions.toJson() = JSONObject().apply {
        put("remote", remote)
        put("direct", direct)
        put("remoteStrategy", remoteStrategy.name)
        put("directStrategy", directStrategy.name)
    }


    fun setDnsServer(dns: String) {
        val address = DnsServerAddress.normalize(input = dns) ?: return
        prefs.edit { putString(HiddifyPrefs.KEY_DNS_SERVER, address) }
        _dnsServer.value = address
        setDnsOptions(options = readDnsOptions(json = null, legacyAddress = address))
    }

    /**
     * Maximum Transmission Unit (MTU) size.
     * Defines the maximum packet size for the TUN interface.
     */
    private val _mtu = MutableStateFlow(
        prefs.getInt(HiddifyPrefs.KEY_MTU, HiddifyPrefs.DEFAULT_MTU)
    )
    val mtu = _mtu.asStateFlow()

    fun setMtu(mtuValue: Int) {
        prefs.edit { putInt(HiddifyPrefs.KEY_MTU, mtuValue) }
        _mtu.value = mtuValue
    }

    /**
     * Toggles IPv6 routing support.
     * When disabled, prevents IPv6 address leaks by forcing traffic over IPv4.
     */
    private val _tunnelIpMode = MutableStateFlow(readTunnelIpMode(
        name = prefs.getString(TUNNEL_IP_MODE, null),
        legacyIpv6 = prefs.getBoolean(HiddifyPrefs.KEY_ENABLE_IPV6, true),
    ))
    val tunnelIpMode = _tunnelIpMode.asStateFlow()
    private val _enableIPv6 = MutableStateFlow(tunnelIpMode.value.ipv6)
    val enableIPv6 = _enableIPv6.asStateFlow()

    fun setEnableIPv6(enable: Boolean) {
        setTunnelIpMode(mode = if (enable) TunnelIpMode.PREFER_IPV4 else TunnelIpMode.IPV4_ONLY)
    }

    fun setTunnelIpMode(mode: TunnelIpMode) {
        prefs.edit {
            putBoolean(HiddifyPrefs.KEY_ENABLE_IPV6, mode.ipv6)
            putString(TUNNEL_IP_MODE, mode.name)
        }
        applyTunnelIpMode(mode = mode)
    }

    private fun applyTunnelIpMode(mode: TunnelIpMode) {
        _tunnelIpMode.value = mode
        _enableIPv6.value = mode.ipv6
    }

    private fun readTunnelIpMode(
        name: String?,
        legacyIpv6: Boolean,
    ): TunnelIpMode = TunnelIpMode.entries.firstOrNull { it.name == name }
        ?: if (legacyIpv6) TunnelIpMode.PREFER_IPV4 else TunnelIpMode.IPV4_ONLY

    /**
     * Bypass Local Area Network.
     * When enabled, allows the device to communicate directly with local IP addresses
     * (e.g., printers, smart home) instead of routing them through the VPN.
     */
    private val _bypassLan = MutableStateFlow(
        prefs.getBoolean(HiddifyPrefs.KEY_BYPASS_LAN, true)
    )
    val bypassLan = _bypassLan.asStateFlow()

    fun setBypassLan(bypass: Boolean) {
        prefs.edit { putBoolean(HiddifyPrefs.KEY_BYPASS_LAN, bypass) }
        _bypassLan.value = bypass
    }

    /**
     * Core logging level.
     * Used for debugging or battery saving. Values: trace, debug, info, warn, error, fatal.
     */
    private val _logLevel = MutableStateFlow(
        prefs.getString(HiddifyPrefs.KEY_LOG_LEVEL, HiddifyPrefs.DEFAULT_LOG_LEVEL) ?: HiddifyPrefs.DEFAULT_LOG_LEVEL
    )
    val logLevel = _logLevel.asStateFlow()

    fun setLogLevel(level: String) {
        prefs.edit { putString(HiddifyPrefs.KEY_LOG_LEVEL, level) }
        _logLevel.value = level
    }

    /**
     * Strict Route mode.
     * Prevents traffic leaks when the network interface changes (e.g., from Wi-Fi to Cellular).
     */
    private val _strictRoute = MutableStateFlow(
        prefs.getBoolean(HiddifyPrefs.KEY_STRICT_ROUTE, true)
    )
    val strictRoute = _strictRoute.asStateFlow()
    private val _tunStack = MutableStateFlow(readTunStack(name = prefs.getString(TUN_STACK, null)))
    val tunStack = _tunStack.asStateFlow()
    private val _proxyOptions = MutableStateFlow(readProxyOptions(
        json = prefs.getString(PROXY_OPTIONS, null)?.let { runCatching { JSONObject(it) }.getOrNull() },
    ))
    val proxyOptions = _proxyOptions.asStateFlow()
    private val _excludedRoutes = MutableStateFlow(prefs.getString(EXCLUDED_ROUTES, "").orEmpty())
    val excludedRoutes = _excludedRoutes.asStateFlow()
    private val _proxyOnly = MutableStateFlow(prefs.getBoolean(PROXY_ONLY, false))
    val proxyOnly = _proxyOnly.asStateFlow()
    private val _tlsFragmentation = MutableStateFlow(readTlsFragmentation(
        json = prefs.getString(TLS_FRAGMENTATION, null)?.let { runCatching { JSONObject(it) }.getOrNull() },
    ))
    val tlsFragmentation = _tlsFragmentation.asStateFlow()
    private val _mixedCaseSni = MutableStateFlow(prefs.getBoolean(MIXED_CASE_SNI, false))
    val mixedCaseSni = _mixedCaseSni.asStateFlow()
    private val _tlsPadding = MutableStateFlow(readTlsPadding(
        json = prefs.getString(TLS_PADDING, null)?.let { runCatching { JSONObject(it) }.getOrNull() },
    ))
    val tlsPadding = _tlsPadding.asStateFlow()

    fun setTlsPadding(settings: TlsPadding) {
        prefs.edit { putString(TLS_PADDING, settings.toJson().toString()) }
        _tlsPadding.value = settings
    }

    private fun readTlsPadding(json: JSONObject?) = TlsPadding(
        enabled = json?.optBoolean("enabled") == true,
        size = json?.readRange(key = "size", allowed = 1..16000) ?: 1..1500,
    )

    private fun TlsPadding.toJson() = JSONObject().apply {
        put("enabled", enabled)
        put("size", JSONArray().put(size.first).put(size.last))
    }

    fun setMixedCaseSni(enabled: Boolean) {
        prefs.edit { putBoolean(MIXED_CASE_SNI, enabled) }
        _mixedCaseSni.value = enabled
    }

    fun setTlsFragmentation(settings: TlsFragmentation) {
        prefs.edit { putString(TLS_FRAGMENTATION, settings.toJson().toString()) }
        _tlsFragmentation.value = settings
    }

    private fun readTlsFragmentation(json: JSONObject?): TlsFragmentation = TlsFragmentation(
        enabled = json?.optBoolean("enabled") == true,
        lastWrite = json?.optInt("lastWrite")?.takeIf { it in 0..5 } ?: 0,
        size = json?.readRange(key = "size", allowed = 1..1500) ?: 10..30,
        delayMs = json?.readRange(key = "delayMs", allowed = 0..100) ?: 2..8,
    )

    private fun JSONObject.readRange(
        key: String,
        allowed: IntRange,
    ): IntRange? {
        val bounds = optJSONArray(key) ?: return null
        val start = bounds.optInt(0, -1)
        val end = bounds.optInt(1, -1)
        return if (start in allowed && end in start..allowed.last) start..end else null
    }

    private fun TlsFragmentation.toJson() = JSONObject().apply {
        put("enabled", enabled)
        put("lastWrite", lastWrite)
        put("size", JSONArray().put(size.first).put(size.last))
        put("delayMs", JSONArray().put(delayMs.first).put(delayMs.last))
    }

    fun setProxyOnly(enabled: Boolean) {
        prefs.edit { putBoolean(PROXY_ONLY, enabled) }
        _proxyOnly.value = enabled
    }

    fun setProxyOptions(options: ProxyOptions) {
        require(options.isValid) { "Proxy ports must be distinct and between 1024 and 65535." }
        prefs.edit { putString(PROXY_OPTIONS, options.toJson().toString()) }
        _proxyOptions.value = options
    }

    fun setExcludedRoutes(value: String) {
        prefs.edit { putString(EXCLUDED_ROUTES, value) }
        _excludedRoutes.value = value
    }

    private fun readProxyOptions(json: JSONObject?): ProxyOptions {
        val defaults = ProxyOptions()
        if (json == null) return defaults
        return ProxyOptions(
            localEnabled = json.optBoolean("localEnabled"),
            requireLocalPassword = json.optBoolean("requireLocalPassword"),
            localPort = json.optInt("localPort", defaults.localPort),
            lanPort = json.optInt("lanPort", defaults.lanPort),
            localHttpPort = if (json.has("localHttpPort")) json.optInt("localHttpPort") else null,
            lanHttpPort = if (json.has("lanHttpPort")) json.optInt("lanHttpPort") else null,
        ).takeIf { it.isValid } ?: defaults
    }

    private fun ProxyOptions.toJson() = JSONObject().apply {
        put("localEnabled", localEnabled)
        put("requireLocalPassword", requireLocalPassword)
        put("localPort", localPort)
        put("lanPort", lanPort)
        localHttpPort?.let { put("localHttpPort", it) }
        lanHttpPort?.let { put("lanHttpPort", it) }
    }

    fun setTunStack(stack: TunStack) {
        prefs.edit { putString(TUN_STACK, stack.name) }
        _tunStack.value = stack
    }

    private fun readTunStack(name: String?): TunStack =
        TunStack.entries.firstOrNull { it.name == name } ?: TunStack.GVISOR

    fun setStrictRoute(enable: Boolean) {
        prefs.edit { putBoolean(HiddifyPrefs.KEY_STRICT_ROUTE, enable) }
        _strictRoute.value = enable
    }

    /**
     * Multiplexing (Mux).
     * Combines multiple TCP connections into a single proxy connection.
     * Reduces connection setup latency and saves battery, but may reduce peak throughput.
     */
    private val _enableMux = MutableStateFlow(
        prefs.getBoolean(HiddifyPrefs.KEY_ENABLE_MUX, false)
    )
    val enableMux = _enableMux.asStateFlow()

    fun setEnableMux(enable: Boolean) {
        prefs.edit { putBoolean(HiddifyPrefs.KEY_ENABLE_MUX, enable) }
        _enableMux.value = enable
    }

    /**
     * Local Proxy (LAN Share).
     * Opens an HTTP/SOCKS5 proxy port (default: 10808) on the device,
     * allowing other devices on the same Wi-Fi network to route their traffic through this VPN.
     */
    private val _enableLocalProxy = MutableStateFlow(
        prefs.getBoolean(HiddifyPrefs.KEY_ENABLE_LOCAL_PROXY, false)
    )
    val enableLocalProxy = _enableLocalProxy.asStateFlow()

    fun setEnableLocalProxy(enable: Boolean) {
        prefs.edit { putBoolean(HiddifyPrefs.KEY_ENABLE_LOCAL_PROXY, enable) }
        _enableLocalProxy.value = enable
    }

    /**
     * AdBlock via geosite.
     * Blocks ads and trackers directly at the DNS level using core geosite capabilities.
     */
    private val _enableAdBlock = MutableStateFlow(
        prefs.getBoolean(HiddifyPrefs.KEY_ENABLE_ADBLOCK, false)
    )
    val enableAdBlock = _enableAdBlock.asStateFlow()

    fun setEnableAdBlock(enable: Boolean) {
        prefs.edit { putBoolean(HiddifyPrefs.KEY_ENABLE_ADBLOCK, enable) }
        _enableAdBlock.value = enable
    }

    /**
     * Custom split tunneling domains.
     * A comma-separated list of domains that will always bypass the VPN (direct routing).
     */
    private val _customDirectDomains = MutableStateFlow(
        prefs.getString(HiddifyPrefs.KEY_CUSTOM_DIRECT_DOMAINS, "") ?: ""
    )
    val customDirectDomains = _customDirectDomains.asStateFlow()

    fun setCustomDirectDomains(domains: String) {
        prefs.edit { putString(HiddifyPrefs.KEY_CUSTOM_DIRECT_DOMAINS, domains) }
        _customDirectDomains.value = domains
    }

    /**
     * Fake IP mode.
     * Accelerates DNS resolution by returning a dummy IP instantly and resolving the actual
     * address on the remote proxy server. Highly improves browsing speed.
     */
    private val _enableFakeIp = MutableStateFlow(
        prefs.getBoolean(HiddifyPrefs.KEY_ENABLE_FAKE_IP, false)
    )
    val enableFakeIp = _enableFakeIp.asStateFlow()

    fun setEnableFakeIp(enable: Boolean) {
        prefs.edit { putBoolean(HiddifyPrefs.KEY_ENABLE_FAKE_IP, enable) }
        _enableFakeIp.value = enable
    }
    private val _resolveDestination = MutableStateFlow(prefs.getBoolean(RESOLVE_DESTINATION, false))
    val resolveDestination = _resolveDestination.asStateFlow()

    fun setResolveDestination(enable: Boolean) {
        prefs.edit { putBoolean(RESOLVE_DESTINATION, enable) }
        _resolveDestination.value = enable
    }

    private companion object {
        const val RESOLVE_DESTINATION = "resolve_destination"
        const val DNS_OPTIONS = "dns_options"
        const val ROUTING_RULES = "routing_rules"
        const val ROUTING_ORDER = "routing_order"
        const val DIRECT_DOMAINS_ENABLED = "direct_domains_enabled"
        const val ANDROID_SERVICES = "android_services"
        const val ROUTING_REGION = "routing_region"
        const val BYPASS_REGION = "bypass_region"
        const val TUNNEL_IP_MODE = "tunnel_ip_mode"
        const val TUN_STACK = "tun_stack"
        const val PROXY_OPTIONS = "proxy_options"
        const val PROXY_ONLY = "proxy_only"
        const val TLS_FRAGMENTATION = "tls_fragmentation"
        const val MIXED_CASE_SNI = "tls_mixed_case_sni"
        private const val EXCLUDED_ROUTES = "excluded_routes"
        const val TLS_PADDING = "tls_padding"
    }

}
