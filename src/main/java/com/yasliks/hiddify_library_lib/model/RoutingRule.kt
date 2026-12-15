package com.yasliks.hiddify_library_lib.model

data class RoutingRule(
    val id: String,
    val match: RoutingMatch,
    val value: String,
    val action: RoutingAction,
    val enabled: Boolean = true,
)
