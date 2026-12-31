package com.yasliks.hiddify_library_lib.model

data class OutboundGroup(
    val tag: String,
    val type: String,
    val selected: String,
    val selectable: Boolean,
    val items: List<OutboundGroupItem>,
)
