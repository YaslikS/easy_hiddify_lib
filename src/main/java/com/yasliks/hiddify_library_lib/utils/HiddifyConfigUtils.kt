package com.yasliks.hiddify_library_lib.utils

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.core.net.toUri
import com.yasliks.easy_hiddify_lib.R
import com.yasliks.hiddify_library_lib.EasyHiddify
import com.yasliks.hiddify_library_lib.model.BuiltInRoutingRule
import com.yasliks.hiddify_library_lib.model.BalancerStrategy
import com.yasliks.hiddify_library_lib.model.TunnelIpMode
import com.yasliks.hiddify_library_lib.model.RoutingAction
import com.yasliks.hiddify_library_lib.model.RoutingMatch
import com.yasliks.hiddify_library_lib.model.RoutingRegion
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs.HY2_START_CONFIG
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs.HYSTERIA2_START_CONFIG
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs.SHADOWSOCKS_START_CONFIG
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs.TROJAN_START_CONFIG
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs.VLESS_START_CONFIG
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

class HiddifyConfigUtils(private val context: Context) {

    private val sdk get() = EasyHiddify.instance

    internal fun generateSubscriptionConfig(
        config: String,
        alternatives: List<String>,
        balancerStrategy: BalancerStrategy?,
    ): String? {
        if (alternatives.isEmpty() || config.trimStart().startsWith(char = '{')) return null
        val base = JSONObject(generateConfig(configStr = config))
        val outbounds = base.optJSONArray("outbounds") ?: return null
        val primary = outbounds.getJSONObject(0)
        val candidates = listOf(element = primary) + alternatives.distinct()
            .filterNot { it == config || it.trimStart().startsWith(char = '{') }
            .mapNotNull { link ->
                JSONObject(generateConfig(configStr = link)).optJSONArray("outbounds")?.optJSONObject(0)
            }
        if (candidates.size < 2) return null
        val tags = JSONArray()
        val group = JSONObject().apply {
            put("type", if (balancerStrategy != null) "balancer" else "urltest")
            put("tag", "proxy")
            put("outbounds", tags)
            if (balancerStrategy != null) {
                put("strategy", balancerStrategy.configValue)
                put("delay_acceptable_ratio", 2)
            } else {
                put("interval", "3m")
                put("tolerance", 50)
            }
            put("interrupt_exist_connections", false)
        }
        outbounds.put(0, group)
        candidates.forEachIndexed { index, candidate ->
            val tag = "subscription-$index"
            tags.put(tag)
            outbounds.put(candidate.put("tag", tag))
        }
        base.put("route", buildRouteObject(serverHosts = candidates.map { it.optString("server") }))
        return base.toString()
    }

    /**
     * Main entry point to parse a raw configuration string.
     *
     * @param configStr The VPN configuration string in URI format or raw Sing-box JSON.
     * @return A complete, formatted Sing-box JSON configuration string.
     */
    fun generateConfig(configStr: String): String {
        val trimmed = configStr.trim()
        sdk.logger.append(2, "[CONFIG] Generating config from string input...")

        // Return immediately if it's already a raw JSON config
        if (trimmed.startsWith("{")) {
            sdk.logger.append(2, "[CONFIG] Raw JSON config detected")
            return trimmed
        }

        try {
            val uri = trimmed.toUri()
            sdk.logger.append(2, "[CONFIG] Protocol scheme detected: ${uri.scheme}")
            return when (uri.scheme?.lowercase()) {
                VLESS_START_CONFIG -> generateVless(uri)
                SHADOWSOCKS_START_CONFIG -> generateShadowsocks(uri)
                TROJAN_START_CONFIG -> generateTrojan(uri)
                HYSTERIA2_START_CONFIG, HY2_START_CONFIG -> generateHysteria2(uri)
                else -> {
                    val err = context.getString(R.string.unsupported_protocol, uri.scheme)
                    sdk.logger.append(4, "[CONFIG ERROR] $err")
                    throw Exception(err)
                }
            }
        } catch (e: Exception) {
            val errMessage = e.message ?: "Unknown config parsing error"
            sdk.logger.append(4, "[CONFIG ERROR] $errMessage")
            return JSONObject().put(context.getString(R.string.error), errMessage).toString()
        }
    }

