package com.agentmonitor.plugin.model

data class AgentEvent(
    val agentId: String,
    val agentName: String,
    val role: AgentRole,
    val status: AgentStatus,
    val currentTask: String = "",
    val toolName: String = "",
    val filePath: String = "",
    val message: String = "",
    val conversationId: String = "",
    val timestamp: Long = System.currentTimeMillis(),
)

data class AgentLogEntry(
    val timestamp: Long,
    val status: AgentStatus,
    val toolName: String,
    val filePath: String,
    val message: String,
)

data class AgentState(
    val agentId: String,
    val agentName: String,
    val role: AgentRole,
    val status: AgentStatus,
    val currentTask: String,
    val lastToolName: String,
    val startedAt: Long,
    val finishedAt: Long?,
    val updatedAt: Long,
    val logs: List<AgentLogEntry>,
    val modifiedFiles: List<String>,
) {
    fun elapsedMillis(nowMillis: Long = System.currentTimeMillis()): Long {
        val end = if (status.isActive) nowMillis else (finishedAt ?: updatedAt)
        return (end - startedAt).coerceAtLeast(0L)
    }

    fun formattedElapsed(nowMillis: Long = System.currentTimeMillis()): String {
        val totalSeconds = elapsedMillis(nowMillis) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0) {
            String.format("%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format("%02d:%02d", minutes, seconds)
        }
    }
}
