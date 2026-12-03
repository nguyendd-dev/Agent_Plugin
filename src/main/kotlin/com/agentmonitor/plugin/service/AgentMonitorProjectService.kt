package com.agentmonitor.plugin.service

import com.agentmonitor.plugin.model.AgentEvent
import com.agentmonitor.plugin.model.AgentLogEntry
import com.agentmonitor.plugin.model.AgentRole
import com.agentmonitor.plugin.model.AgentState
import com.agentmonitor.plugin.model.AgentStatus
import com.agentmonitor.plugin.runner.AgyLaunchRequest
import com.agentmonitor.plugin.runner.AgyProcessRunner
import com.agentmonitor.plugin.server.AgentHttpEventServer
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Project-level orchestrator managing:
 * 1. Local HTTP Event Server (`127.0.0.1:<port>`)
 * 2. Live multi-agent squad state & timeline history (with 80ms EDT coalescing)
 * 3. Automatic `.agents/` workspace initialization, `agy` CLI execution & IDE Balloon notifications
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

    private val uiUpdatePending = AtomicBoolean(false)
    private val debounceScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "agent-squad-ui-coalescer").apply { isDaemon = true }
    }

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
        notifyListenersOnEdt(immediate = true)
        return port
    }

    fun restartServer(newPreferredPort: Int): Int {
        httpServer.stop()
        val port = httpServer.start(newPreferredPort)
        WorkspaceAgentInitializer.syncPortFile(project, port)
        notifyListenersOnEdt(immediate = true)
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
        notifyListenersOnEdt(immediate = true)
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
        settings.reasoningEffort = cleanRequest.reasoningEffort
        if (!cleanRequest.continueSession) {
            settings.lastManagerConversationId = ""
            settings.activeSessionGroupId = java.util.UUID.randomUUID().toString()
        } else if (settings.activeSessionGroupId.isBlank()) {
            settings.activeSessionGroupId = java.util.UUID.randomUUID().toString()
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

        appendPromptHistoryEntry(settings, resolvedRequest, settings.activeSessionGroupId)

        ApplicationManager.getApplication()?.invokeLater({
            if (!project.isDisposed) project.save()
        }, ModalityState.nonModal())

        val port = ensureServerStarted()
        WorkspaceAgentInitializer.initializeWorkspace(
            project = project,
            activePort = port,
            refreshVfs = true,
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
        notifyListenersOnEdt(immediate = true)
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
        notifyListenersOnEdt(immediate = true)
    }

    fun clearAgents() {
        synchronized(stateLock) {
            agentRecords.clear()
        }
        notifyListenersOnEdt(immediate = true)
    }

    private fun persistConversationIdToDisk(convId: String) {
        val basePath = project.basePath ?: return
        runCatching {
            val file = Path.of(basePath, ".agents", ".last-conversation-id")
            Files.createDirectories(file.parent)
            Files.writeString(file, "$convId\n")
        }
    }

    private fun readPersistedConversationId(): String {
        val basePath = project.basePath ?: return ""
        return runCatching {
            val file = Path.of(basePath, ".agents", ".last-conversation-id")
            if (Files.isRegularFile(file)) {
                Files.readString(file).trim()
            } else {
                ""
            }
        }.getOrDefault("")
    }

    private fun appendPromptHistoryEntry(
        settings: AgentMonitorSettings.State,
        request: AgyLaunchRequest,
        sessionGroupId: String,
    ) {
        val isScreenMode = request.targetScreenOrClass.isNotEmpty() || request.figmaNodeId.isNotEmpty()
        val entry = AgentMonitorSettings.PromptHistoryEntry(
            timestamp = System.currentTimeMillis(),
            modeTab = if (isScreenMode) 1 else 0,
            prdPath = request.prdPath,
            targetScreen = request.targetScreenOrClass,
            figmaUrl = request.figmaUrl,
            figmaNodeId = request.figmaNodeId,
            promptText = request.customPrompt,
            conversationId = request.resumeConversationId,
            sessionGroupId = sessionGroupId,
            isFollowUp = request.continueSession,
        )
        val last = settings.promptHistory.lastOrNull()
        val isDuplicate = last != null &&
            last.modeTab == entry.modeTab &&
            last.prdPath == entry.prdPath &&
            last.targetScreen == entry.targetScreen &&
            last.figmaUrl == entry.figmaUrl &&
            last.figmaNodeId == entry.figmaNodeId &&
            last.promptText == entry.promptText &&
            last.isFollowUp == entry.isFollowUp
        if (!isDuplicate) {
            settings.promptHistory.add(entry)
            while (settings.promptHistory.size > AgentMonitorSettings.MAX_PROMPT_HISTORY) {
                settings.promptHistory.removeAt(0)
            }
        }
    }

    fun getPromptHistory(): List<AgentMonitorSettings.PromptHistoryEntry> =
        AgentMonitorSettings.getInstance(project).state.promptHistory.toList()

    fun hasResumableSession(): Boolean {
        val state = AgentMonitorSettings.getInstance(project).state
        return state.lastManagerConversationId.isNotBlank() || readPersistedConversationId().isNotBlank()
    }

    fun startNewChatSession() {
        val state = AgentMonitorSettings.getInstance(project).state
        state.lastManagerConversationId = ""
        state.activeSessionGroupId = ""
        val basePath = project.basePath
        if (basePath != null) {
            runCatching { Files.deleteIfExists(Path.of(basePath, ".agents", ".last-conversation-id")) }
        }
        notifyListenersOnEdt(immediate = true)
    }

    /**
     * Deletes all chat turns belonging to a single session (`sessionGroupId` or `conversationId`),
     * leaving other sessions in history intact. Returns the number of removed chat entries.
     */
    fun clearSessionChats(
        targetSessionGroupId: String = "",
        targetConversationId: String = "",
    ): Int {
        val state = AgentMonitorSettings.getInstance(project).state
        val groupId = targetSessionGroupId.trim().ifEmpty { state.activeSessionGroupId.trim() }
        val convId = targetConversationId.trim().ifEmpty { state.lastManagerConversationId.trim() }

        val beforeCount = state.promptHistory.size
        when {
            groupId.isNotEmpty() -> {
                state.promptHistory.removeAll { it.sessionGroupId == groupId || (convId.isNotEmpty() && it.conversationId == convId) }
            }
            convId.isNotEmpty() -> {
                state.promptHistory.removeAll { it.conversationId == convId }
            }
            state.promptHistory.isNotEmpty() -> {
                val latestGroup = state.promptHistory.last().sessionGroupId
                if (latestGroup.isNotEmpty()) {
                    state.promptHistory.removeAll { it.sessionGroupId == latestGroup }
                } else {
                    state.promptHistory.removeAt(state.promptHistory.lastIndex)
                }
            }
        }
        val removedCount = beforeCount - state.promptHistory.size

        val deletedActiveSession = (groupId.isNotEmpty() && groupId == state.activeSessionGroupId) ||
            (convId.isNotEmpty() && convId == state.lastManagerConversationId) ||
            (groupId.isEmpty() && convId.isEmpty())
        if (deletedActiveSession) {
            state.lastManagerConversationId = ""
            state.activeSessionGroupId = ""
            val basePath = project.basePath
            if (basePath != null) {
                runCatching { Files.deleteIfExists(Path.of(basePath, ".agents", ".last-conversation-id")) }
            }
            synchronized(stateLock) {
                agentRecords.clear()
            }
        }

        notifyListenersOnEdt(immediate = true)
        return removedCount
    }

    fun clearPromptHistory() {
        AgentMonitorSettings.getInstance(project).state.promptHistory.clear()
        synchronized(stateLock) {
            agentRecords.clear()
        }
        startNewChatSession()
    }

    fun recordEvent(event: AgentEvent) {
        if (event.role == AgentRole.MANAGER && event.conversationId.isNotBlank()) {
            val convId = event.conversationId.trim()
            val state = AgentMonitorSettings.getInstance(project).state
            state.lastManagerConversationId = convId
            state.promptHistory.lastOrNull()?.let { latest ->
                if (latest.conversationId.isBlank()) {
                    latest.conversationId = convId
                }
            }
            persistConversationIdToDisk(convId)
        }
        val normalizedFilePath = normalizeProjectPath(event.filePath)
        synchronized(stateLock) {
            val now = event.timestamp.takeIf { it > 0 } ?: System.currentTimeMillis()
            val convId = event.conversationId.trim()
            val shortConv = convId.take(8)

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
            notifyListenersOnEdt(immediate = true)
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
        showCompletionBalloon(exitCode)
    }

    private fun showCompletionBalloon(exitCode: Int) {
        val app = ApplicationManager.getApplication() ?: return
        if (app.isUnitTestMode || project.isDisposed) return

        val snapshot = getAgentsSnapshot()
        val managerState = snapshot.firstOrNull { it.role == AgentRole.MANAGER } ?: snapshot.firstOrNull()
        val elapsedStr = managerState?.formattedElapsed() ?: "00:00"
        val totalFiles = snapshot.flatMap { it.modifiedFiles }.toSet().size
        val agentCount = snapshot.size

        val (title, content, type) = if (exitCode == 0) {
            Triple(
                "Agent Squad Completed ($elapsedStr)",
                "Finished across $agentCount agent(s) • $totalFiles file(s) touched.",
                NotificationType.INFORMATION,
            )
        } else {
            Triple(
                "Agent Squad Stopped with Error ($elapsedStr)",
                "Process `agy` exited with code $exitCode. Check Timeline Log for details.",
                NotificationType.ERROR,
            )
        }

        app.invokeLater({
            if (project.isDisposed) return@invokeLater
            runCatching {
                NotificationGroupManager.getInstance()
                    .getNotificationGroup("Agent Squad Monitor")
                    .createNotification(title, content, type)
                    .notify(project)
            }
        }, ModalityState.nonModal())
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

    /**
     * Coalesces rapid bursts of events into at most one Swing EDT update every 80ms
     * so high-frequency hooks or stdout chunks never lag the Android Studio UI thread.
     */
    private fun notifyListenersOnEdt(immediate: Boolean = false) {
        val app = ApplicationManager.getApplication() ?: return
        if (immediate || app.isUnitTestMode) {
            uiUpdatePending.set(false)
            dispatchSnapshotToEdt(app)
            return
        }
        if (uiUpdatePending.compareAndSet(false, true)) {
            try {
                debounceScheduler.schedule({
                    uiUpdatePending.set(false)
                    dispatchSnapshotToEdt(app)
                }, UI_DEBOUNCE_MS, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                uiUpdatePending.set(false)
                dispatchSnapshotToEdt(app)
            }
        }
    }

    private fun dispatchSnapshotToEdt(app: com.intellij.openapi.application.Application) {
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
        debounceScheduler.shutdownNow()
        runner.stop()
        httpServer.stop()
        listeners.clear()
    }

    companion object {
        private const val MAX_LOGS_PER_AGENT = 500
        private const val UI_DEBOUNCE_MS = 80L

        fun getInstance(project: Project): AgentMonitorProjectService = project.service()
    }
}
