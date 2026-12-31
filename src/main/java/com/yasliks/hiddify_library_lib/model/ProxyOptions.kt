package com.yasliks.hiddify_library_lib.model

data class ProxyOptions @JvmOverloads constructor(
    val localEnabled: Boolean = false,
    val requireLocalPassword: Boolean = false,
    val localPort: Int = 12334,
    val lanPort: Int = 10808,
    val localHttpPort: Int? = null,
    val lanHttpPort: Int? = null,
) {
    internal val isValid: Boolean
        get() = listOfNotNull(localPort, lanPort, localHttpPort, lanHttpPort).let { ports ->
            ports.all { it in 1024..65535 } && ports.distinct().size == ports.size
        }
}
