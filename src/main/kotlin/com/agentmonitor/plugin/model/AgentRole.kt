package com.agentmonitor.plugin.model

enum class AgentRole(val wireName: String, val displayName: String) {
    MANAGER("manager", "Manager"),
    DEV_UI("dev-ui", "Dev UI"),
    DEV_FUNCTION("dev-function", "Dev Function"),
    TEST("test", "Test"),
    DEV_N("dev-n", "Dev Worker");

    companion object {
        fun fromWire(raw: String?): AgentRole {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return when {
                normalized == "manager" || normalized.contains("lead") || normalized.contains("coord") -> MANAGER
                normalized == "dev-ui" || normalized.contains("ui") || normalized.contains("figma") -> DEV_UI
                normalized == "dev-function" || normalized.contains("func") || normalized.contains("logic") -> DEV_FUNCTION
                normalized == "test" || normalized == "test-agent" || normalized.contains("test") || normalized.contains("qa") -> TEST
                normalized.isEmpty() -> DEV_N
                else -> entries.firstOrNull { it.wireName == normalized } ?: DEV_N
            }
        }
    }
}
