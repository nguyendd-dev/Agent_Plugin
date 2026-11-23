package com.agentmonitor.plugin.service

import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission

/**
 * Automatically bootstraps `<projectBasePath>/.agents/` with Antigravity squad templates
 * bundled inside the plugin JAR/ZIP without overwriting any user-edited `.md` or `hooks.json` files.
 */
object WorkspaceAgentInitializer {

    private val log = thisLogger()

    const val RESOURCE_PREFIX = "/agy-templates"
    const val PORT_IGNORE_ENTRY = ".agents/plugin-port"
    const val SESSION_MAP_IGNORE_ENTRY = ".agents/.session-map.json"

    val BUNDLED_TEMPLATE_PATHS: List<String> = listOf(
        "agents/manager.md",
        "agents/dev-ui.md",
        "agents/dev-function.md",
        "agents/test-agent.md",
        "hooks.json",
        "notify_plugin.py",
    )

    data class InitializationResult(
        val agentsDir: Path,
        val createdFiles: List<String>,
        val skippedExistingFiles: List<String>,
        val activePort: Int,
        val gitignoreUpdated: Boolean,
    )

    /**
     * Ensures `<projectBasePath>/.agents/` contains all squad templates (never overwriting existing files),
     * writes the active local HTTP port to `.agents/plugin-port`, updates `.gitignore` if present,
     * and refreshes IntelliJ/Android Studio VFS so `.agents/` appears immediately in the Project tree.
     */
    fun initializeWorkspace(
        project: Project,
        activePort: Int,
        refreshVfs: Boolean = true,
    ): InitializationResult? {
        val basePath = project.basePath ?: return null
        val result = initializeDirectory(Path.of(basePath), activePort)
        if (refreshVfs) {
            refreshProjectVfs(File(basePath))
        }
        return result
    }

    /**
     * Pure filesystem routine (directly unit-testable without a full IDE fixture if needed).
     */
    fun initializeDirectory(projectRoot: Path, activePort: Int): InitializationResult {
        val agentsDir = projectRoot.resolve(".agents")
        Files.createDirectories(agentsDir.resolve("agents"))

        val created = mutableListOf<String>()
        val skipped = mutableListOf<String>()

        for (relativePath in BUNDLED_TEMPLATE_PATHS) {
            val targetFile = agentsDir.resolve(relativePath)
            if (Files.exists(targetFile)) {
                skipped.add(relativePath)
                continue
            }

            val resourcePath = "$RESOURCE_PREFIX/$relativePath"
            val stream = WorkspaceAgentInitializer::class.java.getResourceAsStream(resourcePath)
            if (stream == null) {
                log.warn("Missing bundled template resource: $resourcePath")
                continue
            }

            Files.createDirectories(targetFile.parent)
            stream.use { input ->
                Files.copy(input, targetFile)
            }

            if (relativePath.endsWith(".py")) {
                trySetExecutable(targetFile)
            }
            created.add(relativePath)
        }

        writePortFile(projectRoot, activePort)
        val gitignoreUpdated = ensureGitignoreHasPortEntry(projectRoot)

        return InitializationResult(
            agentsDir = agentsDir,
            createdFiles = created,
            skippedExistingFiles = skipped,
            activePort = activePort,
            gitignoreUpdated = gitignoreUpdated,
        )
    }

    /**
     * Updates `<projectBasePath>/.agents/plugin-port` whenever the local HTTP server starts or changes port.
     */
    fun syncPortFile(project: Project, activePort: Int) {
        val basePath = project.basePath ?: return
        try {
            val root = Path.of(basePath)
            writePortFile(root, activePort)
            ensureGitignoreHasPortEntry(root)
        } catch (e: Exception) {
            log.warn("Unable to write .agents/plugin-port for project ${project.name}", e)
        }
    }

    fun writePortFile(projectRoot: Path, activePort: Int) {
        if (activePort <= 0) return
        val agentsDir = projectRoot.resolve(".agents")
        Files.createDirectories(agentsDir)
        val portFile = agentsDir.resolve("plugin-port")
        Files.writeString(
            portFile,
            "$activePort\n",
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
    }

    fun ensureGitignoreHasPortEntry(projectRoot: Path): Boolean {
        val gitignore = projectRoot.resolve(".gitignore")
        if (!Files.isRegularFile(gitignore)) {
            return false
        }

        val existingText = Files.readString(gitignore, StandardCharsets.UTF_8)
        val lines = existingText.lines().map { it.trim() }

        // Skip if whole `.agents` folder or `.agents/plugin-port` is already ignored
        if (lines.any { it == ".agents" || it == ".agents/" || it == "/.agents/" || it == PORT_IGNORE_ENTRY || it == "/$PORT_IGNORE_ENTRY" }) {
            return false
        }

        val builder = StringBuilder()
        if (existingText.isNotEmpty() && !existingText.endsWith("\n")) {
            builder.append('\n')
        }
        builder.append("\n# Agent Squad Monitor runtime files\n")
        builder.append(PORT_IGNORE_ENTRY).append('\n')
        if (!lines.contains(SESSION_MAP_IGNORE_ENTRY)) {
            builder.append(SESSION_MAP_IGNORE_ENTRY).append('\n')
        }

        Files.writeString(
            gitignore,
            builder.toString(),
            StandardCharsets.UTF_8,
            StandardOpenOption.APPEND,
        )
        return true
    }

    private fun refreshProjectVfs(baseDir: File) {
        val vBaseDir = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(baseDir)
        if (vBaseDir != null) {
            VfsUtil.markDirtyAndRefresh(true, true, true, vBaseDir)
        }
    }

    private fun trySetExecutable(file: Path) {
        try {
            val perms = Files.getPosixFilePermissions(file).toMutableSet()
            perms.add(PosixFilePermission.OWNER_EXECUTE)
            perms.add(PosixFilePermission.GROUP_EXECUTE)
            perms.add(PosixFilePermission.OTHERS_EXECUTE)
            Files.setPosixFilePermissions(file, perms)
        } catch (_: UnsupportedOperationException) {
            // Windows non-POSIX filesystem; `.py` runs via `python notify_plugin.py`
        } catch (_: Exception) {
        }
    }
}
