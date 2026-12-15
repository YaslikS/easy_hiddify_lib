package com.yasliks.hiddify_library_lib.model

data class DnsOptions(
    val remote: String,
    val direct: String,
    val remoteStrategy: DnsStrategy = DnsStrategy.IPV4_ONLY,
    val directStrategy: DnsStrategy = DnsStrategy.IPV4_ONLY,
)
