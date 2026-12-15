package com.yasliks.hiddify_library_lib.utils

import java.net.URI
import java.util.Locale

object DnsEndpoint {
    fun normalize(input: String): String? = parse(input = input)?.endpoint

    internal fun parse(input: String): DnsEndpointAddress? {
        val value = input.trim()
        if (value.length > 2048) return null
        if (value.equals("local", ignoreCase = true)) return DnsEndpointAddress(type = "local")
        val ip = DnsServerAddress.normalize(input = value)
        if (ip != null) return DnsEndpointAddress(type = "udp", host = ip)
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val type = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (type !in setOf("udp", "tcp", "https") || uri.rawUserInfo != null ||
            uri.rawQuery != null || uri.rawFragment != null || (uri.port != -1 && uri.port !in 1..65535)
        ) return null
        val host = uri.host ?: return null
        val path = uri.rawPath.orEmpty()
        if (type != "https" && path.isNotEmpty()) return null
        return DnsEndpointAddress(
            type = type,
            host = DnsServerAddress.normalize(input = host) ?: host.lowercase(Locale.ROOT),
            port = uri.port.takeIf { it != -1 },
            path = if (type == "https") path.ifEmpty { "/dns-query" } else null,
        )
    }
}
