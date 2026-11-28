package com.yasliks.hiddify_library_lib.model

enum class VpnConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    DISCONNECTING,
    FAILED;

    val isTransitioning: Boolean
        get() = this == CONNECTING || this == DISCONNECTING
}
