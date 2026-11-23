package com.agentmonitor.plugin.runner

import com.intellij.execution.ExecutionException
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessListener
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.util.execution.ParametersListUtil
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

data class AgyLaunchRequest(
    val prdPath: String = "",
    val figmaUrl: String = "",
    val figmaNodeId: String = "",
    val targetScreenOrClass: String = "",
    val customPrompt: String = "",
)

/**
 * Spawns and manages the `agy` CLI process inside the active project workspace,
 * passing PRD, Target Screen/Activity, Figma URL + Node ID, and Custom Prompt context
 * to the `manager` agent while streaming stdout/stderr live.
 */
class AgyProcessRunner(
    private val project: Project,
    private val onOutputLine: (line: String, isError: Boolean) -> Unit,
    private val onProcessFinished: (exitCode: Int, stoppedByUser: Boolean) -> Unit,
    private val onStartFailed: (errorMessage: String) -> Unit,
) : Disposable {

    private val log = thisLogger()
    private val ansiRegex = Regex("\u001B\\[[;\\d]*[ -/]*[@-~]")

    @Volatile
    private var activeHandler: KillableColoredProcessHandler? = null
    private val stoppedByUser = AtomicBoolean(false)

    val isRunning: Boolean
        get() {
            val handler = activeHandler ?: return false
            return !handler.isProcessTerminated && !handler.isProcessTerminating
        }

    @Synchronized
    fun start(
        executable: String,
        additionalArgs: String,
        request: AgyLaunchRequest,
        activeServerPort: Int,
    ) {
        if (isRunning) {
            stop()
        }

        val workDir = project.basePath?.let { File(it) }
        if (workDir == null || !workDir.isDirectory) {
            onStartFailed("Unable to determine the root directory of the current project.")
            return
        }

        val prompt = buildInitialManagerPrompt(workDir.toPath(), request)
        val exe = executable.trim().ifEmpty { "agy" }
        val cmd = GeneralCommandLine()
            .withExePath(exe)
            .withWorkDirectory(workDir)
            .withCharset(StandardCharsets.UTF_8)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)

        cmd.addParameters("--agent", "manager")
        if (additionalArgs.isNotBlank()) {
            cmd.addParameters(ParametersListUtil.parse(additionalArgs))
        }
        cmd.addParameters("-p", prompt)

        cmd.withEnvironment("AGENT_MONITOR_PORT", activeServerPort.toString())
        cmd.withEnvironment("AGENT_MONITOR_URL", "http://127.0.0.1:$activeServerPort/events")
        cmd.withEnvironment("AGENT_ROLE", "manager")

        stoppedByUser.set(false)

        try {
            val handler = KillableColoredProcessHandler(cmd)
            handler.addProcessListener(object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    if (outputType == ProcessOutputTypes.SYSTEM) return
                    val cleanText = ansiRegex.replace(event.text, "")
                    val isStderr = outputType == ProcessOutputTypes.STDERR
                    cleanText.lineSequence()
                        .map { it.trimEnd('\r') }
                        .filter { it.isNotBlank() }
                        .forEach { line ->
                            onOutputLine(line, isStderr)
                        }
                }

                override fun processTerminated(event: ProcessEvent) {
                    synchronized(this@AgyProcessRunner) {
                        if (activeHandler === handler) {
                            activeHandler = null
                        }
                    }
                    onProcessFinished(event.exitCode, stoppedByUser.get())
                }
            })

            activeHandler = handler
            handler.startNotify()
            log.info("Started agy process in ${workDir.absolutePath}")
        } catch (e: ExecutionException) {
            log.warn("Failed to launch agy CLI", e)
            activeHandler = null
            onStartFailed(
                "Could not launch `$exe` (${e.message}). " +
                    "Verify Google Antigravity CLI (`agy`) is installed in PATH or configure its path in Settings -> Tools -> Agent Squad Monitor."
            )
        }
    }

    @Synchronized
    fun stop() {
        val handler = activeHandler ?: return
        stoppedByUser.set(true)
        if (!handler.isProcessTerminated && !handler.isProcessTerminating) {
            handler.destroyProcess()
        }
    }

    override fun dispose() {
        stop()
    }

    companion object {
        private fun relativizeIfInsideProject(projectRoot: Path?, rawPath: String): String {
            val trimmed = rawPath.trim()
            if (trimmed.isEmpty() || projectRoot == null) return trimmed
            return try {
                val p = Path.of(trimmed)
                if (p.isAbsolute && p.normalize().startsWith(projectRoot.normalize())) {
                    projectRoot.normalize().relativize(p.normalize()).toString().replace('\\', '/')
                } else {
                    trimmed
                }
            } catch (_: Exception) {
                trimmed
            }
        }

        fun buildInitialManagerPrompt(
            projectRoot: Path?,
            request: AgyLaunchRequest,
        ): String {
            val normalizedPrd = relativizeIfInsideProject(projectRoot, request.prdPath)
            val normalizedTarget = relativizeIfInsideProject(projectRoot, request.targetScreenOrClass)
            val trimmedFigmaUrl = request.figmaUrl.trim()
            val trimmedNodeId = request.figmaNodeId.trim()
            val trimmedCustomPrompt = request.customPrompt.trim()

            return buildString {
                appendLine("You are the Manager Agent orchestrating the Android Squad (`dev-ui`, `dev-function`, `test-agent`).")
                appendLine("First, inspect existing project conventions (`AGENTS.md`, `base/` classes, MVVM/UDF patterns, Compose/XML, DI) and strictly follow them.")

                if (normalizedPrd.isNotEmpty()) {
                    appendLine("- PRD Specification File: `$normalizedPrd` — Read this document thoroughly.")
                }
                if (normalizedTarget.isNotEmpty()) {
                    appendLine(
                        "- Target Screen / Class / Activity: `$normalizedTarget` — " +
                            "Focus your investigation and changes on this specific screen/class/activity and its directly associated ViewModel, UI/layout, and tests without breaking unrelated screens."
                    )
                }
                if (trimmedFigmaUrl.isNotEmpty()) {
                    appendLine("- Figma Design URL: $trimmedFigmaUrl")
                }
                if (trimmedNodeId.isNotEmpty()) {
                    val colonNodeId = trimmedNodeId.replace('-', ':')
                    appendLine(
                        "- Specific Figma Node ID: `$trimmedNodeId`" +
                            (if (colonNodeId != trimmedNodeId) " (normalized: `$colonNodeId`)" else "") +
                            " — Query Figma MCP specifically for this node when building/updating the UI."
                    )
                }
                if (trimmedCustomPrompt.isNotEmpty()) {
                    appendLine()
                    appendLine("User Custom Instructions (High Priority):")
                    appendLine(trimmedCustomPrompt)
                    appendLine()
                }

                if (
                    normalizedPrd.isEmpty() &&
                    normalizedTarget.isEmpty() &&
                    trimmedFigmaUrl.isEmpty() &&
                    trimmedNodeId.isEmpty() &&
                    trimmedCustomPrompt.isEmpty()
                ) {
                    appendLine("- Survey the current workspace and available documentation to plan and execute pending Android tasks.")
                }

                append(
                    "Lock shared data contracts / `UiState` first, delegate UI work to `dev-ui`, MVVM/business logic to `dev-function`, " +
                        "and verification to `test-agent`, then integrate and verify a clean build."
                )
            }
        }
    }
}
