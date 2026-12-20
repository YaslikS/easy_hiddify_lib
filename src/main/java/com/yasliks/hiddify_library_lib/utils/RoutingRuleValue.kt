package com.yasliks.hiddify_library_lib.utils

import com.yasliks.hiddify_library_lib.model.RoutingMatch
import java.net.IDN
import java.net.URI
import java.util.Locale

object RoutingRuleValue {
    private val geoIpName = Regex("[a-z]{2}")
    private val geoSiteName = Regex("[a-z0-9][a-z0-9_-]{0,127}(@[a-z0-9][a-z0-9_-]{0,63})?")

    fun normalize(
        match: RoutingMatch,
        input: String,
    ): String? {
        val value = input.trim()
        return when (match) {
            RoutingMatch.DOMAIN -> domain(value = value)
            RoutingMatch.DOMAIN_SUFFIX -> domain(value = value.removePrefix("*.").removePrefix("."))
            RoutingMatch.IP_CIDR -> cidr(value = value)
            RoutingMatch.RULE_SET_URL -> ruleSetUrl(value = value)
            RoutingMatch.GEOIP -> value.geoName(prefix = "geoip", pattern = geoIpName)
            RoutingMatch.GEOSITE -> value.geoName(prefix = "geosite", pattern = geoSiteName)
        }
    }

    internal fun remoteRuleSet(
        match: RoutingMatch,
        value: String,
    ): String? = when (match) {
        RoutingMatch.RULE_SET_URL -> value
        RoutingMatch.GEOIP, RoutingMatch.GEOSITE -> normalize(match = match, input = value)?.let { name ->
            val type = match.name.lowercase(Locale.ROOT)
            "https://raw.githubusercontent.com/SagerNet/sing-$type/rule-set/$type-$name.srs"
        }
        else -> null
    }

    private fun String.geoName(
        prefix: String,
        pattern: Regex,
    ): String? = lowercase(Locale.ROOT).removePrefix("$prefix:").removePrefix("$prefix-")
        .takeIf { pattern.matches(it) }

    private fun ruleSetUrl(value: String): String? {
        if (value.length > 2048) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank() ||
            uri.rawUserInfo != null || uri.rawFragment != null ||
            (uri.port != -1 && uri.port !in 1..65535)
        ) return null
        val path = uri.path.orEmpty()
        if (!path.endsWith(".srs", ignoreCase = true) && !path.endsWith(".json", ignoreCase = true)) return null
        return "https:${uri.toASCIIString().substringAfter(':')}"
    }

    private fun domain(value: String): String? {
        val hostname = runCatching { IDN.toASCII(value.removeSuffix("."), IDN.USE_STD3_ASCII_RULES) }
            .getOrNull()?.lowercase(Locale.ROOT) ?: return null
        if (hostname.length !in 1..253 || hostname.split('.').any { it.isEmpty() }) return null
        return hostname.takeUnless { DnsServerAddress.normalize(input = it) != null }
    }

    private fun cidr(value: String): String? {
        val prefix = value.substringAfter('/', missingDelimiterValue = "")
        if (prefix.isEmpty() || prefix.any { it !in '0'..'9' }) return null
        val address = DnsServerAddress.normalize(input = value.substringBefore('/')) ?: return null
        val length = prefix.toIntOrNull()?.takeIf { it in 0..(if (':' in address) 128 else 32) } ?: return null
        return "$address/$length"
    }
}