    /**
     * Generates a Sing-box JSON configuration for VLESS protocol.
     */
    private fun generateVless(uri: Uri): String {
        val uuid = uri.userInfo ?: ""
        val host = uri.host ?: ""
        val port = if (uri.port > 0) uri.port else 443
        val security = uri.getQueryParameter("security") ?: "none"
        val sni = uri.getQueryParameter("sni") ?: ""
        val fp = uri.getQueryParameter("fp") ?: "chrome"
        val flow = uri.getQueryParameter("flow") ?: ""
        val type = uri.getQueryParameter("type") ?: uri.getQueryParameter("transport") ?: "tcp"
        val path = uri.getQueryParameter("path") ?: ""
        val hostHeader = uri.getQueryParameter("host") ?: uri.getQueryParameter("authority") ?: ""
        val serviceName =
            uri.getQueryParameter("serviceName") ?: uri.getQueryParameter("service_name") ?: ""
        val pbk = uri.getQueryParameter("pbk") ?: ""
        val sid = uri.getQueryParameter("sid") ?: ""

        val root = JSONObject()
        root.put("log", buildLogObject())
        root.put("dns", buildDnsObject())
        root.put("inbounds", buildInboundsObject())

        val outbounds = JSONArray()
        val proxy = JSONObject().apply {
            put("type", VLESS_START_CONFIG)
            put("tag", "proxy")
            put(HiddifyPrefs.SERVER, host)
            put("server_port", port)
            put("uuid", uuid)
            put("packet_encoding", "xudp")

            if (flow.isNotEmpty() && (type == "tcp" || type.isEmpty())) {
                put("flow", flow)
            }

            if (sdk.settings.enableMux.value) {
                put("multiplex", JSONObject().apply {
                    put("enabled", true)
                    put("protocol", "h2mux")
                    put("max_connections", 4)
                })
            }

            if (security == "reality" || security == "tls" || security == "xtls") {
                val tls = JSONObject().apply {
                    put("enabled", true)
                    val serverName = if (sni.isNotEmpty()) sni else host
                    put("server_name", serverName)

                    put("utls", JSONObject().apply {
                        put("enabled", true)
                        put("fingerprint", if (fp.isNotEmpty()) fp else "chrome")
                    })

                    if (security == "reality") {
                        put("reality", JSONObject().apply {
                            put("enabled", true)
                            put("public_key", pbk)
                            put("short_id", sid)
                        })
                    }
                }
                put("tls", tls)
            }

            when (type.lowercase()) {
                "grpc" -> {
                    put("transport", JSONObject().apply {
                        put("type", "grpc")
                        if (serviceName.isNotEmpty()) put("service_name", serviceName)
                    })
                }

                "ws" -> {
                    put("transport", JSONObject().apply {
                        put("type", "ws")
                        if (path.isNotEmpty()) put("path", path)
                        if (hostHeader.isNotEmpty()) put(
                            "headers",
                            JSONObject().put("Host", hostHeader)
                        )
                    })
                }

                "httpupgrade" -> {
                    put("transport", JSONObject().apply {
                        put("type", "httpupgrade")
                        if (path.isNotEmpty()) put("path", path)
                        if (hostHeader.isNotEmpty()) put("host", hostHeader)
                    })
                }
            }
        }

        buildOutbounds(outbounds, proxy)
        root.put("outbounds", outbounds)
        root.put("route", buildRouteObject(host))

        return root.toString(2)
    }

