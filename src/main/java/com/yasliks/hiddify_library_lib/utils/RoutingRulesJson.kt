package com.yasliks.hiddify_library_lib.utils

import com.yasliks.hiddify_library_lib.model.RoutingAction
import com.yasliks.hiddify_library_lib.model.RoutingMatch
import com.yasliks.hiddify_library_lib.model.RoutingRule
import org.json.JSONArray
import org.json.JSONObject

internal fun List<RoutingRule>.toRoutingRulesJson(): JSONArray = JSONArray().apply {
    for (rule in this@toRoutingRulesJson) {
        put(JSONObject().apply {
            put("id", rule.id)
            put("match", rule.match.name)
            put("value", rule.value)
            put("action", rule.action.name)
            put("enabled", rule.enabled)
        })
    }
}

internal fun JSONArray.toRoutingRules(): List<RoutingRule> = List(size = length()) { index ->
    val rule = getJSONObject(index)
    RoutingRule(
        id = rule.getString("id"),
        match = RoutingMatch.valueOf(rule.getString("match")),
        value = rule.getString("value"),
        action = RoutingAction.valueOf(rule.getString("action")),
        enabled = rule.optBoolean("enabled", true),
    )
}
