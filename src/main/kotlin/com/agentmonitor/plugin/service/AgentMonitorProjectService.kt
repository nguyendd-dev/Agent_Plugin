package com.agentmonitor.plugin.service

import com.agentmonitor.plugin.model.AgentEvent
import com.agentmonitor.plugin.model.AgentLogEntry
import com.agentmonitor.plugin.model.AgentRole
import com.agentmonitor.plugin.model.AgentState
import com.agentmonitor.plugin.model.AgentStatus
import com.agentmonitor.plugin.runner.AgyLaunchRequest
import com.agentmonitor.plugin.runner.AgyProcessRunner
import com.agentmonitor.plugin.server.AgentHttpEventServer
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Project-level orchestrator managing:
 * 1. Local HTTP Event Server (`127.0.0.1:<port>`)
 * 2. Live multi-agent squad state & timeline history
 * 3. Automatic `.agents/` workspace initialization & `agy` CLI execution
 */
class AgentMonitorProjectService(private val project: Project) : Disposable {

    interface Listener {
        fun onSquadStateChanged(agents: List<AgentState>, activePort: Int, processRunning: Boolean)
    }

    private class MutableAgentRecord(
        val agentId: String,
        var agentName: String,
        var role: AgentRole,
        var status: AgentStatus,
        var currentTask: String,
        var lastToolName: String,
        var startedAt: Long,
        var finishedAt: Long?,
        var updatedAt: Long,
        var conversationId: String = "",
    ) {
        val logs = ArrayDeque<AgentLogEntry>()
        val modifiedFiles = LinkedHashSet<String>()

        fun toSnapshot(): AgentState = AgentState(
            agentId = agentId,
            agentName = agentName,
            role = role,
            status = status,
            currentTask = currentTask,
            lastToolName = lastToolName,
            startedAt = startedAt,
            finishedAt = finishedAt,
            updatedAt = updatedAt,
            logs = logs.toList(),
            modifiedFiles = modifiedFiles.toList(),
        )
    }

    private val stateLock = Any()
    private val agentRecords = LinkedHashMap<String, MutableAgentRecord>()
    private val listeners = CopyOnWriteArrayList<Listener>()

    private val httpServer = AgentHttpEventServer(
        projectName = project.name,
        activeAgentCountProvider = { countActiveAgents() },
        onEventReceived = { event -> recordEvent(event) },
    )

    private val runner = AgyProcessRunner(
        project = project,
        onOutputLine = { line, isError -> handleRunnerLine(line, isError) },
        onProcessFinished = { exitCode, stoppedByUser -> handleRunnerFinished(exitCode, stoppedByUser) },
        onStartFailed = { errorMessage -> handleRunnerFailed(errorMessage) },
    )

    init {
        Disposer.register(this, runner)
    }

    val activePort: Int
        get() = httpServer.boundPort

    val isProcessRunning: Boolean
        get() = runner.isRunning

    fun ensureServerStarted(): Int {
        if (httpServer.isRunning) {
            return httpServer.boundPort
        }
        val preferredPort = AgentMonitorSettings.getInstance(project).state.preferredPort
        val port = httpServer.start(preferredPort)
        WorkspaceAgentInitializer.syncPortFile(project, port)
        notifyListenersOnEdt()
        return port
    }

    fun restartServer(newPreferredPort: Int): Int {
        httpServer.stop()
        val port = httpServer.start(newPreferredPort)
        WorkspaceAgentInitializer.syncPortFile(project, port)
        notifyListenersOnEdt()
        return port
    }

    fun setupWorkspaceTemplates(overwriteTemplates: Boolean = false): WorkspaceAgentInitializer.InitializationResult? {
        val port = ensureServerStarted()
        val result = WorkspaceAgentInitializer.initializeWorkspace(
            project = project,
            activePort = port,
            refreshVfs = true,
            overwriteTemplates = overwriteTemplates,
        )
        notifyListenersOnEdt()
        return result
    }

    private fun cleanPath(raw: String): String =
        raw.trim().removeSurrounding("\"").removeSurrounding("'").trim()