    /**
     * Generates a Sing-box JSON configuration for Trojan protocol.
     */
    private fun generateTrojan(uri: Uri): String {
        val password = uri.userInfo ?: ""
        val host = uri.host ?: ""
        val port = if (uri.port > 0) uri.port else 443
        val security = uri.getQueryParameter("security") ?: "tls"
        val sni = uri.getQueryParameter("sni") ?: ""
        val fp = uri.getQueryParameter("fp") ?: "chrome"
        val pbk = uri.getQueryParameter("pbk") ?: ""
        val sid = uri.getQueryParameter("sid") ?: ""
        val type = uri.getQueryParameter("type") ?: "tcp"
        val path = uri.getQueryParameter("path") ?: ""
        val hostHeader = uri.getQueryParameter("host") ?: ""
        val serviceName = uri.getQueryParameter("serviceName") ?: ""

        val root = JSONObject()
        root.put("log", buildLogObject())
        root.put("dns", buildDnsObject())
        root.put("inbounds", buildInboundsObject())

        val outbounds = JSONArray()
        val proxy = JSONObject().apply {
            put("type", "trojan")
            put("tag", "proxy")
            put("server", host)
            put("server_port", port)
            put("password", password)

            if (sdk.settings.enableMux.value) {
                put("multiplex", JSONObject().apply {
                    put("enabled", true)
                    put("protocol", "h2mux")
                    put("max_connections", 4)
                })
            }

            val serverName = if (sni.isNotEmpty()) sni else host

            if (security == "reality" || security == "tls" || security == "xtls" || security.isEmpty()) {
                val tls = JSONObject().apply {
                    put("enabled", true)
                    put("server_name", serverName)
                    put("utls", JSONObject().apply {
                        put("enabled", true)
                        put("fingerprint", if (fp.isNotEmpty()) fp else "chrome")
                    })
                    if (security == "reality") {
                        put("reality", JSONObject().apply {
                            put("enabled", true)
                            put("public_key", pbk)
                            put("short_id", sid)
                        })
                    }
                }
                put("tls", tls)
            }

            if (type == "ws") {
                put("transport", JSONObject().apply {
                    put("type", "ws")
                    if (path.isNotEmpty()) put("path", path)
                    if (hostHeader.isNotEmpty()) put(
                        "headers",
                        JSONObject().put("Host", hostHeader)
                    )
                })
            } else if (type == "grpc") {
                put("transport", JSONObject().apply {
                    put("type", "grpc")
                    if (serviceName.isNotEmpty()) put("service_name", serviceName)
                })
            } else if (type == "httpupgrade") {
                put("transport", JSONObject().apply {
                    put("type", "httpupgrade")
                    if (path.isNotEmpty()) put("path", path)
                    if (hostHeader.isNotEmpty()) put("host", hostHeader)
                })
            }
        }

        buildOutbounds(outbounds, proxy)
        root.put("outbounds", outbounds)
        root.put("route", buildRouteObject(host))

        return root.toString(2)
    }

    /**
     * Generates a Sing-box JSON configuration for Shadowsocks protocol.
     */
    private fun generateShadowsocks(uri: Uri): String {
        val host = uri.host ?: ""
        val port = uri.port
        val decodedUserInfo = try {
            String(Base64.decode(uri.userInfo ?: "", Base64.DEFAULT))
        } catch (e: Exception) {
            throw Exception(context.getString(R.string.invalid_ss_base))
        }

        val parts = decodedUserInfo.split(":", limit = 2)
        if (parts.size < 2) throw Exception(context.getString(R.string.invalid_ss_userinfo_format))

        val method = parts[0]
        val password = parts[1]

        val root = JSONObject()
        root.put("log", buildLogObject())
        root.put("dns", buildDnsObject())
        root.put("inbounds", buildInboundsObject())

        val outbounds = JSONArray()
        val proxy = JSONObject().apply {
            put("type", "shadowsocks")
            put("tag", "proxy")
            put(HiddifyPrefs.SERVER, host)
            put("server_port", port)
            put("method", method)
            put("password", password)

            if (sdk.settings.enableMux.value) {
                put("multiplex", JSONObject().apply {
                    put("enabled", true)
                    put("protocol", "h2mux")
                    put("max_connections", 4)
                })
            }
        }

        buildOutbounds(outbounds, proxy)
        root.put("outbounds", outbounds)
        root.put("route", buildRouteObject(host))

        return root.toString(2)
    }

