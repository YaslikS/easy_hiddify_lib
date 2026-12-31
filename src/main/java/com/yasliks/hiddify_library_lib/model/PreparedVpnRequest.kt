package com.yasliks.hiddify_library_lib.model

internal data class PreparedVpnRequest(
    val request: VpnStartRequest,
    val coreConfig: String,
    val proxyOnly: Boolean,
    val fallbackConfig: String? = null,
    val fallbackServerName: String? = null,
)
