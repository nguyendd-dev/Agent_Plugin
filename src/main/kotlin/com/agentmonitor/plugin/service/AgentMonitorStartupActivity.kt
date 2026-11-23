package com.agentmonitor.plugin.service

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity

/**
 * Automatically starts the per-project local HTTP Event Server (`http://127.0.0.1:18923` or free port)
 * when a project opens in Android Studio / IntelliJ IDEA.
 */
class AgentMonitorStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (project.isDisposed || ApplicationManager.getApplication().isUnitTestMode) return
        AgentMonitorProjectService.getInstance(project).ensureServerStarted()
    }
}