    private fun generateHysteria2(uri: Uri): String {
        require(
            uri.getQueryParameter("pinSHA256").isNullOrBlank()
        ) { "Hysteria2: pinSHA256 is not supported" }
        require(
            uri.getQueryParameter("mport").isNullOrBlank()
        ) { "Hysteria2: mport is not supported" }
        val host = requireNotNull(
            uri.host?.removeSurrounding(prefix = "[", suffix = "]")?.takeIf { it.isNotBlank() },
        )
        val password = requireNotNull(uri.userInfo?.takeIf { it.isNotBlank() })
        val port = uri.port.takeIf { it != -1 } ?: 443
        require(port in 1..65535)

        val proxy = JSONObject().apply {
            put("type", HYSTERIA2_START_CONFIG)
            put("tag", "proxy")
            put("server", host)
            put("server_port", port)
            put("password", password)
            put("tls", JSONObject().apply {
                put("enabled", true)
                put("server_name", uri.getQueryParameter("sni")?.takeIf { it.isNotBlank() } ?: host)
                put("insecure", uri.getQueryParameter("insecure") in setOf("1", "true"))
            })
            uri.getQueryParameter("obfs")?.takeIf { it.isNotBlank() }?.let { type ->
                put("obfs", JSONObject().apply {
                    put("type", type)
                    put(
                        "password",
                        requireNotNull(
                            uri.getQueryParameter("obfs-password")?.takeIf { it.isNotBlank() })
                    )
                })
            }
        }
        val outbounds = JSONArray()
        buildOutbounds(
            outbounds = outbounds,
            proxy = proxy,
        )
        return JSONObject().apply {
            put("log", buildLogObject())
            put("dns", buildDnsObject())
            put("inbounds", buildInboundsObject())
            put("outbounds", outbounds)
            put("route", buildRouteObject(serverHost = host))
        }.toString(2)
    }

    /**
     * Builds the logging configuration block.
     * Incorporates the log level from user settings.
     */
    private fun buildLogObject(): JSONObject {
        return JSONObject().apply {
            put("level", sdk.settings.logLevel.value)
            put("timestamp", true)
        }
    }

    /**
     * Builds the DNS configuration block.
     * Incorporates custom DNS server and Fake IP capabilities based on user settings.
     */
    private fun buildDnsObject(): JSONObject {
        val options = sdk.settings.dnsOptions.value
        val ipMode = sdk.settings.tunnelIpMode.value
        val remote = checkNotNull(DnsEndpoint.parse(input = options.remote))
        val direct = checkNotNull(DnsEndpoint.parse(input = options.direct))
        val clientDnsStrategy = when (ipMode) {
            TunnelIpMode.IPV4_ONLY, TunnelIpMode.IPV6_ONLY -> ipMode.dnsStrategy
            TunnelIpMode.PREFER_IPV4, TunnelIpMode.PREFER_IPV6 -> options.remoteStrategy.configValue ?: ipMode.dnsStrategy
        }
        return JSONObject().apply {
            put("servers", JSONArray().apply {
                put(remote.toServer(tag = "dns-remote", detour = "proxy", resolver = "dns-direct"))
                put(direct.toServer(tag = "dns-direct", resolver = "dns-bootstrap"))
                if (direct.needsResolver) {
                    put(JSONObject().put("type", "local").put("tag", "dns-bootstrap"))
                }
                if (sdk.settings.enableFakeIp.value) {
                    put(JSONObject().apply {
                        put("type", "fakeip")
                        put("tag", "dns-fakeip")
                        put("inet4_range", "198.18.0.0/15")
                        put("inet6_range", "fc00::/18")
                    })
                }
            })
            put("final", "dns-remote")
            put("strategy", clientDnsStrategy)
            if (sdk.settings.enableFakeIp.value) {
                put("rules", JSONArray().put(JSONObject().apply {
                    put("query_type", JSONArray().apply {
                        if (ipMode.ipv4) put("A")
                        if (ipMode.ipv6) put("AAAA")
                    })
                    put("action", "route")
                    put("server", "dns-fakeip")
                }))
            }
        }
    }

