package com.yasliks.hiddify_library_lib.utils

import java.net.URI

object DnsServerAddress {
    fun normalize(input: String): String? {
        val value = input.trim()
        if (value.isEmpty() || value.length > 47) return null
        val address = if (value.startsWith('[') && value.endsWith(']')) {
            value.substring(startIndex = 1, endIndex = value.lastIndex)
        } else {
            value
        }
        if (':' !in address) {
            return address.takeIf { value == address && isIpv4(address = it) }
        }
        if (!address.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return null
        }
        if ('.' in address && !isIpv4(address = address.substringAfterLast(':'))) return null
        return address.takeIf { runCatching { URI("http://[$it]") }.isSuccess }
    }

    internal fun fromEndpoint(endpoint: String): String? =
        normalize(input = endpoint) ?: runCatching {
            val uri = URI(if ("://" in endpoint) endpoint else "udp://$endpoint")
            uri.host?.let { normalize(input = it) }
        }.getOrNull()

    private fun isIpv4(address: String): Boolean {
        val octets = address.split('.')
        return octets.size == 4 && octets.all {
            it.length in 1..3 && (it.length == 1 || it[0] != '0') &&
                it.all { digit -> digit in '0'..'9' } && it.toInt() <= 255
        }
    }
}
