package com.agentmonitor.plugin.ui

import com.agentmonitor.plugin.model.AgentState
import com.agentmonitor.plugin.runner.AgyLaunchRequest
import com.agentmonitor.plugin.service.AgentMonitorProjectService
import com.agentmonitor.plugin.service.AgentMonitorSettings
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.DefaultListCellRenderer
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.Timer

/**
 * Main Swing UI for the "Agent Squad Monitor" Tool Window.
 * All UI mutations strictly execute on the Swing Event Dispatch Thread (EDT).
 */
class AgentMonitorPanel(private val project: Project) : JBPanel<AgentMonitorPanel>(BorderLayout()), Disposable {

    private val monitorService = AgentMonitorProjectService.getInstance(project)
    private val settings = AgentMonitorSettings.getInstance(project)
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

    private val serverStatusLabel = JBLabel()
    private val statusFeedbackLabel = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    private val prdField = TextFieldWithBrowseButton().apply {
        (textField as? JBTextField)?.emptyText?.text = "Optional: docs/PRD.md or .pdf (click Browse)"
        text = settings.state.lastPrdPath
        addActionListener { choosePrdFile() }
    }

    private val targetScreenField = TextFieldWithBrowseButton().apply {
        (textField as? JBTextField)?.emptyText?.text = "Optional: Screen / Class / Activity / Layout to edit (e.g. AlarmActivity.kt)"
        text = settings.state.lastTargetScreen
        addActionListener { chooseTargetScreenOrClass() }
    }

    private val figmaUrlField = JBTextField().apply {
        emptyText.text = "https://www.figma.com/design/..."
        text = settings.state.lastFigmaOrNotes
    }

    private val figmaNodeIdField = JBTextField().apply {
        emptyText.text = "e.g. 124:582"
        text = settings.state.lastFigmaNodeId
        preferredSize = Dimension(JBUI.scale(125), preferredSize.height)
    }

    private val customPromptArea = JBTextArea(2, 20).apply {
        lineWrap = true
        wrapStyleWord = true
        font = JBUI.Fonts.label()
        emptyText.text = "Optional custom prompt (leave empty to run standard PRD / Figma / Target Screen workflow)"
        text = settings.state.lastCustomPrompt
    }

    private val setupAgentsButton = JButton("Setup .agents/", AllIconsCompat.setupIcon).apply {
        toolTipText = "Initialize .agents/ squad configs in this project without overwriting existing customized files"
        addActionListener { handleSetupAgents() }
    }

    private val startAgyButton = JButton("Start agy", AllIconsCompat.startIcon).apply {
        toolTipText = "Ensure .agents/ is ready and start `agy` with PRD, Target Screen, Figma & Custom Prompt context"
        addActionListener { handleStartAgy() }
    }

    private val stopButton = JButton("Stop", AllIconsCompat.stopIcon).apply {
        toolTipText = "Stop the running `agy` CLI process"
        isEnabled = false
        addActionListener { monitorService.stopAgy() }
    }

    private val clearButton = JButton("Clear", AllIconsCompat.clearIcon).apply {
        toolTipText = "Clear agent dashboard cards and timeline logs"
        addActionListener { handleClear() }
    }

