package com.yasliks.hiddify_library_lib.model

data class ProxyOptions(
    val localEnabled: Boolean = false,
    val requireLocalPassword: Boolean = false,
    val localPort: Int = 12334,
    val lanPort: Int = 10808,
) {
    internal val isValid: Boolean
        get() = localPort in 1024..65535 && lanPort in 1024..65535 && localPort != lanPort
}