    fun startAgy(request: AgyLaunchRequest) {
        val cleanRequest = request.copy(
            prdPath = cleanPath(request.prdPath),
            targetScreenOrClass = cleanPath(request.targetScreenOrClass),
            figmaUrl = request.figmaUrl.trim(),
            figmaNodeId = request.figmaNodeId.trim(),
            customPrompt = request.customPrompt.trim(),
        )
        val settings = AgentMonitorSettings.getInstance(project).state
        if (cleanRequest.targetScreenOrClass.isNotEmpty() || cleanRequest.figmaNodeId.isNotEmpty()) {
            settings.lastSelectedModeTab = 1
            settings.lastTargetScreen = cleanRequest.targetScreenOrClass
            settings.lastFigmaNodeId = cleanRequest.figmaNodeId
            if (cleanRequest.figmaUrl.isNotEmpty()) {
                settings.lastFigmaOrNotes = cleanRequest.figmaUrl
            }
            settings.lastScreenEditPrompt = cleanRequest.customPrompt
        } else {
            settings.lastSelectedModeTab = 0
            settings.lastPrdPath = cleanRequest.prdPath
            settings.lastFigmaOrNotes = cleanRequest.figmaUrl
            settings.lastCustomPrompt = cleanRequest.customPrompt
        }
        settings.autoApproveTools = cleanRequest.autoApproveTools
        if (!cleanRequest.continueSession) {
            // Starting a brand-new session clears the previous Manager conversation ID until new hooks report it
            settings.lastManagerConversationId = ""
        }

        val resolvedConvId = when {
            !cleanRequest.continueSession -> ""
            cleanRequest.resumeConversationId.isNotBlank() -> cleanRequest.resumeConversationId
            settings.lastManagerConversationId.isNotBlank() -> settings.lastManagerConversationId
            else -> readPersistedConversationId()
        }
        val resolvedRequest = if (cleanRequest.continueSession) {
            cleanRequest.copy(resumeConversationId = resolvedConvId)
        } else {
            cleanRequest
        }

        // Flush project workspace settings immediately so inputs survive sudden power loss / crash
        ApplicationManager.getApplication()?.invokeLater({
            if (!project.isDisposed) project.save()
        }, ModalityState.nonModal())

        val port = ensureServerStarted()
        WorkspaceAgentInitializer.initializeWorkspace(
            project = project,
            activePort = port,
            refreshVfs = true,
            // Preserve .session-map.json when resuming an interrupted conversation!
            preserveSessionMap = resolvedRequest.continueSession,
        )

        val summaryTask = if (resolvedRequest.continueSession) {
            "Resuming session" +
                (if (resolvedRequest.resumeConversationId.isNotBlank()) " (${resolvedRequest.resumeConversationId.take(8)})" else " (--continue)") +
                (if (resolvedRequest.customPrompt.isNotBlank()) " • ${resolvedRequest.customPrompt.lineSequence().first().take(40)}" else "")
        } else {
            buildSummaryTask(resolvedRequest)
        }
        val initialFileRef = resolvedRequest.targetScreenOrClass.ifEmpty { resolvedRequest.prdPath }

        // Immediately surface the Manager card in RUNNING state on the Dashboard
        recordEvent(
            AgentEvent(
                agentId = "manager",
                agentName = "Manager",
                role = AgentRole.MANAGER,
                status = AgentStatus.RUNNING,
                currentTask = summaryTask,
                toolName = if (resolvedRequest.continueSession) "agy --continue" else "agy --agent manager",
                filePath = initialFileRef,
                message = if (resolvedRequest.continueSession) {
                    "Resuming interrupted `agy` session ($summaryTask)..."
                } else {
                    "Launching `agy` session ($summaryTask)..."
                },
                timestamp = System.currentTimeMillis(),
            )
        )

        runner.start(
            executable = settings.agyExecutable,
            additionalArgs = settings.additionalCliArgs,
            request = resolvedRequest,
            activeServerPort = port,
        )
        notifyListenersOnEdt()
    }

    private fun buildSummaryTask(request: AgyLaunchRequest): String {
        val parts = mutableListOf<String>()
        if (request.targetScreenOrClass.isNotBlank()) {
            val shortTarget = runCatching { Path.of(request.targetScreenOrClass.trim()).fileName.toString() }
                .getOrDefault(request.targetScreenOrClass.trim())
            parts.add("Target: $shortTarget")
        }
        if (request.prdPath.isNotBlank()) {
            val fileName = runCatching { Path.of(request.prdPath.trim()).fileName.toString() }
                .getOrDefault(request.prdPath.trim())
            parts.add("PRD: $fileName")
        }
        if (request.figmaNodeId.isNotBlank()) {
            parts.add("Node: ${request.figmaNodeId.trim()}")
        } else if (request.figmaUrl.isNotBlank()) {
            parts.add("Figma Design")
        }
        if (request.customPrompt.isNotBlank()) {
            val preview = request.customPrompt.trim().lineSequence().firstOrNull().orEmpty().take(45)
            parts.add("Prompt: $preview" + if (request.customPrompt.trim().length > 45) "..." else "")
        }
        return if (parts.isEmpty()) "Analyzing Android workspace requirements" else parts.joinToString(" • ")
    }

