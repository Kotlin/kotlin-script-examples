package com.jetbrains.mcpkts.intellij

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.jetbrains.mcpkts.McpScript
import com.jetbrains.mcpkts.McpServer
import com.jetbrains.mcpkts.locationOf
import java.io.File
import java.nio.file.Path
import kotlin.script.experimental.api.ScriptCompilationConfiguration
import kotlin.script.experimental.api.asSuccess
import kotlin.script.experimental.api.importScripts
import kotlin.script.experimental.api.KotlinType
import kotlin.script.experimental.api.RefineConfigurationOnAnnotationsData
import kotlin.script.experimental.api.refineConfigurationOnAnnotations
import kotlin.script.experimental.api.with
import kotlin.script.experimental.host.FileScriptSource
import kotlin.script.experimental.host.ScriptDefinition
import kotlin.script.experimental.host.ScriptingHostConfiguration
import kotlin.script.experimental.intellij.ScriptDefinitionsProvider

class McpScriptDefinitionsProvider : ScriptDefinitionsProvider {
    override val id: String = "mcp-kts"

    // This works because mcp-script-definition is a runtime dependency of this plugin: its jar is in the plugin's lib/ folder.
    // The IDE loads the template from that jar, in its own class loader under the Kotlin plugin's.
    override fun getDefinitionClasses(): Iterable<String> = listOf(McpScript::class.java.name)

    override fun getTemplateClasspath(): Iterable<Path> = listOfNotNull(locationOf(McpScript::class.java)?.toPath())

    override fun useDiscovery(): Boolean = false

    // IDE-only refinement step, after definition's own: it writes generated files with plain IO and lists them
    // in importScripts, but IDE resolves imported scripts through VFS, which does not see such files until refresh.
    override fun provideDefinitions(
        baseHostConfiguration: ScriptingHostConfiguration,
        loadedScriptDefinitions: List<ScriptDefinition>,
    ): Iterable<ScriptDefinition> = loadedScriptDefinitions.map { definition ->
        definition.copy(
            compilationConfiguration = definition.compilationConfiguration.with {
                // append, not refineConfiguration { onAnnotations }: nested builder replaces whole list, dropping definition's handler.
                refineConfigurationOnAnnotations.append(
                    RefineConfigurationOnAnnotationsData(listOf(KotlinType(McpServer::class.java.name))) { context ->
                        val configuration = context.compilationConfiguration
                        refreshInVfs(configuration[ScriptCompilationConfiguration.importScripts].orEmpty().mapNotNull { (it as? FileScriptSource)?.file })
                        configuration.asSuccess()
                    },
                )
            },
        )
    }
}

// Platform refuses synchronous refresh under read lock, which refinement usually holds: refresh on pooled thread then.
private fun refreshInVfs(files: List<File>) {
    val refresh = Runnable { files.forEach { LocalFileSystem.getInstance().refreshAndFindFileByIoFile(it) } }
    val application = ApplicationManager.getApplication()
    if (application.isReadAccessAllowed) application.executeOnPooledThread(refresh) else refresh.run()
}
