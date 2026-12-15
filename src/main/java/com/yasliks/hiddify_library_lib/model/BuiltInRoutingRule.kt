package com.yasliks.hiddify_library_lib.model

enum class BuiltInRoutingRule(val id: String) {
    AD_BLOCK("builtin:ad-block"),
    DIRECT_DOMAINS("builtin:direct-domains"),
    BYPASS_LAN("builtin:bypass-lan"),
    ANDROID_SERVICES("builtin:android-services"),
    BYPASS_REGION("builtin:bypass-region"),
}
