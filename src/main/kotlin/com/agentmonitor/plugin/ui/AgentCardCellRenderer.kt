package com.agentmonitor.plugin.ui

import com.agentmonitor.plugin.model.AgentState
import com.agentmonitor.plugin.model.AgentStatus
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.BorderFactory
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListCellRenderer

/**
 * Renders each agent in the squad as a rich visual status card with color-coded status indicator:
 * - RUNNING: Blue
 * - WAITING_APPROVAL: Amber / Yellow
 * - DONE: Green
 * - ERROR: Red
 * - IDLE: Neutral Gray
 */
class AgentCardCellRenderer : ListCellRenderer<AgentState> {

    private val outerPanel = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(4, 8)
    }

    private val cardPanel = object : JPanel(BorderLayout(8, 4)) {
        var accentColor: Color = JBColor.GRAY
        var selectedCard: Boolean = false

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val arc = JBUI.scale(10)
                g2.color = if (selectedCard) {
                    UIUtil.getListSelectionBackground(true)
                } else {
                    UIUtil.getPanelBackground().brighterOrDarker()
                }
                g2.fillRoundRect(0, 0, width - 1, height - 1, arc, arc)

                // Left colored status bar
                val stripeWidth = JBUI.scale(5)
                g2.color = accentColor
                g2.fillRoundRect(0, 0, stripeWidth * 2, height - 1, arc, arc)
                g2.color = if (selectedCard) {
                    UIUtil.getListSelectionBackground(true)
                } else {
                    UIUtil.getPanelBackground().brighterOrDarker()
                }
                g2.fillRect(stripeWidth, 0, stripeWidth, height - 1)

                // Subtle border
                g2.color = if (selectedCard) accentColor else JBColor.border()
                g2.drawRoundRect(0, 0, width - 1, height - 1, arc, arc)
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }.apply {
        isOpaque = false
        border = JBUI.Borders.empty(8, 12, 8, 10)
    }

    private val nameLabel = JLabel().apply {
        font = JBUI.Fonts.label().deriveFont(Font.BOLD, JBUI.Fonts.label().size2D + 1f)
    }
    private val roleLabel = JLabel().apply {
        font = JBUI.Fonts.smallFont()
    }
    private val statusBadge = JLabel().apply {
        isOpaque = true
        font = JBUI.Fonts.smallFont().deriveFont(Font.BOLD)
        border = BorderFactory.createEmptyBorder(2, 7, 2, 7)
    }
    private val taskLabel = JLabel().apply {
        font = JBUI.Fonts.label()
    }
    private val metaLabel = JLabel().apply {
        font = JBUI.Fonts.smallFont()
    }

    init {
        val topLeft = JPanel(BorderLayout(6, 0)).apply {
            isOpaque = false
            add(nameLabel, BorderLayout.WEST)
            add(roleLabel, BorderLayout.CENTER)
        }
        val topRow = JPanel(BorderLayout(8, 0)).apply {
            isOpaque = false
            add(topLeft, BorderLayout.CENTER)
            add(statusBadge, BorderLayout.EAST)
        }
        val bottomCol = JPanel(BorderLayout(0, 3)).apply {
            isOpaque = false
            add(taskLabel, BorderLayout.NORTH)
            add(metaLabel, BorderLayout.SOUTH)
        }

        cardPanel.add(topRow, BorderLayout.NORTH)
        cardPanel.add(bottomCol, BorderLayout.CENTER)
        outerPanel.add(cardPanel, BorderLayout.CENTER)
    }

    override fun getListCellRendererComponent(
        list: JList<out AgentState>,
        value: AgentState,
        index: Int,
        isSelected: Boolean,
        cellHasFocus: Boolean,
    ): Component {
        val colors = paletteFor(value.status)
        cardPanel.accentColor = colors.accent
        cardPanel.selectedCard = isSelected

        val fgPrimary = if (isSelected) UIUtil.getListSelectionForeground(true) else UIUtil.getLabelForeground()
        val fgSecondary = if (isSelected) fgPrimary else UIUtil.getContextHelpForeground()

        nameLabel.text = value.agentName
        nameLabel.foreground = fgPrimary

        roleLabel.text = "[${value.role.wireName}]"
        roleLabel.foreground = fgSecondary

        statusBadge.text = value.status.label
        statusBadge.background = colors.badgeBg
        statusBadge.foreground = colors.badgeFg

        taskLabel.text = value.currentTask.ifBlank { "Waiting for task..." }
        taskLabel.foreground = fgPrimary

        val toolInfo = if (value.lastToolName.isNotBlank()) "Tool: ${value.lastToolName}" else "Tool: —"
        val filesInfo = if (value.modifiedFiles.isNotEmpty()) " • Files: ${value.modifiedFiles.size}" else ""
        metaLabel.text = "$toolInfo  •  Elapsed: ${value.formattedElapsed()}$filesInfo"
        metaLabel.foreground = fgSecondary

        return outerPanel
    }

    private data class StatusPalette(
        val accent: Color,
        val badgeBg: Color,
        val badgeFg: Color,
    )

    companion object {
        private fun Color.brighterOrDarker(): Color {
            return if (JBColor.isBright()) Color(0xFAFAFA) else Color(0x313438)
        }

        private fun paletteFor(status: AgentStatus): StatusPalette = when (status) {
            AgentStatus.RUNNING -> StatusPalette(
                accent = JBColor(Color(0x1976D2), Color(0x42A5F5)),
                badgeBg = JBColor(Color(0xE3F2FD), Color(0x153858)),
                badgeFg = JBColor(Color(0x0D47A1), Color(0x90CAF9)),
            )
            AgentStatus.WAITING_APPROVAL -> StatusPalette(
                accent = JBColor(Color(0xF57F17), Color(0xFFCA28)),
                badgeBg = JBColor(Color(0xFFF8E1), Color(0x4A3810)),
                badgeFg = JBColor(Color(0xE65100), Color(0xFFE082)),
            )
            AgentStatus.DONE -> StatusPalette(
                accent = JBColor(Color(0x2E7D32), Color(0x66BB6A)),
                badgeBg = JBColor(Color(0xE8F5E9), Color(0x1B3B22)),
                badgeFg = JBColor(Color(0x1B5E20), Color(0xA5D6A7)),
            )
            AgentStatus.ERROR -> StatusPalette(
                accent = JBColor(Color(0xC62828), Color(0xEF5350)),
                badgeBg = JBColor(Color(0xFFEBEE), Color(0x4A1C1C)),
                badgeFg = JBColor(Color(0xB71C1C), Color(0xEF9A9A)),
            )
            AgentStatus.IDLE -> StatusPalette(
                accent = JBColor(Color(0x757575), Color(0x9E9E9E)),
                badgeBg = JBColor(Color(0xEEEEEE), Color(0x3C3F41)),
                badgeFg = JBColor(Color(0x424242), Color(0xBDBDBD)),
            )
        }
    }
}
