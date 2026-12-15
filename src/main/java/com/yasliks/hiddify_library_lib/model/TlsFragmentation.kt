package com.yasliks.hiddify_library_lib.model

data class TlsFragmentation(
    val enabled: Boolean = false,
    val lastWrite: Int = 0,
    val size: IntRange = 10..30,
    val delayMs: IntRange = 2..8,
) {
    init {
        require(lastWrite in 0..5) { "Invalid TLS fragmentation packet range." }
        require(!size.isEmpty() && size.first >= 1 && size.last <= 1500) { "Invalid TLS fragment size." }
        require(!delayMs.isEmpty() && delayMs.first >= 0 && delayMs.last <= 100) { "Invalid TLS fragment delay." }
    }
}
