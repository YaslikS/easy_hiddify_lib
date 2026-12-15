package com.yasliks.hiddify_library_lib.model

enum class BalancerStrategy(internal val configValue: String) {
    ROUND_ROBIN("round-robin"),
    CONSISTENT_HASH("consistent-hashing"),
    STICKY_SESSIONS("sticky-sessions"),
}