    private fun DnsEndpointAddress.toServer(
        tag: String,
        resolver: String,
        detour: String? = null,
    ) = JSONObject().apply {
        put("type", type)
        put("tag", tag)
        host?.let {
            put("server", it)
            port?.let { port -> put("server_port", port) }
            path?.let { path -> put("path", path) }
            detour?.let { route -> put("detour", route) }
            if (needsResolver) put("domain_resolver", resolver)
        }
    }

    /**
     * Builds the inbound connections block.
     * Defines the TUN interface for the device and an optional local proxy port
     * (LAN Share) if enabled in settings.
     */
    private fun buildInboundsObject(): JSONArray {
        val inbounds = JSONArray()
        val ipMode = sdk.settings.tunnelIpMode.value

        if (!sdk.settings.proxyOnly.value) inbounds.put(JSONObject().apply {
            put("type", "tun")
            put("tag", "tun-in")
            put("address", JSONArray().apply {
                if (ipMode.ipv4) put("172.19.0.1/30")
                if (ipMode.ipv6) put("fdfe:dcba:9876::1/126")
            })
            put("mtu", 1400)
            put("auto_route", true)
            put("strict_route", sdk.settings.strictRoute.value)
            sdk.settings.tunStack.value.configValue?.let { put("stack", it) }
        })

        val proxy = sdk.settings.proxyOptions.value
        if (sdk.settings.proxyOnly.value || proxy.localEnabled) inbounds.put(buildProxyInbound(
            tag = "loopback-proxy",
            address = "127.0.0.1",
            port = proxy.localPort,
            requirePassword = proxy.requireLocalPassword,
            type = if (proxy.localHttpPort == null) "mixed" else "socks",
        ))
        if (sdk.settings.proxyOnly.value || proxy.localEnabled) proxy.localHttpPort?.let { port ->
            inbounds.put(buildProxyInbound(
                tag = "loopback-http",
                address = "127.0.0.1",
                port = port,
                requirePassword = proxy.requireLocalPassword,
                type = "http",
            ))
        }
        if (sdk.settings.enableLocalProxy.value) inbounds.put(buildProxyInbound(
            tag = "mixed-in",
            address = "0.0.0.0",
            port = proxy.lanPort,
            requirePassword = true,
            type = if (proxy.lanHttpPort == null) "mixed" else "socks",
        ))
        if (sdk.settings.enableLocalProxy.value) proxy.lanHttpPort?.let { port ->
            inbounds.put(buildProxyInbound(
                tag = "lan-http",
                address = "0.0.0.0",
                port = port,
                requirePassword = true,
                type = "http",
            ))
        }

        return inbounds
    }

    private fun buildProxyInbound(
        tag: String,
        address: String,
        port: Int,
        requirePassword: Boolean,
        type: String,
    ) = JSONObject().apply {
        put("type", type)
        put("tag", tag)
        put("listen", address)
        put("listen_port", port)
        if (requirePassword) {
            val credentials = sdk.settings.readOrCreateLanProxyCredentials()
            put("users", JSONArray().put(JSONObject().apply {
                put("username", credentials.username)
                put("password", credentials.password)
            }))
        }
    }

