package com.agentmonitor.plugin.model

enum class AgentStatus(val label: String) {
    IDLE("IDLE"),
    RUNNING("RUNNING"),
    WAITING_APPROVAL("WAITING APPROVAL"),
    DONE("DONE"),
    ERROR("ERROR");

    val isActive: Boolean
        get() = this == RUNNING || this == WAITING_APPROVAL

    companion object {
        fun fromWire(raw: String?): AgentStatus {
            val normalized = raw?.trim()?.uppercase()?.replace('-', '_')?.replace(' ', '_').orEmpty()
            return entries.firstOrNull { it.name == normalized } ?: RUNNING
        }
    }
}
