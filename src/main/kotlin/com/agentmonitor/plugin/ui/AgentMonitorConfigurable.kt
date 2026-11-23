package com.agentmonitor.plugin.ui

import com.agentmonitor.plugin.server.AgentHttpEventServer
import com.agentmonitor.plugin.service.AgentMonitorProjectService
import com.agentmonitor.plugin.service.AgentMonitorSettings
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * Per-project Settings page under `Settings / Preferences -> Tools -> Agent Squad Monitor`.
 */
class AgentMonitorConfigurable(private val project: Project) : Configurable {

    private var portField: JBTextField? = null
    private var agyExeField: JBTextField? = null
    private var extraArgsField: JBTextField? = null

    override fun getDisplayName(): String = "Agent Squad Monitor"

    override fun createComponent(): JComponent {
        val state = AgentMonitorSettings.getInstance(project).state
        val portInput = JBTextField(state.preferredPort.toString())
        val exeInput = JBTextField(state.agyExecutable)
        val argsInput = JBTextField(state.additionalCliArgs).apply {
            emptyText.text = "Ví dụ: --mode auto --effort medium"
        }

        portField = portInput
        agyExeField = exeInput
        extraArgsField = argsInput

        val hint = JBLabel(
            "<html>Đặt Port = <b>0</b> nếu muốn plugin tự động chọn port trống ngẫu nhiên.<br>" +
                "Nếu port cấu hình (mặc định <b>${AgentHttpEventServer.DEFAULT_PORT}</b>) đang bận do mở nhiều cửa sổ Android Studio, " +
                "plugin sẽ tự chọn port trống và ghi vào <code>.agents/plugin-port</code>.</html>"
        ).apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
        }

        val form = FormBuilder.createFormBuilder()
            .addLabeledComponent(JBLabel("Preferred HTTP Port (127.0.0.1):"), portInput, 1, false)
            .addComponentToRightColumn(hint, 2)
            .addVerticalGap(8)
            .addLabeledComponent(JBLabel("agy CLI Executable:"), exeInput, 1, false)
            .addLabeledComponent(JBLabel("Additional agy Flags:"), argsInput, 1, false)
            .addComponentFillVertically(JPanel(), 0)
            .panel

        return JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(8)
            add(form, BorderLayout.CENTER)
        }
    }

    override fun isModified(): Boolean {
        val state = AgentMonitorSettings.getInstance(project).state
        val enteredPort = portField?.text?.trim()?.toIntOrNull() ?: state.preferredPort
        val enteredExe = agyExeField?.text?.trim().orEmpty()
        val enteredArgs = extraArgsField?.text?.trim().orEmpty()
        return enteredPort != state.preferredPort ||
            enteredExe != state.agyExecutable ||
            enteredArgs != state.additionalCliArgs
    }

    override fun apply() {
        val settings = AgentMonitorSettings.getInstance(project)
        val state = settings.state
        val previousPort = state.preferredPort
        val newPort = (portField?.text?.trim()?.toIntOrNull() ?: AgentHttpEventServer.DEFAULT_PORT)
            .coerceIn(0, 65535)

        state.preferredPort = newPort
        state.agyExecutable = agyExeField?.text?.trim().orEmpty().ifEmpty { "agy" }
        state.additionalCliArgs = extraArgsField?.text?.trim().orEmpty()

        if (newPort != previousPort) {
            AgentMonitorProjectService.getInstance(project).restartServer(newPort)
        }
    }

    override fun reset() {
        val state = AgentMonitorSettings.getInstance(project).state
        portField?.text = state.preferredPort.toString()
        agyExeField?.text = state.agyExecutable
        extraArgsField?.text = state.additionalCliArgs
    }

    override fun disposeUIResources() {
        portField = null
        agyExeField = null
        extraArgsField = null
    }
}