    /**
     * Constructs the outbound structure.
     * Adds the primary proxy connection, direct, DNS, and an optional block outbound for AdBlock.
     */
    private fun buildOutbounds(outbounds: JSONArray, proxy: JSONObject) {
        val tls = proxy.optJSONObject("tls")
        if (tls?.optBoolean("enabled") == true &&
            !tls.has("reality") && proxy.optString("type") in setOf(VLESS_START_CONFIG, TROJAN_START_CONFIG)
        ) {
            val padding = sdk.settings.tlsPadding.value
            val utls = tls.optJSONObject("utls")
            val usePadding = padding.enabled && utls?.optBoolean("enabled") == true &&
                !utls.optString("fingerprint").startsWith("random", ignoreCase = true)
            if (sdk.settings.mixedCaseSni.value || usePadding) {
                tls.put("tls_tricks", JSONObject().apply {
                    if (sdk.settings.mixedCaseSni.value) put("mixedcase_sni", true)
                    if (usePadding) {
                        put("padding_mode", "random")
                        put("padding_size", if (padding.size.first == padding.size.last) {
                            padding.size.first.toString()
                        } else {
                            "${padding.size.first}-${padding.size.last}"
                        })
                    }
                })
            }
            val fragmentation = sdk.settings.tlsFragmentation.value
            if (fragmentation.enabled) {
                proxy.put("tls_fragment", JSONObject().apply {
                    put("enabled", true)
                    put("size", "${fragmentation.size.first}-${fragmentation.size.last}")
                    put("sleep", "${fragmentation.delayMs.first}-${fragmentation.delayMs.last}")
                    if (fragmentation.lastWrite == 0) {
                        put("method", "tlsHello")
                    } else {
                        put("method", "range")
                        put("range", "1-${fragmentation.lastWrite}")
                    }
                })
            }
        }
        outbounds.put(proxy)
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        outbounds.put(JSONObject().put("type", "dns").put("tag", "dns-out"))

    }

    /**
     * Builds the routing rules block.
     * Integrates AdBlock categories, custom direct domain rules, and Bypass LAN rules.
     */
    private fun buildRouteObject(serverHost: String): JSONObject =
        buildRouteObject(serverHosts = listOf(element = serverHost))