    private val settingsButton = JButton(AllIconsCompat.settingsIcon).apply {
        toolTipText = "Configure HTTP Port, agy executable & CLI flags (e.g. --dangerously-skip-permissions)"
        addActionListener {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, AgentMonitorConfigurable::class.java)
        }
    }

    private val agentListModel = DefaultListModel<AgentState>()
    private val agentList = JBList(agentListModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = AgentCardCellRenderer()
        emptyText.setText("No active agents yet.")
        emptyText.appendSecondaryText(
            "Click 'Start agy' or POST test events to /events",
            SimpleTextAttributes.GRAYED_ATTRIBUTES,
            null,
        )
        addListSelectionListener { e ->
            if (!e.valueIsAdjusting) {
                selectedAgentId = selectedValue?.agentId
                renderSelectedAgentDetails()
            }
        }
    }

    private val detailHeaderLabel = JBLabel("Select an agent card above to inspect its timeline & modified files.").apply {
        font = JBUI.Fonts.label().deriveFont(Font.BOLD)
        border = JBUI.Borders.empty(6, 8)
    }

    private val timelineArea = JBTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = Font(Font.MONOSPACED, Font.PLAIN, JBUI.Fonts.label().size)
        margin = JBUI.insets(8)
    }

    private val modifiedFilesModel = DefaultListModel<String>()
    private val modifiedFilesList = JBList(modifiedFilesModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        emptyText.text = "No modified files recorded for this agent yet."
        cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ) = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus).apply {
                icon = AllIconsCompat.fileIcon
                border = JBUI.Borders.empty(4, 8)
            }
        }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val index = locationToIndex(e.point)
                if (index >= 0) {
                    val path = model.getElementAt(index)
                    openFileInEditor(path)
                }
            }
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    selectedValue?.let { openFileInEditor(it) }
                }
            }
        })
    }

    private val detailTabs = JBTabbedPane().apply {
        addTab("Timeline Log", JBScrollPane(timelineArea))
        addTab("Modified Files (0)", JBScrollPane(modifiedFilesList))
    }

    private var selectedAgentId: String? = null

    // 1-second Swing EDT timer to refresh live elapsed duration for RUNNING / WAITING_APPROVAL cards
    private val liveClockTimer = Timer(1000) {
        val hasActive = (0 until agentListModel.size()).any { idx ->
            agentListModel.getElementAt(idx).status.isActive
        }
        if (hasActive) {
            agentList.repaint()
        }
    }

    init {
        border = JBUI.Borders.empty()
        add(buildControlHeader(), BorderLayout.NORTH)
        add(buildMainSplitContent(), BorderLayout.CENTER)

        monitorService.addListener(
            object : AgentMonitorProjectService.Listener {
                override fun onSquadStateChanged(
                    agents: List<AgentState>,
                    activePort: Int,
                    processRunning: Boolean,
                ) {
                    runOnEdt {
                        applySquadSnapshot(agents, activePort, processRunning)
                    }
                }
            },
            this,
        )

        val initialPort = monitorService.ensureServerStarted()
        runOnEdt {
            applySquadSnapshot(
                agents = monitorService.getAgentsSnapshot(),
                activePort = initialPort,
                processRunning = monitorService.isProcessRunning,
            )
        }
        liveClockTimer.start()
    }

    private fun buildControlHeader(): JComponent {
        val statusBar = JPanel(BorderLayout(8, 0)).apply {
            border = JBUI.Borders.empty(6, 10, 2, 10)
            add(serverStatusLabel, BorderLayout.WEST)
            add(statusFeedbackLabel, BorderLayout.EAST)
        }

        val figmaNodePanel = JPanel(BorderLayout(4, 0)).apply {
            add(JBLabel("Node ID:"), BorderLayout.WEST)
            add(figmaNodeIdField, BorderLayout.CENTER)
        }
        val figmaCombinedRow = JPanel(BorderLayout(8, 0)).apply {
            add(figmaUrlField, BorderLayout.CENTER)
            add(figmaNodePanel, BorderLayout.EAST)
        }

        val promptScroll = JBScrollPane(customPromptArea).apply {
            preferredSize = Dimension(100, JBUI.scale(52))
            minimumSize = Dimension(100, JBUI.scale(44))
        }

        val formPanel = FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("PRD File:"), prdField, 1, false)
            .addLabeledComponent(JBLabel("Target Screen:"), targetScreenField, 1, false)
            .addLabeledComponent(JBLabel("Figma URL:"), figmaCombinedRow, 1, false)
            .addLabeledComponent(JBLabel("Custom Prompt:"), promptScroll, 1, false)
            .panel.apply {
                border = JBUI.Borders.empty(4, 10, 4, 10)
            }

        val leftButtons = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(startAgyButton)
            add(stopButton)
            add(clearButton)
        }
        val rightButtons = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            add(setupAgentsButton)
            add(settingsButton)
        }
        val toolbarRow = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(2, 6, 8, 6)
            add(leftButtons, BorderLayout.WEST)
            add(rightButtons, BorderLayout.EAST)
        }

        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0)
            add(statusBar, BorderLayout.NORTH)
            add(formPanel, BorderLayout.CENTER)
            add(toolbarRow, BorderLayout.SOUTH)
        }
    }

    private fun buildMainSplitContent(): JComponent {
        val dashboardHeader = JBLabel("Live Agent Squad").apply {
            font = JBUI.Fonts.label().deriveFont(Font.BOLD)
            border = JBUI.Borders.empty(6, 10)
        }
        val dashboardPane = JPanel(BorderLayout()).apply {
            add(dashboardHeader, BorderLayout.NORTH)
            add(JBScrollPane(agentList).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }

        val detailPane = JPanel(BorderLayout()).apply {
            add(detailHeaderLabel, BorderLayout.NORTH)
            add(detailTabs, BorderLayout.CENTER)
        }

        return JBSplitter(true, 0.45f).apply {
            firstComponent = dashboardPane
            secondComponent = detailPane
            dividerWidth = JBUI.scale(5)
        }
    }

    private fun choosePrdFile() {
        val descriptor = FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
            .withTitle("Select PRD / Specification File")
            .withDescription("Choose a PRD file (.md, .pdf, .txt, ...) to provide requirements context to the Manager Agent")
        val baseDir = project.basePath?.let { LocalFileSystem.getInstance().findFileByIoFile(File(it)) }
        FileChooser.chooseFile(descriptor, project, baseDir) { virtualFile ->
            runOnEdt {
                prdField.text = toDisplayPath(virtualFile.path)
            }
        }
    }

    private fun chooseTargetScreenOrClass() {
        val descriptor = FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
            .withTitle("Select Target Screen / Class / Activity / Layout")
            .withDescription("Choose an Activity, Fragment, Composable Screen (.kt/.java), or XML Layout file to modify")

        val initialDir = project.basePath?.let { base ->
            val candidates = listOf(
                File(base, "app/src/main"),
                File(base, "src/main"),
                File(base),
            )
            val existing = candidates.firstOrNull { it.isDirectory } ?: File(base)
            LocalFileSystem.getInstance().findFileByIoFile(existing)
        }

        FileChooser.chooseFile(descriptor, project, initialDir) { virtualFile ->
            runOnEdt {
                targetScreenField.text = toDisplayPath(virtualFile.path)
            }
        }
    }

    private fun toDisplayPath(chosenPath: String): String {
        val basePath = project.basePath ?: return chosenPath
        return runCatching {
            val rel = Path.of(basePath).relativize(Path.of(chosenPath)).toString().replace('\\', '/')
            if (!rel.startsWith("..")) rel else chosenPath
        }.getOrDefault(chosenPath)
    }

    private fun handleSetupAgents() {
        val result = monitorService.setupWorkspaceTemplates()
        if (result == null) {
            Messages.showWarningDialog(
                project,
                "Could not resolve the current project directory path.",
                "Agent Squad Monitor",
            )
            return
        }
        val summary = buildString {
            append("Synced `.agents/plugin-port` = ${result.activePort}. ")
            if (result.createdFiles.isNotEmpty()) {
                append("Created ${result.createdFiles.size} template file(s): ${result.createdFiles.joinToString()}. ")
            }
            if (result.skippedExistingFiles.isNotEmpty()) {
                append("Preserved ${result.skippedExistingFiles.size} existing file(s).")
            }
        }
        statusFeedbackLabel.text = "✓ `.agents/` ready (port ${result.activePort})"
        statusFeedbackLabel.toolTipText = summary
    }

    private fun handleStartAgy() {
        statusFeedbackLabel.text = "Initializing `.agents/` & launching `agy`..."
        monitorService.startAgy(
            AgyLaunchRequest(
                prdPath = prdField.text,
                figmaUrl = figmaUrlField.text,
                figmaNodeId = figmaNodeIdField.text,
                targetScreenOrClass = targetScreenField.text,
                customPrompt = customPromptArea.text,
            )
        )
    }

    private fun handleClear() {
        if (monitorService.isProcessRunning) {
            monitorService.stopAgy()
        }
        selectedAgentId = null
        monitorService.clearAgents()
        statusFeedbackLabel.text = ""
    }

    private fun applySquadSnapshot(
        agents: List<AgentState>,
        activePort: Int,
        processRunning: Boolean,
    ) {
        if (activePort > 0) {
            serverStatusLabel.text = "● Server: http://127.0.0.1:$activePort"
            serverStatusLabel.foreground = JBColor(Color(0x2E7D32), Color(0x66BB6A))
        } else {
            serverStatusLabel.text = "○ Server: Offline"
            serverStatusLabel.foreground = JBColor.RED
        }

        stopButton.isEnabled = processRunning
        startAgyButton.text = if (processRunning) "Restart agy" else "Start agy"

        val previousSelection = selectedAgentId ?: agentList.selectedValue?.agentId
        agentListModel.clear()
        agents.forEach { agentListModel.addElement(it) }

        if (agents.isNotEmpty()) {
            val targetIdx = agents.indexOfFirst { it.agentId == previousSelection }
                .let { if (it >= 0) it else 0 }
            agentList.selectedIndex = targetIdx
            selectedAgentId = agents[targetIdx].agentId
        } else {
            selectedAgentId = null
        }

        renderSelectedAgentDetails()
    }

    private fun renderSelectedAgentDetails() {
        val selected = agentList.selectedValue
        if (selected == null) {
            detailHeaderLabel.text = "Select an agent card above to inspect its timeline & modified files."
            timelineArea.text = ""
            modifiedFilesModel.clear()
            detailTabs.setTitleAt(1, "Modified Files (0)")
            return
        }

        detailHeaderLabel.text =
            "${selected.agentName} (${selected.role.wireName}) — [${selected.status.label}] — ${selected.currentTask}"

        val formattedLogs = buildString {
            for (entry in selected.logs) {
                val ts = timeFormatter.format(Instant.ofEpochMilli(entry.timestamp))
                append('[').append(ts).append("] ")
                append('[').append(entry.status.name).append(']')
                if (entry.toolName.isNotBlank()) {
                    append(" (").append(entry.toolName).append(')')
                }
                append(' ').append(entry.message)
                if (entry.filePath.isNotBlank() && !entry.message.contains(entry.filePath)) {
                    append(" -> ").append(entry.filePath)
                }
                append('\n')
            }
        }
        if (timelineArea.text != formattedLogs) {
            timelineArea.text = formattedLogs
            timelineArea.caretPosition = timelineArea.document.length
        }

        modifiedFilesModel.clear()
        selected.modifiedFiles.forEach { modifiedFilesModel.addElement(it) }
        detailTabs.setTitleAt(1, "Modified Files (${selected.modifiedFiles.size})")
    }

    private fun openFileInEditor(rawPath: String) {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return

        val candidateFile = File(trimmed).let { file ->
            if (file.isAbsolute) {
                file
            } else {
                val base = project.basePath
                if (base != null) File(base, trimmed) else file
            }
        }

        val virtualFile = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(candidateFile)
        if (virtualFile != null && virtualFile.isValid && !virtualFile.isDirectory) {
            FileEditorManager.getInstance(project).openFile(virtualFile, true)
        } else {
            Messages.showInfoMessage(
                project,
                "File not found on disk:\n${candidateFile.absolutePath}",
                "Agent Squad Monitor",
            )
        }
    }

    private fun runOnEdt(action: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app == null || app.isDispatchThread) {
            if (!project.isDisposed) action()
        } else {
            app.invokeLater {
                if (!project.isDisposed) action()
            }
        }
    }

    override fun dispose() {
        liveClockTimer.stop()
    }
}
