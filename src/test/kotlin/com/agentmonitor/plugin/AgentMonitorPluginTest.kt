package com.agentmonitor.plugin

import com.agentmonitor.plugin.model.AgentEvent
import com.agentmonitor.plugin.model.AgentRole
import com.agentmonitor.plugin.model.AgentStatus
import com.agentmonitor.plugin.model.JsonCodec
import com.agentmonitor.plugin.runner.AgyLaunchRequest
import com.agentmonitor.plugin.runner.AgyProcessRunner
import com.agentmonitor.plugin.server.AgentHttpEventServer
import com.agentmonitor.plugin.service.AgentMonitorProjectService
import com.agentmonitor.plugin.service.WorkspaceAgentInitializer
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class AgentMonitorPluginTest : BasePlatformTestCase() {

    fun testJsonCodecParsesAgentEvent() {
        val raw = """
            {
              "agentId": "dev-ui-01",
              "agentName": "Compose UI Builder",
              "role": "dev-ui",
              "status": "WAITING_APPROVAL",
              "currentTask": "Thiết kế màn hình Thanh toán",
              "toolName": "call_mcp_tool",
              "filePath": "app/src/main/java/com/demo/CheckoutScreen.kt",
              "message": "Chờ xác nhận token màu từ Figma",
              "timestamp": 1763866000000
            }
        """.trimIndent()

        val event = JsonCodec.parseAgentEvent(raw)
        assertEquals("dev-ui-01", event.agentId)
        assertEquals("Compose UI Builder", event.agentName)
        assertEquals(AgentRole.DEV_UI, event.role)
        assertEquals(AgentStatus.WAITING_APPROVAL, event.status)
        assertEquals("Thiết kế màn hình Thanh toán", event.currentTask)
        assertEquals("call_mcp_tool", event.toolName)
        assertEquals("app/src/main/java/com/demo/CheckoutScreen.kt", event.filePath)
        assertEquals(1763866000000L, event.timestamp)
    }

    fun testHttpServerHealthPostAndPortFallback() {
        val received = CopyOnWriteArrayList<AgentEvent>()
        val server1 = AgentHttpEventServer(
            projectName = "ProjectA",
            activeAgentCountProvider = { received.size },
            onEventReceived = { received.add(it) },
        )
        val server2 = AgentHttpEventServer(
            projectName = "ProjectB",
            activeAgentCountProvider = { 0 },
            onEventReceived = {},
        )

        try {
            val port1 = server1.start(0)
            assertTrue(port1 > 0)

            // Occupying `port1` forces `server2` to automatically fall back to another free port
            val port2 = server2.start(port1)
            assertTrue(port2 > 0)
            assertFalse("Expected fallback to a different free port", port1 == port2)

            // Verify GET /health
            val healthConn = URI("http://127.0.0.1:$port1/health").toURL().openConnection() as HttpURLConnection
            assertEquals(200, healthConn.responseCode)
            val healthBody = healthConn.inputStream.bufferedReader().readText()
            assertTrue(healthBody.contains("\"status\":\"UP\""))

            // Verify POST /events
            val postConn = (URI("http://127.0.0.1:$port1/events").toURL().openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            val payload = """
                {
                  "agentId": "test-1",
                  "agentName": "Test Agent",
                  "role": "test",
                  "status": "RUNNING",
                  "currentTask": "Running ./gradlew testDebugUnitTest",
                  "toolName": "run_command",
                  "filePath": "app/src/test/java/LoginViewModelTest.kt",
                  "message": "Executing unit tests"
                }
            """.trimIndent()
            postConn.outputStream.use { it.write(payload.toByteArray(StandardCharsets.UTF_8)) }
            assertEquals(200, postConn.responseCode)

            assertEquals(1, received.size)
            assertEquals(AgentRole.TEST, received[0].role)
            assertEquals(AgentStatus.RUNNING, received[0].status)
        } finally {
            server1.stop()
            server2.stop()
        }
    }

    fun testWorkspaceInitializerNeverOverwritesExistingFilesAndUpdatesPort() {
        val tempProject = Files.createTempDirectory("android-squad-test")
        try {
            val gitignore = tempProject.resolve(".gitignore")
            Files.writeString(gitignore, "build/\n.gradle/\n", StandardCharsets.UTF_8)

            // First initialization creates all 11 files + plugin-port + .gitignore entry
            val first = WorkspaceAgentInitializer.initializeDirectory(tempProject, 18923)
            assertEquals(11, first.createdFiles.size)
            assertEquals(0, first.skippedExistingFiles.size)
            assertTrue(first.gitignoreUpdated)
            assertEquals("18923", Files.readString(tempProject.resolve(".agents/plugin-port")).trim())
            val gitignoreContent = Files.readString(gitignore)
            assertTrue(gitignoreContent.contains("# Agents config"))
            assertTrue(gitignoreContent.contains(".agents/"))

            // Simulate user customizing manager.md and hooks.json
            val managerMd = tempProject.resolve(".agents/agents/manager.md")
            val customContent = "# Custom User Edited Manager Prompt\nDo not overwrite me!"
            Files.writeString(managerMd, customContent, StandardCharsets.UTF_8)

            // Second initialization with a new port MUST NOT overwrite existing files, MUST update plugin-port
            val second = WorkspaceAgentInitializer.initializeDirectory(tempProject, 29999)
            assertEquals(0, second.createdFiles.size)
            assertEquals(11, second.skippedExistingFiles.size)
            assertFalse("Should not duplicate .gitignore entry", second.gitignoreUpdated)
            assertEquals(customContent, Files.readString(managerMd, StandardCharsets.UTF_8))
            assertEquals("29999", Files.readString(tempProject.resolve(".agents/plugin-port")).trim())
        } finally {
            tempProject.toFile().deleteRecursively()
        }
    }

    fun testRootTemplatesMatchBundledResources() {
        val repoRoot = Path.of("").toAbsolutePath()
        for (rel in WorkspaceAgentInitializer.BUNDLED_TEMPLATE_PATHS) {
            val rootCopy = repoRoot.resolve("agy-templates/.agents").resolve(rel)
            assertTrue("Missing root template file: $rootCopy", Files.isRegularFile(rootCopy))
            val resourceStream = WorkspaceAgentInitializer::class.java.getResourceAsStream("/agy-templates/$rel")
            assertNotNull("Missing bundled classpath resource: /agy-templates/$rel", resourceStream)
            val rootText = Files.readString(rootCopy, StandardCharsets.UTF_8).replace("\r\n", "\n")
            val bundledText = resourceStream!!.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }.replace("\r\n", "\n")
            assertEquals("Mismatch between root agy-templates and resources for $rel", rootText, bundledText)
        }
    }

    fun testManagerPromptCombinesPrdFigmaTargetScreenNodeAndCustomPrompt() {
        val root = Path.of("/workspace/my-android-app")

        // Standard PRD + Figma URL (no custom prompt, no target screen)
        val defaultPrompt = AgyProcessRunner.buildInitialManagerPrompt(
            projectRoot = root,
            request = AgyLaunchRequest(
                prdPath = "/workspace/my-android-app/docs/PRD_AUTH.md",
                figmaUrl = "https://www.figma.com/design/abc123/LoginFlow",
            ),
        )
        assertTrue(defaultPrompt.contains("docs/PRD_AUTH.md"))
        assertTrue(defaultPrompt.contains("https://www.figma.com/design/abc123/LoginFlow"))
        assertFalse(defaultPrompt.contains("User Custom Instructions"))

        // Targeted Screen / Activity + Figma Node ID + Custom Prompt
        val targetedPrompt = AgyProcessRunner.buildInitialManagerPrompt(
            projectRoot = root,
            request = AgyLaunchRequest(
                targetScreenOrClass = "/workspace/my-android-app/app/src/main/java/com/wakey/AlarmRingActivity.kt",
                figmaUrl = "https://www.figma.com/design/abc123/Wakey",
                figmaNodeId = "124-582",
                customPrompt = "Update snooze button ripple and keep existing BaseActivity lifecycle.",
            ),
        )
        assertTrue(targetedPrompt.contains("app/src/main/java/com/wakey/AlarmRingActivity.kt"))
        assertTrue(targetedPrompt.contains("124-582"))
        assertTrue(targetedPrompt.contains("124:582"))
        assertTrue(targetedPrompt.contains("Update snooze button ripple and keep existing BaseActivity lifecycle."))

        val followUpPrompt = AgyProcessRunner.buildContinueManagerPrompt(
            projectRoot = root,
            request = AgyLaunchRequest(
                figmaUrl = "https://www.figma.com/design/abc123/Wakey",
                customPrompt = "Màn Onboarding nút Next bị lệch, sửa padding 24dp.",
                continueSession = true,
            ),
        )
        assertTrue(followUpPrompt.contains("follow-up refinement instructions"))
        assertTrue(followUpPrompt.contains("Màn Onboarding nút Next bị lệch, sửa padding 24dp."))
        assertTrue(followUpPrompt.contains("surgical-patch"))

        val resumePrompt = AgyProcessRunner.buildContinueManagerPrompt(
            projectRoot = root,
            request = AgyLaunchRequest(continueSession = true),
        )
        assertTrue(resumePrompt.contains("Resume the interrupted"))
    }

    fun testProjectServiceRegistrationAndStateAggregation() {
        val settings = com.agentmonitor.plugin.service.AgentMonitorSettings.getInstance(project)
        settings.state.preferredPort = 0
        val monitorService = project.service<AgentMonitorProjectService>()
        val port = monitorService.restartServer(0)
        assertTrue(port > 0)

        monitorService.clearAgents()
        monitorService.recordEvent(
            AgentEvent(
                agentId = "manager",
                agentName = "Manager",
                role = AgentRole.MANAGER,
                status = AgentStatus.RUNNING,
                currentTask = "Chốt UiState contract",
                toolName = "write_file",
                filePath = "app/src/main/java/AuthUiState.kt",
                message = "Created AuthUiState.kt",
            )
        )

        val snapshot = monitorService.getAgentsSnapshot()
        assertEquals(1, snapshot.size)
        assertEquals(AgentStatus.RUNNING, snapshot[0].status)
        assertEquals(listOf("app/src/main/java/AuthUiState.kt"), snapshot[0].modifiedFiles)
    }

    fun testClearSessionChatsDeletesOnlyTargetSession() {
        val settings = com.agentmonitor.plugin.service.AgentMonitorSettings.getInstance(project)
        val monitorService = project.service<AgentMonitorProjectService>()
        settings.state.promptHistory.clear()

        // Session A with 2 chats, Session B with 2 chats
        settings.state.promptHistory.add(
            com.agentmonitor.plugin.service.AgentMonitorSettings.PromptHistoryEntry(
                promptText = "Session A - Turn 1",
                conversationId = "conv-a",
                sessionGroupId = "group-a",
            )
        )
        settings.state.promptHistory.add(
            com.agentmonitor.plugin.service.AgentMonitorSettings.PromptHistoryEntry(
                promptText = "Session A - Follow-up",
                conversationId = "conv-a",
                sessionGroupId = "group-a",
                isFollowUp = true,
            )
        )
        settings.state.promptHistory.add(
            com.agentmonitor.plugin.service.AgentMonitorSettings.PromptHistoryEntry(
                promptText = "Session B - Turn 1",
                conversationId = "conv-b",
                sessionGroupId = "group-b",
            )
        )
        settings.state.promptHistory.add(
            com.agentmonitor.plugin.service.AgentMonitorSettings.PromptHistoryEntry(
                promptText = "Session B - Follow-up",
                conversationId = "conv-b",
                sessionGroupId = "group-b",
                isFollowUp = true,
            )
        )
        settings.state.activeSessionGroupId = "group-b"
        settings.state.lastManagerConversationId = "conv-b"

        val removed = monitorService.clearSessionChats(targetSessionGroupId = "group-b", targetConversationId = "conv-b")
        assertEquals(2, removed)
        assertEquals(2, settings.state.promptHistory.size)
        assertTrue(settings.state.promptHistory.all { it.sessionGroupId == "group-a" })
        assertEquals("", settings.state.activeSessionGroupId)
        assertEquals("", settings.state.lastManagerConversationId)
    }
}