    private fun buildRouteObject(serverHosts: List<String>): JSONObject {
        val routeRules = JSONArray()
        val remoteRuleSets = JSONArray()
        val ruleSetTags = mutableMapOf<String, String>()

        fun registerRuleSet(url: String): String = ruleSetTags.getOrPut(key = url) {
            val tag = "remote-rules-${remoteRuleSets.length()}"
            remoteRuleSets.put(JSONObject().apply {
                put("type", "remote")
                put("tag", tag)
                put("format", if (URI(url).path.endsWith(".srs", ignoreCase = true)) "binary" else "source")
                put("url", url)
                put("download_detour", "proxy")
            })
            tag
        }

        routeRules.put(JSONObject().apply {
            put("action", "sniff")
        })
        routeRules.put(JSONObject().apply {
            put("protocol", "dns")
            put("action", "hijack-dns")
        })

        // Reset QUIC
        routeRules.put(JSONObject().apply {
            put("network", "udp")
            put("port", JSONArray().put(443))
            put("action", "reject")
            put("method", "drop")
        })

        // Protection from the routing loop
        val serverCidrs = serverHosts.distinct().filter {
            it.matches(Regex("""^\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}$"""))
        }.map { "$it/32" }
        if (serverCidrs.isNotEmpty()) {
            routeRules.put(JSONObject().apply {
                put("ip_cidr", JSONArray(serverCidrs))
                put("outbound", "direct")
            })
        }

        if (sdk.settings.resolveDestination.value) {
            routeRules.put(JSONObject().apply {
                put("action", "resolve")
                // Use a real DNS transport even when ordinary DNS rules return FakeIP addresses.
                put("server", "dns-remote")
            })
        }

        val customRules = sdk.settings.routingRules.value.filter { it.enabled }.associate { rule ->
            rule.id to JSONObject().apply {
                val field = when (rule.match) {
                    RoutingMatch.DOMAIN -> "domain"
                    RoutingMatch.DOMAIN_SUFFIX -> "domain_suffix"
                    RoutingMatch.IP_CIDR -> "ip_cidr"
                    RoutingMatch.RULE_SET_URL, RoutingMatch.GEOIP, RoutingMatch.GEOSITE -> "rule_set"
                }
                put(field, JSONArray().put(
                    RoutingRuleValue.remoteRuleSet(match = rule.match, value = rule.value)
                        ?.let { registerRuleSet(url = it) } ?: rule.value,
                ))
                when (rule.action) {
                    RoutingAction.DIRECT -> {
                        put("action", "route")
                        put("outbound", "direct")
                    }
                    RoutingAction.PROXY -> {
                        put("action", "route")
                        put("outbound", "proxy")
                    }
                    RoutingAction.BLOCK -> put("action", "reject")
                }
            }
        }

        val builtInRules = buildMap {
            if (sdk.settings.enableAdBlock.value) {
                put(BuiltInRoutingRule.AD_BLOCK.id, JSONObject().apply {
                    put("rule_set", JSONArray().put(registerRuleSet(url = "$GEOSITE_ROOT/geosite-category-ads-all.srs")))
                    put("action", "reject")
                })
            }
            val domains = sdk.settings.customDirectDomains.value.split(",")
                .map { it.trim().removePrefix("*.") }
                .filter { it.isNotEmpty() }
            if (sdk.settings.directDomainsEnabled.value && domains.isNotEmpty()) {
                put(BuiltInRoutingRule.DIRECT_DOMAINS.id, JSONObject().apply {
                    put("domain_suffix", JSONArray(domains))
                    put("outbound", "direct")
                })
            }
            if (sdk.settings.bypassLan.value) {
                put(BuiltInRoutingRule.BYPASS_LAN.id, JSONObject().apply {
                    put("outbound", "direct")
                    put("ip_cidr", JSONArray().apply {
                        put("192.168.0.0/16")
                        put("10.0.0.0/8")
                        put("172.16.0.0/12")
                        put("fc00::/7")
                        put("fe80::/10")
                    })
                })
            }
            if (sdk.settings.androidServices.value) {
                val androidRuleSets = JSONArray()
                    .put(registerRuleSet(url = "$GEOSITE_ROOT/geosite-android.srs"))
                    .put(registerRuleSet(url = "$GEOSITE_ROOT/geosite-googlefcm.srs"))
                val androidDomains = JSONArray().put("android.com").put("mtalk.google.com")
                put(BuiltInRoutingRule.ANDROID_SERVICES.id, JSONObject().apply {
                    put("type", "logical")
                    put("mode", "or")
                    put("rules", JSONArray()
                        .put(JSONObject().put("rule_set", androidRuleSets))
                        .put(JSONObject().put("domain_suffix", androidDomains)))
                    put("action", "route")
                    put("outbound", "direct")
                })
            }
            val region = sdk.settings.routingRegion.value
            if (sdk.settings.bypassRegion.value && region != RoutingRegion.NONE) {
                put(BuiltInRoutingRule.BYPASS_REGION.id, JSONObject().apply {
                    put("rule_set", JSONArray()
                        .put(registerRuleSet(url = "$COUNTRY_RULES_ROOT/geosite-${region.code}.srs"))
                        .put(registerRuleSet(url = "$COUNTRY_RULES_ROOT/geoip-${region.code}.srs")))
                    put("action", "route")
                    put("outbound", "direct")
                })
            }
        }
        for (id in sdk.settings.orderedRoutingIds()) {
            (builtInRules[id] ?: customRules[id])?.let { routeRules.put(it) }
        }

        routeRules.put(JSONObject().apply {
            put("protocol", "dns")
            put("outbound", "dns-out")
        })

        return JSONObject().apply {
            put("rules", routeRules)
            if (remoteRuleSets.length() > 0) put("rule_set", remoteRuleSets)
            put("final", "proxy")
            put("default_domain_resolver", JSONObject().apply {
                put("server", "dns-direct")
                sdk.settings.dnsOptions.value.directStrategy.configValue?.let { put("strategy", it) }
            })
        }
    }

    private companion object {
        const val GEOSITE_ROOT = "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set"
        const val COUNTRY_RULES_ROOT = "https://raw.githubusercontent.com/hiddify/hiddify-geo/rule-set/country"
    }
}
