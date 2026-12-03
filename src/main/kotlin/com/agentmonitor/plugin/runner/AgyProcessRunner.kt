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
    val autoApproveTools: Boolean = true,
    val reasoningEffort: String = "default",
    val continueSession: Boolean = false,
    val resumeConversationId: String = "",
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

        val prompt = if (request.continueSession) {
            buildContinueManagerPrompt(workDir.toPath(), request)
        } else {
            buildInitialManagerPrompt(workDir.toPath(), request)
        }
        val exe = executable.trim().ifEmpty { "agy" }
        val cmd = GeneralCommandLine()
            .withExePath(exe)
            .withWorkDirectory(workDir)
            .withCharset(StandardCharsets.UTF_8)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)

        cmd.addParameters("--agent", "manager")
        if (request.continueSession) {
            val convId = request.resumeConversationId.trim()
            if (convId.isNotEmpty()) {
                cmd.addParameters("--conversation", convId)
            } else {
                cmd.addParameter("--continue")
            }
        }
        val extraParams = if (additionalArgs.isNotBlank()) {
            ParametersListUtil.parse(additionalArgs)
        } else {
            emptyList()
        }
        if (request.autoApproveTools && "--dangerously-skip-permissions" !in extraParams) {
            cmd.addParameter("--dangerously-skip-permissions")
        }
        val effort = request.reasoningEffort.trim().lowercase()
        if (effort.isNotEmpty() && effort != "default" && effort != "auto" && "--effort" !in extraParams) {
            cmd.addParameters("--effort", effort)
        }
        if (extraParams.isNotEmpty()) {
            cmd.addParameters(extraParams)
        }
        cmd.addParameters("-p", prompt)

        cmd.withEnvironment("AGENT_MONITOR_PORT", activeServerPort.toString())
        cmd.withEnvironment("AGENT_MONITOR_URL", "http://127.0.0.1:$activeServerPort/events")

        stoppedByUser.set(false)

        try {
            val handler = KillableColoredProcessHandler(cmd)
            val stdoutBuffer = StringBuilder()
            val stderrBuffer = StringBuilder()

            fun flushLines(buffer: StringBuilder, chunk: String, isStderr: Boolean, forceAll: Boolean = false) {
                synchronized(buffer) {
                    buffer.append(chunk)
                    while (true) {
                        val nlIndex = buffer.indexOf("\n")
                        if (nlIndex < 0) break
                        val line = buffer.substring(0, nlIndex).trimEnd('\r')
                        buffer.delete(0, nlIndex + 1)
                        if (line.isNotBlank()) {
                            onOutputLine(line, isStderr)
                        }
                    }
                    if (forceAll && buffer.isNotEmpty()) {
                        val remainder = buffer.toString().trimEnd('\r')
                        buffer.clear()
                        if (remainder.isNotBlank()) {
                            onOutputLine(remainder, isStderr)
                        }
                    }
                }
            }

            handler.addProcessListener(object : ProcessListener {
                override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
                    if (outputType == ProcessOutputTypes.SYSTEM) return
                    val cleanText = ansiRegex.replace(event.text, "")
                    val isStderr = outputType == ProcessOutputTypes.STDERR
                    val targetBuffer = if (isStderr) stderrBuffer else stdoutBuffer
                    flushLines(targetBuffer, cleanText, isStderr, forceAll = false)
                }

                override fun processTerminated(event: ProcessEvent) {
                    flushLines(stdoutBuffer, "", isStderr = false, forceAll = true)
                    flushLines(stderrBuffer, "", isStderr = true, forceAll = true)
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
            // Close stdin immediately so headless `agy -p` never blocks waiting for pipe EOF
            runCatching { handler.processInput.close() }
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
        private fun sanitizePathInput(raw: String): String =
            raw.trim().removeSurrounding("\"").removeSurrounding("'").trim()

        private fun relativizeIfInsideProject(projectRoot: Path?, rawPath: String): String {
            val trimmed = sanitizePathInput(rawPath)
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
                appendLine("Read `.agents/agents/manager.md` first and follow its workflow strictly (use `Workspace: \"inherit\"` when invoking subagents so live hooks and workspace files stay synced).")
                appendLine("Also inspect existing project conventions (`AGENTS.md`, `base/` classes, MVVM/UDF patterns, Compose/XML, DI) and strictly follow them.")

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
                    "CRITICAL ORCHESTRATION & TOKEN-SAVING RULE: Batch all file reads into a single turn (max 3-5 core files; NEVER read `build/generated/`, " +
                        "`build/intermediates/`, NEVER run unfiltered `adb logcat`, and NEVER call Figma MCP tools yourself). By Turn #2 or #3 at the latest, " +
                        "call `invoke_subagent` (`Workspace: \"inherit\"`) in parallel to dispatch `dev-ui` (auto-shard into 2-4 parallel `dev-ui` workers " +
                        "with disjoint files if UI has >= 4 screens, following the role-tag format in `manager.md`) and/or `dev-function` (auto-shard into 2-3 parallel " +
                        "`dev-function` workers for Data/Repo vs ViewModels vs Widgets/Services if logic has >= 4 classes), " +
                        "then 1 consolidated `test-agent` runner. Instruct subagents to return compact <20-line summaries."
                )
            }
        }

        fun buildContinueManagerPrompt(
            projectRoot: Path?,
            request: AgyLaunchRequest,
        ): String {
            val trimmedCustom = request.customPrompt.trim()
            val normalizedTarget = relativizeIfInsideProject(projectRoot, request.targetScreenOrClass)
            val trimmedFigmaUrl = request.figmaUrl.trim()
            val trimmedNodeId = request.figmaNodeId.trim()

            return buildString {
                if (trimmedCustom.isNotEmpty()) {
                    appendLine("The user reviewed your previous work and provided follow-up refinement instructions:")
                    appendLine(trimmedCustom)
                    appendLine()
                    if (normalizedTarget.isNotEmpty()) {
                        appendLine("- Target Screen / Class / Activity: `$normalizedTarget`.")
                    }
                    if (trimmedFigmaUrl.isNotEmpty()) {
                        appendLine("- Figma Design URL: $trimmedFigmaUrl")
                    }
                    if (trimmedNodeId.isNotEmpty()) {
                        appendLine("- Specific Figma Node ID: `$trimmedNodeId` (normalized: `${trimmedNodeId.replace('-', ':')}`).")
                    }
                    append(
                        "Apply these refinements using surgical-patch principles: dispatch `dev-ui` (for UI/Figma adjustments) " +
                            "and/or `dev-function` (only if logic changes are required) via `invoke_subagent` (`Workspace: \"inherit\"`), " +
                            "then run `test-agent` to verify a clean build."
                    )
                } else {
                    appendLine("Resume the interrupted Android Squad orchestration session from where it stopped.")
                    appendLine("1. Inspect the current workspace (`git status` and recently created/modified files) to see what has already been completed and what remains unfinished.")
                    if (normalizedTarget.isNotEmpty()) {
                        appendLine("2. Active Target Screen / Class / Activity: `$normalizedTarget`.")
                    }
                    if (trimmedNodeId.isNotEmpty()) {
                        appendLine("3. Active Figma Node ID: `$trimmedNodeId` (normalized: `${trimmedNodeId.replace('-', ':')}`).")
                    }
                    append(
                        "Delegate the remaining UI tasks to `dev-ui`, remaining ViewModel/data tasks to `dev-function`, " +
                            "and final build/test verification to `test-agent` via `invoke_subagent` (`Workspace: \"inherit\"`), then integrate cleanly."
                    )
                }
            }
        }
    }
}
