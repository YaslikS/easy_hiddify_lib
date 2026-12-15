package com.yasliks.hiddify_library_lib.model

enum class TunStack(internal val configValue: String?) {
    CORE_DEFAULT(null),
    MIXED("mixed"),
    SYSTEM("system"),
    GVISOR("gvisor"),
}
