package com.agentmonitor.plugin.ui

import com.agentmonitor.plugin.model.AgentLogEntry
import com.agentmonitor.plugin.model.AgentState
import com.agentmonitor.plugin.runner.AgyLaunchRequest
import com.agentmonitor.plugin.service.AgentMonitorProjectService
import com.agentmonitor.plugin.service.AgentMonitorSettings
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBCheckBox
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
import javax.swing.event.DocumentEvent

/**
 * Main Swing UI for the "Agent Squad Monitor" Tool Window (v11).
 * Includes:
 * - Two-tab workflow selector ("1. Full Project" vs "2. Edit Screen / Small Feature")
 * - 1-Click Quick Preset prompt templates (Reskin Only, Git Merge, Bug Fix, Full Feature)
 * - Effort selector (`default | low | medium | high | xhigh | max`)
 * - Incremental log rendering & native side-by-side Git Diff viewer in the Modified Files tab
 */
class AgentMonitorPanel(private val project: Project) : JBPanel<AgentMonitorPanel>(BorderLayout()), Disposable {

    private val monitorService = AgentMonitorProjectService.getInstance(project)
    private val settings = AgentMonitorSettings.getInstance(project)
    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())
    private val nodeIdRegex = Regex("""node-id=([0-9]+[-:][0-9]+)""", RegexOption.IGNORE_CASE)

    private val serverStatusLabel = JBLabel()
    private val statusFeedbackLabel = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    // =========================================================================
    // TAB 1: Full Project / PRD Mode Controls
    // =========================================================================
    private val prdField = TextFieldWithBrowseButton().apply {
        (textField as? JBTextField)?.emptyText?.text = "Optional: Select PRD document (.md, .pdf, .txt) — click folder icon to browse"
        text = settings.state.lastPrdPath
        addActionListener { choosePrdFile() }
    }

    private val fullFigmaUrlField = JBTextField().apply {
        emptyText.text = "https://www.figma.com/design/... (Full app or flow design URL)"
        text = settings.state.lastFigmaOrNotes
    }

    private val fullCustomPromptArea = JBTextArea(2, 20).apply {
        lineWrap = true
        wrapStyleWord = true
        font = JBUI.Fonts.label()
        emptyText.text = "Enter prompt or follow-up feedback (Ctrl+Enter to send; auto-clears after launch)"
        text = settings.state.lastCustomPrompt
        installCtrlEnterShortcut(this)
    }

    // =========================================================================
    // TAB 2: Edit Single Screen / Feature Mode Controls
    // =========================================================================
    private val targetScreenField = TextFieldWithBrowseButton().apply {
        (textField as? JBTextField)?.emptyText?.text = "Pick Activity / Fragment / Composable / Layout (e.g. HomeInfoFragment.kt)"
        text = settings.state.lastTargetScreen
        addActionListener { chooseTargetScreenOrClass() }
    }

    private val useActiveEditorFileButton = JButton("Current File").apply {
        toolTipText = "Auto-fill with the file currently open in the Android Studio editor"
        addActionListener { fillFromActiveEditorFile() }
    }

    private val screenFigmaNodeIdField = JBTextField().apply {
        emptyText.text = "e.g. 124:582 or 124-582 (Specific Figma Frame / Component Node ID)"
        text = settings.state.lastFigmaNodeId
    }

    private val screenFigmaUrlField = JBTextField().apply {
        emptyText.text = "https://www.figma.com/design/... (Paste node link to auto-extract Node ID)"
        text = settings.state.lastFigmaOrNotes
        document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                val match = nodeIdRegex.find(text)
                if (match != null && screenFigmaNodeIdField.text.isBlank()) {
                    screenFigmaNodeIdField.text = match.groupValues[1].replace('-', ':')
                }
            }
        })
    }

    private val screenEditPromptArea = JBTextArea(2, 20).apply {
        lineWrap = true
        wrapStyleWord = true
        font = JBUI.Fonts.label()
        emptyText.text = "Describe what to change or follow-up feedback (Ctrl+Enter to send; auto-clears after launch)..."
        text = settings.state.lastScreenEditPrompt
        installCtrlEnterShortcut(this)
    }

    private val modeTabs = JBTabbedPane().apply {
        addTab("1. Full Project (PRD & Figma)", buildFullProjectTabPanel())
        addTab("2. Edit Screen / Small Feature", buildSingleScreenTabPanel())
        selectedIndex = settings.state.lastSelectedModeTab.coerceIn(0, 1)
        addChangeListener {
            settings.state.lastSelectedModeTab = selectedIndex
            if (selectedIndex == 1 && screenFigmaUrlField.text.isBlank() && fullFigmaUrlField.text.isNotBlank()) {
                screenFigmaUrlField.text = fullFigmaUrlField.text
            } else if (selectedIndex == 0 && fullFigmaUrlField.text.isBlank() && screenFigmaUrlField.text.isNotBlank()) {
                fullFigmaUrlField.text = screenFigmaUrlField.text
            }
            updateStartButtonLabel(monitorService.isProcessRunning)
        }
    }

    // =========================================================================
    // Action Toolbar Buttons
    // =========================================================================
    private val setupAgentsButton = JButton("Setup .agents/", AllIconsCompat.setupIcon).apply {
        toolTipText = "Initialize or update .agents/ squad configs in this project"
        addActionListener { handleSetupAgents() }
    }

    // =========================================================================
    // Prompt History Navigation (◀ Prev / Next ▶ / + New Chat)
    // =========================================================================
    private var historyCursor: Int = settings.state.promptHistory.size
    private var draftPromptText: String = ""
    private var selectedHistoryConversationId: String = ""
    private var selectedHistorySessionGroupId: String = ""

    private val prevPromptButton = JButton("Prev", AllIconsCompat.prevIcon).apply {
        toolTipText = "Load previous prompt & session from chat history so you can inspect or edit it"
        addActionListener { navigateHistory(-1) }
    }

    private val nextPromptButton = JButton("Next", AllIconsCompat.nextIcon).apply {
        toolTipText = "Move forward in chat history or return to the blank New Chat box"
        addActionListener { navigateHistory(+1) }
    }

    private val newChatButton = JButton("New Chat", AllIconsCompat.newChatIcon).apply {
        toolTipText = "Clear prompt and start a fresh conversation (disconnect from previous session context)"
        addActionListener { handleNewChat() }
    }

    private val clearSessionButton = JButton("Clear Session", AllIconsCompat.clearIcon).apply {
        toolTipText = "Delete all chat prompts belonging to this session (keeps other sessions intact)"
        addActionListener { handleClearSession() }
    }

    private val historyPositionLabel = JBLabel("New Chat").apply {
        foreground = UIUtil.getContextHelpForeground()
        font = JBUI.Fonts.smallFont()
    }

    private val startAgyButton = JButton("Start Full Flow", AllIconsCompat.startIcon).apply {
        toolTipText = "Start a brand-new `agy` squad session using the active tab's inputs"
        addActionListener { handleStartAgy(continueSession = false) }
    }

    private val continueButton = JButton("Reply / Continue", AllIconsCompat.continueIcon).apply {
        toolTipText = "Send follow-up feedback to the current Manager conversation (or resume if interrupted)"
        addActionListener { handleStartAgy(continueSession = true) }
    }

    private val stopButton = JButton("Stop", AllIconsCompat.stopIcon).apply {
        toolTipText = "Stop the running `agy` CLI process"
        isEnabled = false
        addActionListener { monitorService.stopAgy() }
    }

    private val clearButton = JButton("Clear", AllIconsCompat.clearIcon).apply {
        toolTipText = "Clear all input fields, agent dashboard cards, and timeline logs"
        addActionListener { handleClear() }
    }

    private val autoApproveCheckBox = JBCheckBox("Auto-approve", settings.state.autoApproveTools).apply {
        toolTipText = "Pass --dangerously-skip-permissions so headless `agy` can call Figma MCP, edit files, and run Gradle"
        addActionListener {
            settings.state.autoApproveTools = isSelected
        }
    }

    private val effortOptions = arrayOf("default", "low", "medium", "high", "xhigh", "max")
    private val effortComboBox = ComboBox(effortOptions).apply {
        toolTipText = "Reasoning effort (--effort): use 'medium' for fast reskin/merge, 'high' for complex architecture"
        selectedItem = settings.state.reasoningEffort.ifBlank { "default" }
        addActionListener {
            settings.state.reasoningEffort = (selectedItem as? String) ?: "default"
        }
    }

    private val settingsButton = JButton(AllIconsCompat.settingsIcon).apply {
        toolTipText = "Configure HTTP Port, agy executable & CLI flags"
        addActionListener {
            ShowSettingsUtil.getInstance().showSettingsDialog(project, AgentMonitorConfigurable::class.java)
        }
    }

    // =========================================================================
    // Live Squad Dashboard & Details
    // =========================================================================
    private val agentListModel = DefaultListModel<AgentState>()
    private val agentList = JBList(agentListModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = AgentCardCellRenderer()
        emptyText.setText("No active agents yet.")
        emptyText.appendSecondaryText(
            "Choose a mode tab above and click Start, or POST test events to /events",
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

    private var lastRenderedAgentId: String? = null
    private var lastRenderedLogCount: Int = 0
    private var lastRenderedFirstTimestamp: Long = -1L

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
                    if (e.clickCount >= 2) {
                        showGitDiffForFile(path)
                    } else {
                        openFileInEditor(path)
                    }
                }
            }
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) {
                    selectedValue?.let { openFileInEditor(it) }
                } else if (e.keyCode == KeyEvent.VK_D && e.isControlDown) {
                    selectedValue?.let { showGitDiffForFile(it) }
                }
            }
        })
    }

    private val openSelectedFileButton = JButton("Open File", AllIconsCompat.fileIcon).apply {
        toolTipText = "Open the selected file in the Android Studio editor (Single-Click / Enter)"
        addActionListener {
            modifiedFilesList.selectedValue?.let { openFileInEditor(it) }
        }
    }

    private val showGitDiffButton = JButton("Show Git Diff", AllIconsCompat.diffIcon).apply {
        toolTipText = "Compare the selected file against Git HEAD in Android Studio's side-by-side Diff Viewer (Double-Click / Ctrl+D)"
        addActionListener {
            val target = modifiedFilesList.selectedValue
                ?: modifiedFilesModel.elements().asSequence().firstOrNull()
            if (target != null) {
                showGitDiffForFile(target)
            }
        }
    }

    private val detailTabs = JBTabbedPane().apply {
        addTab("Timeline Log", JBScrollPane(timelineArea))
        addTab("Modified Files (0)", buildModifiedFilesTabPanel())
    }

    private var selectedAgentId: String? = null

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
        updateStartButtonLabel(false)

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

    private fun buildModifiedFilesTabPanel(): JComponent {
        val actionBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
            border = JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0)
            add(openSelectedFileButton)
            add(showGitDiffButton)
            add(JBLabel(" (Click to open • Double-click for Git Diff)").apply {
                foreground = UIUtil.getContextHelpForeground()
                font = JBUI.Fonts.smallFont()
            })
        }
        return JPanel(BorderLayout()).apply {
            add(actionBar, BorderLayout.NORTH)
            add(JBScrollPane(modifiedFilesList).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }
    }

    private fun buildFullProjectTabPanel(): JComponent {
        val promptScroll = JBScrollPane(fullCustomPromptArea).apply {
            preferredSize = Dimension(100, JBUI.scale(52))
            minimumSize = Dimension(100, JBUI.scale(44))
        }
        return FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("PRD Document:"), prdField, 1, false)
            .addLabeledComponent(JBLabel("Figma File URL:"), fullFigmaUrlField, 1, false)
            .addLabeledComponent(JBLabel("Custom Prompt:"), promptScroll, 1, false)
            .panel.apply {
                border = JBUI.Borders.empty(6, 10, 6, 10)
            }
    }

    private fun buildSingleScreenTabPanel(): JComponent {
        val targetRow = JPanel(BorderLayout(6, 0)).apply {
            add(targetScreenField, BorderLayout.CENTER)
            add(useActiveEditorFileButton, BorderLayout.EAST)
        }
        val promptScroll = JBScrollPane(screenEditPromptArea).apply {
            preferredSize = Dimension(100, JBUI.scale(52))
            minimumSize = Dimension(100, JBUI.scale(44))
        }
        return FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("Target Screen:"), targetRow, 1, false)
            .addLabeledComponent(JBLabel("Figma Node ID:"), screenFigmaNodeIdField, 1, false)
            .addLabeledComponent(JBLabel("Figma File URL:"), screenFigmaUrlField, 1, false)
            .addLabeledComponent(JBLabel("What to Change:"), promptScroll, 1, false)
            .panel.apply {
                border = JBUI.Borders.empty(6, 10, 6, 10)
            }
    }

    private fun buildControlHeader(): JComponent {
        val statusBar = JPanel(BorderLayout(8, 0)).apply {
            border = JBUI.Borders.empty(6, 10, 2, 10)
            add(serverStatusLabel, BorderLayout.WEST)
            add(statusFeedbackLabel, BorderLayout.EAST)
        }

        val historyLeft = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            add(prevPromptButton)
            add(nextPromptButton)
            add(newChatButton)
            add(clearSessionButton)
        }
        val historyBar = JPanel(BorderLayout(8, 0)).apply {
            border = JBUI.Borders.empty(2, 6, 2, 10)
            add(historyLeft, BorderLayout.WEST)
            add(historyPositionLabel, BorderLayout.EAST)
        }

        val topStack = JPanel(BorderLayout()).apply {
            add(statusBar, BorderLayout.NORTH)
            add(historyBar, BorderLayout.SOUTH)
        }

        val leftButtons = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            add(startAgyButton)
            add(continueButton)
            add(stopButton)
            add(clearButton)
            add(autoApproveCheckBox)
            add(JBLabel(" |  Effort:"))
            add(effortComboBox)
        }
        val rightButtons = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply {
            add(setupAgentsButton)
            add(settingsButton)
        }
        val toolbarRow = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(4, 6, 8, 6)
            add(leftButtons, BorderLayout.WEST)
            add(rightButtons, BorderLayout.EAST)
        }

        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0)
            add(topStack, BorderLayout.NORTH)
            add(modeTabs, BorderLayout.CENTER)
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

    private fun updateStartButtonLabel(processRunning: Boolean) {
        val isScreenMode = modeTabs.selectedIndex == 1
        startAgyButton.text = when {
            processRunning && isScreenMode -> "Restart Screen Edit"
            processRunning -> "Restart Full Flow"
            isScreenMode -> "Run Screen Edit"
            else -> "Start Full Flow"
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

    private fun fillFromActiveEditorFile() {
        val selectedFile = FileEditorManager.getInstance(project).selectedFiles.firstOrNull()
        if (selectedFile == null) {
            Messages.showInfoMessage(
                project,
                "No file is currently open in the Android Studio editor.\nOpen an Activity, Fragment, Composable, or XML layout first, or use the Browse button.",
                "Agent Squad Monitor",
            )
            return
        }
        targetScreenField.text = toDisplayPath(selectedFile.path)
    }

    private fun toDisplayPath(chosenPath: String): String {
        val basePath = project.basePath ?: return chosenPath
        return runCatching {
            val rel = Path.of(basePath).relativize(Path.of(chosenPath)).toString().replace('\\', '/')
            if (!rel.startsWith("..")) rel else chosenPath
        }.getOrDefault(chosenPath)
    }

    private fun handleSetupAgents() {
        var result = monitorService.setupWorkspaceTemplates(overwriteTemplates = false)
        if (result == null) {
            Messages.showWarningDialog(
                project,
                "Could not resolve the current project directory path.",
                "Agent Squad Monitor",
            )
            return
        }
        if (result.createdFiles.isEmpty() && result.skippedExistingFiles.isNotEmpty()) {
            val choice = Messages.showYesNoDialog(
                project,
                "All `.agents/` files already exist in this project (port synced to ${result.activePort}).\n\n" +
                    "Do you want to update `.agents/` with the latest templates bundled in the plugin?",
                "Setup .agents/ Templates",
                "Update Templates",
                "Keep Existing",
                Messages.getQuestionIcon(),
            )
            if (choice == Messages.YES) {
                result = monitorService.setupWorkspaceTemplates(overwriteTemplates = true) ?: return
            }
        }
        val summary = buildString {
            append("Synced `.agents/plugin-port` = ${result.activePort}. ")
            if (result.createdFiles.isNotEmpty()) {
                append("Updated/created ${result.createdFiles.size} file(s): ${result.createdFiles.joinToString()}. ")
            }
            if (result.skippedExistingFiles.isNotEmpty()) {
                append("Preserved ${result.skippedExistingFiles.size} existing file(s).")
            }
        }
        statusFeedbackLabel.text = "✓ `.agents/` ready (port ${result.activePort})"
        statusFeedbackLabel.toolTipText = summary
    }

    private fun handleStartAgy(continueSession: Boolean = false) {
        val isScreenMode = modeTabs.selectedIndex == 1
        if (!continueSession) {
            if (isScreenMode) {
                if (
                    targetScreenField.text.isBlank() &&
                    screenFigmaNodeIdField.text.isBlank() &&
                    screenFigmaUrlField.text.isBlank() &&
                    screenEditPromptArea.text.isBlank()
                ) {
                    Messages.showWarningDialog(
                        project,
                        "Please provide at least a Target Screen, Figma Node ID/URL, or describe what to change before starting.",
                        "Agent Squad Monitor — Missing Input",
                    )
                    return
                }
            } else {
                if (
                    prdField.text.isBlank() &&
                    fullFigmaUrlField.text.isBlank() &&
                    fullCustomPromptArea.text.isBlank()
                ) {
                    Messages.showWarningDialog(
                        project,
                        "Please provide at least a PRD file, Figma URL, or Custom Prompt before starting.",
                        "Agent Squad Monitor — Missing Input",
                    )
                    return
                }
            }
        }

        statusFeedbackLabel.text = when {
            continueSession -> "Resuming interrupted `agy` session..."
            isScreenMode -> "Launching targeted screen edit via `agy`..."
            else -> "Launching full project flow via `agy`..."
        }

        val selectedEffort = (effortComboBox.selectedItem as? String) ?: "default"
        val request = if (isScreenMode) {
            val rawNodeInput = screenFigmaNodeIdField.text.trim()
            val extractedNode = nodeIdRegex.find(rawNodeInput)?.groupValues?.get(1)
                ?: nodeIdRegex.find(screenFigmaUrlField.text)?.groupValues?.get(1)
                ?: rawNodeInput
            AgyLaunchRequest(
                prdPath = "",
                figmaUrl = screenFigmaUrlField.text,
                figmaNodeId = extractedNode,
                targetScreenOrClass = targetScreenField.text,
                customPrompt = screenEditPromptArea.text,
                autoApproveTools = autoApproveCheckBox.isSelected,
                reasoningEffort = selectedEffort,
                continueSession = continueSession,
                resumeConversationId = if (continueSession) selectedHistoryConversationId else "",
            )
        } else {
            AgyLaunchRequest(
                prdPath = prdField.text,
                figmaUrl = fullFigmaUrlField.text,
                figmaNodeId = "",
                targetScreenOrClass = "",
                customPrompt = fullCustomPromptArea.text,
                autoApproveTools = autoApproveCheckBox.isSelected,
                reasoningEffort = selectedEffort,
                continueSession = continueSession,
                resumeConversationId = if (continueSession) selectedHistoryConversationId else "",
            )
        }

        monitorService.startAgy(request)

        // Auto-clear prompt box after launching so user can immediately type follow-up refinements
        // while the launched prompt is safely stored in history (accessible via ◀ Prev / Next ▶).
        draftPromptText = ""
        selectedHistoryConversationId = ""
        selectedHistorySessionGroupId = ""
        if (isScreenMode) {
            screenEditPromptArea.text = ""
            settings.state.lastScreenEditPrompt = ""
        } else {
            fullCustomPromptArea.text = ""
            settings.state.lastCustomPrompt = ""
        }
        historyCursor = monitorService.getPromptHistory().size
        refreshHistoryControls()
    }

    private fun handleClear() {
        if (monitorService.isProcessRunning) {
            monitorService.stopAgy()
        }
        prdField.text = ""
        fullFigmaUrlField.text = ""
        fullCustomPromptArea.text = ""
        targetScreenField.text = ""
        screenFigmaNodeIdField.text = ""
        screenFigmaUrlField.text = ""
        screenEditPromptArea.text = ""

        settings.state.apply {
            lastPrdPath = ""
            lastFigmaOrNotes = ""
            lastFigmaNodeId = ""
            lastTargetScreen = ""
            lastCustomPrompt = ""
            lastScreenEditPrompt = ""
        }

        draftPromptText = ""
        selectedHistoryConversationId = ""
        selectedHistorySessionGroupId = ""
        historyCursor = monitorService.getPromptHistory().size
        selectedAgentId = null
        lastRenderedAgentId = null
        lastRenderedLogCount = 0
        lastRenderedFirstTimestamp = -1L
        monitorService.clearAgents()
        statusFeedbackLabel.text = ""
        refreshHistoryControls()
    }

    private fun installCtrlEnterShortcut(area: JBTextArea) {
        area.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER && (e.isControlDown || e.isMetaDown)) {
                    e.consume()
                    if (!monitorService.isProcessRunning) {
                        val useFollowUp = monitorService.hasResumableSession() || selectedHistoryConversationId.isNotBlank()
                        handleStartAgy(continueSession = useFollowUp)
                    }
                }
            }
        })
    }

    private fun activePromptArea(): JBTextArea =
        if (modeTabs.selectedIndex == 1) screenEditPromptArea else fullCustomPromptArea

    private fun navigateHistory(delta: Int) {
        val history = monitorService.getPromptHistory()
        if (history.isEmpty()) {
            historyCursor = 0
            refreshHistoryControls()
            return
        }

        // Save unsaved draft before leaving the blank "New Chat" slot
        if (historyCursor >= history.size) {
            draftPromptText = activePromptArea().text
        }

        val nextCursor = (historyCursor + delta).coerceIn(0, history.size)
        if (nextCursor == historyCursor) return
        historyCursor = nextCursor

        if (historyCursor >= history.size) {
            // Returned to the "New Chat" slot
            selectedHistoryConversationId = ""
            selectedHistorySessionGroupId = ""
            activePromptArea().text = draftPromptText
        } else {
            val entry = history[historyCursor]
            selectedHistoryConversationId = entry.conversationId
            selectedHistorySessionGroupId = entry.sessionGroupId
            val targetTab = entry.modeTab.coerceIn(0, 1)
            if (modeTabs.selectedIndex != targetTab) {
                modeTabs.selectedIndex = targetTab
            }
            if (targetTab == 1) {
                targetScreenField.text = entry.targetScreen
                screenFigmaNodeIdField.text = entry.figmaNodeId
                screenFigmaUrlField.text = entry.figmaUrl
                screenEditPromptArea.text = entry.promptText
            } else {
                prdField.text = entry.prdPath
                fullFigmaUrlField.text = entry.figmaUrl
                fullCustomPromptArea.text = entry.promptText
            }
        }
        refreshHistoryControls()
    }

    private fun handleNewChat() {
        draftPromptText = ""
        selectedHistoryConversationId = ""
        selectedHistorySessionGroupId = ""
        fullCustomPromptArea.text = ""
        screenEditPromptArea.text = ""
        settings.state.lastCustomPrompt = ""
        settings.state.lastScreenEditPrompt = ""
        historyCursor = monitorService.getPromptHistory().size
        monitorService.startNewChatSession()
        statusFeedbackLabel.text = "Ready for new chat"
        refreshHistoryControls()
    }

    private fun handleClearSession() {
        if (monitorService.isProcessRunning) {
            monitorService.stopAgy()
        }
        val removed = monitorService.clearSessionChats(
            targetSessionGroupId = selectedHistorySessionGroupId,
            targetConversationId = selectedHistoryConversationId,
        )
        draftPromptText = ""
        selectedHistoryConversationId = ""
        selectedHistorySessionGroupId = ""
        fullCustomPromptArea.text = ""
        screenEditPromptArea.text = ""
        settings.state.lastCustomPrompt = ""
        settings.state.lastScreenEditPrompt = ""
        selectedAgentId = null
        lastRenderedAgentId = null
        lastRenderedLogCount = 0
        lastRenderedFirstTimestamp = -1L
        historyCursor = monitorService.getPromptHistory().size
        statusFeedbackLabel.text = if (removed > 0) "Cleared $removed chat(s) in session" else "Session cleared"
        refreshHistoryControls()
    }

    private fun refreshHistoryControls() {
        val history = monitorService.getPromptHistory()
        if (historyCursor > history.size) {
            historyCursor = history.size
        }
        prevPromptButton.isEnabled = history.isNotEmpty() && historyCursor > 0
        nextPromptButton.isEnabled = history.isNotEmpty() && historyCursor < history.size
        clearSessionButton.isEnabled = history.isNotEmpty() || monitorService.hasResumableSession()

        historyPositionLabel.text = if (history.isEmpty()) {
            "New Chat"
        } else if (historyCursor >= history.size) {
            if (monitorService.hasResumableSession()) {
                "New / Follow-up (${history.size} saved)"
            } else {
                "New Chat (${history.size} saved)"
            }
        } else {
            val entry = history[historyCursor]
            val tag = if (entry.isFollowUp) "Follow-up" else "Chat"
            "$tag ${historyCursor + 1} / ${history.size}"
        }

        val hasSession = monitorService.hasResumableSession() || selectedHistoryConversationId.isNotBlank()
        continueButton.isEnabled = !monitorService.isProcessRunning && hasSession
        continueButton.text = if (hasSession) "Reply / Continue" else "Continue"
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
        updateStartButtonLabel(processRunning)
        refreshHistoryControls()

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

    private fun formatLogEntry(entry: AgentLogEntry): String = buildString {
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

    private fun renderSelectedAgentDetails() {
        val selected = agentList.selectedValue
        if (selected == null) {
            detailHeaderLabel.text = "Select an agent card above to inspect its timeline & modified files."
            timelineArea.text = ""
            lastRenderedAgentId = null
            lastRenderedLogCount = 0
            lastRenderedFirstTimestamp = -1L
            modifiedFilesModel.clear()
            detailTabs.setTitleAt(1, "Modified Files (0)")
            return
        }

        detailHeaderLabel.text =
            "${selected.agentName} (${selected.role.wireName}) — [${selected.status.label}] — ${selected.currentTask}"

        val logs = selected.logs
        val firstTs = logs.firstOrNull()?.timestamp ?: -1L

        // Fast incremental append if same agent and log buffer hasn't rolled over
        if (
            selected.agentId == lastRenderedAgentId &&
            firstTs == lastRenderedFirstTimestamp &&
            logs.size >= lastRenderedLogCount
        ) {
            if (logs.size > lastRenderedLogCount) {
                val delta = buildString {
                    for (i in lastRenderedLogCount until logs.size) {
                        append(formatLogEntry(logs[i]))
                    }
                }
                timelineArea.append(delta)
                timelineArea.caretPosition = timelineArea.document.length
                lastRenderedLogCount = logs.size
            }
        } else {
            val fullText = buildString {
                for (entry in logs) {
                    append(formatLogEntry(entry))
                }
            }
            timelineArea.text = fullText
            timelineArea.caretPosition = timelineArea.document.length
            lastRenderedAgentId = selected.agentId
            lastRenderedLogCount = logs.size
            lastRenderedFirstTimestamp = firstTs
        }

        if (modifiedFilesModel.size() != selected.modifiedFiles.size) {
            val prevSelectedFile = modifiedFilesList.selectedValue
            modifiedFilesModel.clear()
            selected.modifiedFiles.forEach { modifiedFilesModel.addElement(it) }
            if (prevSelectedFile != null && selected.modifiedFiles.contains(prevSelectedFile)) {
                modifiedFilesList.setSelectedValue(prevSelectedFile, false)
            } else if (!modifiedFilesModel.isEmpty) {
                modifiedFilesList.selectedIndex = 0
            }
            detailTabs.setTitleAt(1, "Modified Files (${selected.modifiedFiles.size})")
        }
    }

    private fun resolveProjectFile(rawPath: String): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return null
        return File(trimmed).let { file ->
            if (file.isAbsolute) {
                file
            } else {
                val base = project.basePath
                if (base != null) File(base, trimmed) else file
            }
        }
    }

    private fun openFileInEditor(rawPath: String) {
        val candidateFile = resolveProjectFile(rawPath) ?: return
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

    private fun showGitDiffForFile(rawPath: String) {
        val candidateFile = resolveProjectFile(rawPath) ?: return
        val virtualFile = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(candidateFile)
        if (virtualFile == null || !virtualFile.isValid || virtualFile.isDirectory) {
            Messages.showInfoMessage(
                project,
                "File not found on disk:\n${candidateFile.absolutePath}",
                "Agent Squad Monitor",
            )
            return
        }

        val basePath = project.basePath
        val relPath = if (basePath != null) {
            runCatching {
                Path.of(basePath).normalize().relativize(candidateFile.toPath().normalize()).toString().replace('\\', '/')
            }.getOrDefault(rawPath.replace('\\', '/'))
        } else {
            rawPath.replace('\\', '/')
        }

        val headText = if (basePath != null) {
            runCatching {
                val proc = ProcessBuilder("git", "show", "HEAD:$relPath")
                    .directory(File(basePath))
                    .redirectErrorStream(false)
                    .start()
                val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
                if (proc.waitFor() == 0) out else null
            }.getOrNull()
        } else {
            null
        }

        val contentFactory = DiffContentFactory.getInstance()
        val leftContent = if (headText != null) {
            contentFactory.create(project, headText, virtualFile.fileType)
        } else {
            contentFactory.create(project, "", virtualFile.fileType)
        }
        val rightContent = contentFactory.create(project, virtualFile)
        val leftTitle = if (headText != null) "HEAD (Before Agent): $relPath" else "New File (Not in Git HEAD)"
        val rightTitle = "Workspace (Modified by Agent): $relPath"

        val diffRequest = SimpleDiffRequest(
            "Agent Squad Diff — $relPath",
            leftContent,
            rightContent,
            leftTitle,
            rightTitle,
        )
        DiffManager.getInstance().showDiff(project, diffRequest)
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
