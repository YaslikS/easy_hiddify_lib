package com.yasliks.hiddify_library_lib.utils

internal data class DnsEndpointAddress(
    val type: String,
    val host: String? = null,
    val port: Int? = null,
    val path: String? = null,
) {
    val endpoint: String
        get() {
            val address = host ?: return type
            return "$type://${if (':' in address) "[$address]" else address}${port?.let { ":$it" }.orEmpty()}${path.orEmpty()}"
        }

    val needsResolver: Boolean
        get() = host?.let { DnsServerAddress.normalize(input = it) == null } == true
}
