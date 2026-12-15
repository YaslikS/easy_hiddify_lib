package com.yasliks.hiddify_library_lib.model

data class TlsPadding(
    val enabled: Boolean = false,
    val size: IntRange = 1..1500,
) {
    init {
        require(!size.isEmpty() && size.first >= 1 && size.last <= 16000) { "Invalid TLS padding size." }
    }
}