    fun stopAgy() {
        runner.stop()
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            agentRecords.values.forEach { record ->
                if (record.status.isActive) {
                    record.status = AgentStatus.IDLE
                    record.finishedAt = now
                    record.updatedAt = now
                    appendLogLocked(
                        record,
                        AgentLogEntry(
                            timestamp = now,
                            status = AgentStatus.IDLE,
                            toolName = "stop",
                            filePath = "",
                            message = "Stopped by user.",
                        )
                    )
                }
            }
        }
        notifyListenersOnEdt()
    }

    fun clearAgents() {
        synchronized(stateLock) {
            agentRecords.clear()
        }
        notifyListenersOnEdt()
    }

    private fun persistConversationIdToDisk(convId: String) {
        val basePath = project.basePath ?: return
        runCatching {
            val file = Path.of(basePath, ".agents", ".last-conversation-id")
            java.nio.file.Files.createDirectories(file.parent)
            java.nio.file.Files.writeString(file, "$convId\n")
        }
    }

    private fun readPersistedConversationId(): String {
        val basePath = project.basePath ?: return ""
        return runCatching {
            val file = Path.of(basePath, ".agents", ".last-conversation-id")
            if (java.nio.file.Files.isRegularFile(file)) {
                java.nio.file.Files.readString(file).trim()
            } else {
                ""
            }
        }.getOrDefault("")
    }

    fun recordEvent(event: AgentEvent) {
        if (event.role == AgentRole.MANAGER && event.conversationId.isNotBlank()) {
            val convId = event.conversationId.trim()
            AgentMonitorSettings.getInstance(project).state.lastManagerConversationId = convId
            persistConversationIdToDisk(convId)
        }
        val normalizedFilePath = normalizeProjectPath(event.filePath)
        synchronized(stateLock) {
            val now = event.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis()
            val convId = event.conversationId.trim()
            val shortConv = convId.take(8)

            // If this conversationId was previously recorded under a different temporary agentId (e.g. "dev-<shortId>"),
            // merge its logs, modifiedFiles, and startedAt into the resolved shard card and remove the old ghost card!
            var ghostRecord: MutableAgentRecord? = null
            if (convId.isNotEmpty()) {
                val candidateGhostKey = agentRecords.entries
                    .firstOrNull { (k, v) ->
                        k != event.agentId && (v.conversationId == convId || (shortConv.isNotEmpty() && k == "dev-$shortConv"))
                    }
                    ?.key
                if (candidateGhostKey != null) {
                    ghostRecord = agentRecords.remove(candidateGhostKey)
                }
            }

            val existing = agentRecords[event.agentId]
            val record = if (existing == null) {
                val created = MutableAgentRecord(
                    agentId = event.agentId,
                    agentName = event.agentName,
                    role = event.role,
                    status = event.status,
                    currentTask = event.currentTask.ifBlank { "Initializing..." },
                    lastToolName = event.toolName,
                    startedAt = ghostRecord?.startedAt ?: now,
                    finishedAt = if (event.status.isActive) null else now,
                    updatedAt = now,
                    conversationId = convId,
                )
                if (ghostRecord != null) {
                    created.logs.addAll(ghostRecord.logs)
                    created.modifiedFiles.addAll(ghostRecord.modifiedFiles)
                }
                agentRecords[event.agentId] = created
                created
            } else {
                if (ghostRecord != null) {
                    existing.modifiedFiles.addAll(ghostRecord.modifiedFiles)
                }
                if (convId.isNotEmpty()) {
                    existing.conversationId = convId
                }
                val wasActive = existing.status.isActive
                if (!wasActive && event.status.isActive) {
                    existing.startedAt = now
                    existing.finishedAt = null
                } else if (!event.status.isActive) {
                    existing.finishedAt = now
                }
                if (event.agentName.isNotBlank()) {
                    existing.agentName = event.agentName
                }
                existing.role = event.role
                existing.status = event.status
                if (event.currentTask.isNotBlank()) {
                    existing.currentTask = event.currentTask
                }
                if (event.toolName.isNotBlank()) {
                    existing.lastToolName = event.toolName
                }
                existing.updatedAt = now
                existing
            }

            if (normalizedFilePath.isNotBlank()) {
                record.modifiedFiles.add(normalizedFilePath)
            }

            val logMsg = event.message.ifBlank {
                event.currentTask.ifBlank { "Status changed to ${event.status.name}" }
            }
            appendLogLocked(
                record,
                AgentLogEntry(
                    timestamp = now,
                    status = event.status,
                    toolName = event.toolName,
                    filePath = normalizedFilePath,
                    message = logMsg,
                )
            )

            // When Manager completes (DONE), also mark any lingering active subagent cards as DONE so timers stop
            if (event.role == AgentRole.MANAGER && event.status == AgentStatus.DONE) {
                agentRecords.values.forEach { other ->
                    if (other.agentId != record.agentId && other.status.isActive) {
                        other.status = AgentStatus.DONE
                        other.finishedAt = now
                        other.updatedAt = now
                    }
                }
            }
        }
        notifyListenersOnEdt()
    }

    fun getAgentsSnapshot(): List<AgentState> {
        synchronized(stateLock) {
            return agentRecords.values.map { it.toSnapshot() }
        }
    }

    fun addListener(listener: Listener, parentDisposable: Disposable) {
        listeners.add(listener)
        Disposer.register(parentDisposable) {
            listeners.remove(listener)
        }
    }

    private fun countActiveAgents(): Int {
        synchronized(stateLock) {
            return agentRecords.values.count { it.status.isActive }
        }
    }

    private fun handleRunnerLine(line: String, isError: Boolean) {
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            val manager = agentRecords.getOrPut("manager") {
                MutableAgentRecord(
                    agentId = "manager",
                    agentName = "Manager",
                    role = AgentRole.MANAGER,
                    status = AgentStatus.RUNNING,
                    currentTask = "Running agy CLI...",
                    lastToolName = "agy",
                    startedAt = now,
                    finishedAt = null,
                    updatedAt = now,
                )
            }
            manager.updatedAt = now
            appendLogLocked(
                manager,
                AgentLogEntry(
                    timestamp = now,
                    status = manager.status,
                    toolName = if (isError) "agy:stderr" else "agy:stdout",
                    filePath = "",
                    message = line,
                )
            )
        }
        notifyListenersOnEdt()
    }

    private fun handleRunnerFinished(exitCode: Int, stoppedByUser: Boolean) {
        if (stoppedByUser) {
            notifyListenersOnEdt()
            return
        }
        val finalStatus = if (exitCode == 0) AgentStatus.DONE else AgentStatus.ERROR
        val finalTask = if (exitCode == 0) "Completed agy orchestration session" else "agy exited with error (code $exitCode)"
        recordEvent(
            AgentEvent(
                agentId = "manager",
                agentName = "Manager",
                role = AgentRole.MANAGER,
                status = finalStatus,
                currentTask = finalTask,
                toolName = "agy",
                filePath = "",
                message = "Process `agy` exited with code $exitCode.",
                timestamp = System.currentTimeMillis(),
            )
        )
    }

    private fun handleRunnerFailed(errorMessage: String) {
        recordEvent(
            AgentEvent(
                agentId = "manager",
                agentName = "Manager",
                role = AgentRole.MANAGER,
                status = AgentStatus.ERROR,
                currentTask = "Failed to start agy process",
                toolName = "agy",
                filePath = "",
                message = errorMessage,
                timestamp = System.currentTimeMillis(),
            )
        )
    }

    private fun normalizeProjectPath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return ""
        val basePath = project.basePath ?: return trimmed
        return try {
            val base = Path.of(basePath).normalize()
            val candidate = Path.of(trimmed)
            if (candidate.isAbsolute && candidate.normalize().startsWith(base)) {
                base.relativize(candidate.normalize()).toString().replace('\\', '/')
            } else {
                trimmed.replace('\\', '/')
            }
        } catch (_: Exception) {
            trimmed
        }
    }

    private fun appendLogLocked(record: MutableAgentRecord, entry: AgentLogEntry) {
        while (record.logs.size >= MAX_LOGS_PER_AGENT) {
            record.logs.removeFirst()
        }
        record.logs.addLast(entry)
    }

    private fun notifyListenersOnEdt() {
        val app = ApplicationManager.getApplication() ?: return
        val snapshot = getAgentsSnapshot()
        val port = activePort
        val running = isProcessRunning

        app.invokeLater(
            {
                if (project.isDisposed) return@invokeLater
                for (listener in listeners) {
                    listener.onSquadStateChanged(snapshot, port, running)
                }
            },
            ModalityState.any(),
        )
    }

    override fun dispose() {
        runner.stop()
        httpServer.stop()
        listeners.clear()
    }

    companion object {
        private const val MAX_LOGS_PER_AGENT = 500

        fun getInstance(project: Project): AgentMonitorProjectService = project.service()
    }
}
