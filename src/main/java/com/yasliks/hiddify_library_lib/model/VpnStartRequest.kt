package com.yasliks.hiddify_library_lib.model

import org.json.JSONObject

internal data class VpnStartRequest(
    val config: String,
    val serverName: String,
    val icon: Int,
    val serverId: Int,
    val apps: List<String>,
    val appRoutingMode: AppRoutingMode,
    val disconnectText: String,
    val settings: JSONObject,
    val callerPid: Int,
    val alternativeConfigs: List<String> = emptyList(),
    val balancerStrategy: BalancerStrategy? = null,
)
