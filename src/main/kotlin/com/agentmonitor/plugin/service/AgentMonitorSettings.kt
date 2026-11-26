package com.agentmonitor.plugin.service

import com.agentmonitor.plugin.server.AgentHttpEventServer
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

@State(
    name = "AgentSquadMonitorSettings",
    storages = [Storage(StoragePathMacros.WORKSPACE_FILE)],
)
class AgentMonitorSettings : PersistentStateComponent<AgentMonitorSettings.State> {

    data class State(
        var preferredPort: Int = AgentHttpEventServer.DEFAULT_PORT,
        var agyExecutable: String = "agy",
        var autoApproveTools: Boolean = true,
        var reasoningEffort: String = "default",
        var additionalCliArgs: String = "",
        var lastPrdPath: String = "",
        var lastFigmaOrNotes: String = "",
        var lastFigmaNodeId: String = "",
        var lastTargetScreen: String = "",
        var lastCustomPrompt: String = "",
        var lastScreenEditPrompt: String = "",
        var lastSelectedModeTab: Int = 0,
        var lastManagerConversationId: String = "",
    )

    private var currentState = State()

    override fun getState(): State = currentState

    override fun loadState(state: State) {
        currentState = state
    }

    companion object {
        fun getInstance(project: Project): AgentMonitorSettings = project.service()
    }
}
