package com.jetbrains.mcpkts

import com.jetbrains.mcpkts.codegen.McpCodeGenerator
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.net.JarURLConnection
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlin.script.experimental.annotations.KotlinScript
import kotlin.script.experimental.api.ResultWithDiagnostics
import kotlin.script.experimental.api.ResultWithDiagnostics.Success
import kotlin.script.experimental.api.ScriptCompilationConfiguration
import kotlin.script.experimental.api.ScriptCollectedData
import kotlin.script.experimental.api.ScriptConfigurationRefinementContext
import kotlin.script.experimental.api.ScriptDiagnostic
import kotlin.script.experimental.api.ScriptAcceptedLocation
import kotlin.script.experimental.api.acceptedLocations
import kotlin.script.experimental.api.asSuccess
import kotlin.script.experimental.api.collectedAnnotations
import kotlin.script.experimental.api.defaultImports
import kotlin.script.experimental.api.ide
import kotlin.script.experimental.api.isStandalone
import kotlin.script.experimental.api.makeFailureResult
import kotlin.script.experimental.api.refineConfiguration
import kotlin.script.experimental.api.importScripts
import kotlin.script.experimental.host.FileScriptSource
import kotlin.script.experimental.jvm.jvm
import kotlin.script.experimental.jvm.updateClasspath

@Target(AnnotationTarget.FILE)
@Repeatable
annotation class McpServer(
    val name: String,
    val url: String,
    val headers: Array<String> = [],
    val envHeaders: Array<String> = [],
)

@KotlinScript(
    fileExtension = "mcp.kts",
    compilationConfiguration = McpScriptCompilationConfiguration::class,
)
abstract class McpScript(val args: Array<String> = emptyArray())

object McpScriptCompilationConfiguration : ScriptCompilationConfiguration({
    defaultImports(McpServer::class)
    jvm {
        updateClasspath(scriptCompilationClasspath())
    }
    refineConfiguration {
        onAnnotations(listOf(McpServer::class), ::refineMcp)
    }
    isStandalone(true)
    ide {
        acceptedLocations(ScriptAcceptedLocation.Everywhere)
    }
})

// Jars a script compiles and runs against. Definition class loader differs per host:
// IDE holds only definition jar, Gradle tests hold whole test classpath.
private fun scriptCompilationClasspath(): List<File> = listOfNotNull(
    locationOf(McpScript::class.java),      // this definition: McpRuntime and McpResult, called by generated code
    locationOf(ContentBlock::class.java),   // MCP SDK: McpResult.content is List<ContentBlock>
    locationOf(JsonObject::class.java),     // kotlinx-serialization-json: tool arguments and results
    locationOf(Unit::class.java),           // kotlin-stdlib
    locationOf(CoroutineScope::class.java), // kotlinx-coroutines: McpRuntime uses runBlocking; not bundled in definition jar
    // kotlin-reflect: kotlinc 2.4.21+ keeps it in parent class loader that does not see stdlib.
    // Listed here, it loads next to stdlib; without it scripts fail on kotlin/jvm/internal/ReflectionFactory.
    runCatching { Class.forName("kotlin.reflect.full.KClasses") }.getOrNull()?.let(::locationOf),
).distinct().filter { it.exists() }

// Jar or classes directory a class was loaded from.
// IDE, kotlinc: jar comes from .class resource URL (IntelliJ's UrlClassLoader leaves codeSource null).
// Classes directory (Gradle tests): URL is not a jar URL, directory comes from codeSource.
fun locationOf(klass: Class<*>): File? {
    val resource = klass.getResource("/" + klass.name.replace('.', '/') + ".class")
    if (resource != null) {
        val connection = runCatching { resource.openConnection() }.getOrNull()
        if (connection is JarURLConnection) {
            runCatching { File(connection.jarFileURL.toURI()) }.getOrNull()?.let { return it }
        }
    }
    return klass.protectionDomain?.codeSource?.location
        ?.let { runCatching { File(it.toURI()) }.getOrNull() }
}

private fun refineMcp(
    context: ScriptConfigurationRefinementContext,
): ResultWithDiagnostics<ScriptCompilationConfiguration> {
    val servers = try {
        parseMcpServers(context)
    } catch (error: IllegalArgumentException) {
        return makeFailureResult(error.message ?: "Invalid McpServer annotation.")
    }
    if (servers.isEmpty()) {
        return context.compilationConfiguration.asSuccess()
    }

    val bindingsOwners = mutableMapOf<String, String>()
    for (server in servers) {
        if (!server.name.matches(KOTLIN_IDENTIFIER)) {
            return makeFailureResult(
                "MCP server name '${server.name}' is not a valid Kotlin identifier for generated bindings.",
            )
        }
        // "demo" and "Demo" would share one class, and the second would overwrite the first.
        val previous = bindingsOwners.put(McpCodeGenerator.bindingsClassName(server.name), server.name)
        if (previous != null) {
            return makeFailureResult(
                "MCP servers '$previous' and '${server.name}' both generate " +
                    "${McpCodeGenerator.bindingsClassName(server.name)}; rename one of them.",
            )
        }
    }

    val printBindings = System.getProperty(MCP_KTS_PRINT_BINDINGS_PROPERTY).toBoolean()
    // Script compiled from string has made-up locationId ("$1a2b3c.kts"), not file path, hence isFile.
    val scriptLocation = context.script.locationId?.let(::File)?.absoluteFile?.takeIf { it.isFile }
    // Next to script: mcp-kts-generated/<script-name>/. Script without file: new private temp directory.
    val generatedDir = scriptLocation
        ?.let { it.resolveSibling(GENERATED_DIR_NAME).resolve(it.name.removeSuffix(".mcp.kts")) }
        ?: Files.createTempDirectory("mcp-kts").toFile()
    val generatedFiles = mutableListOf<File>()
    val diagnostics = mutableListOf<ScriptDiagnostic>()

    for (server in servers) {
        val resolution = resolveBindings(generatedDir, server)
        val sourceFile = resolution.sourceFile ?: return makeFailureResult(resolution.message.orEmpty())
        resolution.message?.let { warning ->
            diagnostics += ScriptDiagnostic(
                ScriptDiagnostic.unspecifiedInfo,
                warning,
                ScriptDiagnostic.Severity.WARNING,
                scriptLocation?.path,
                null,
                null,
            )
        }

        if (printBindings) {
            println(sourceFile.readText())
        }
        generatedFiles += sourceFile
    }

    val refined = ScriptCompilationConfiguration(context.compilationConfiguration) {
        // IDE ignores text and resolves imports through VFS: see McpScriptDefinitionsProvider.provideDefinitions.
        importScripts.append(
            generatedFiles.map { file -> FileScriptSource(file, file.readText()) },
        )
    }

    return Success(refined, diagnostics)
}

/** Re-probes [server] and rewrites its bindings; when it is unreachable, reuses the last ones. */
private fun resolveBindings(generatedDir: File, server: McpServerSpec): BindingResolution {
    val mirrorFile = generatedDir.resolve(McpCodeGenerator.bindingsFileName(server.name))
    val previousSource = mirrorFile.takeIf { it.isFile }?.readText()

    val tools = try {
        McpRuntime.listTools(server.name, server.url, server.headers, server.envHeaders)
    } catch (error: Exception) {
        val unreachable = "MCP server '${server.name}' is unreachable at ${server.url}: ${error.message ?: error::class.simpleName}."
        return if (previousSource != null) {
            BindingResolution(mirrorFile, "$unreachable Using the previously generated bindings.")
        } else {
            BindingResolution(null, "$unreachable No previously generated bindings are available; open the script while the server is running to generate them.")
        }
    }

    val bindings = McpCodeGenerator.generate(
        serverName = server.name,
        serverUrl = server.url,
        serverHeaders = server.headers,
        serverEnvHeaders = server.envHeaders,
        tools = tools,
    )
    if (bindings == previousSource) {
        return BindingResolution(mirrorFile)
    }

    val written = try {
        writeOrTemp(mirrorFile, bindings)
    } catch (error: IOException) {
        return BindingResolution(null, "Failed to write bindings for '${server.name}': ${error.message ?: error::class.simpleName}")
    }
    return BindingResolution(
        written,
        when {
            written != mirrorFile -> "Cannot write ${mirrorFile.path}; bindings for '${server.name}' are in a temporary directory."
            previousSource != null -> "MCP server '${server.name}' schema changed at ${server.url}; regenerated bindings."
            else -> null
        },
    )
}

// Script directory can be read-only: then same file name in new temp directory, so script still compiles.
private fun writeOrTemp(file: File, text: String): File = try {
    file.parentFile.mkdirs()
    file.apply { writeText(text) }
} catch (error: IOException) {
    Files.createTempDirectory("mcp-kts").resolve(file.name).toFile().apply { writeText(text) }
}

private val KOTLIN_IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")

private fun parseMcpServers(
    context: ScriptConfigurationRefinementContext,
): List<McpServerSpec> {
    return context.collectedData
        ?.get(ScriptCollectedData.collectedAnnotations)
        .orEmpty()
        .mapNotNull { sourceAnnotation ->
            (sourceAnnotation.annotation as? McpServer)?.let { annotation ->
                McpServerSpec(
                    name = annotation.name,
                    url = annotation.url,
                    headers = parseHeaders(annotation.name, annotation.headers),
                    envHeaders = parseHeaders(annotation.name, annotation.envHeaders),
                )
            }
        }
}

private fun parseHeaders(serverName: String, headers: Array<String>): Map<String, String> {
    return headers.associate { header ->
        val separatorIndex = header.indexOf('=')
        require(separatorIndex > 0) {
            "MCP server '$serverName' has invalid header '$header'. Use the form \"Name=Value\"."
        }
        val name = header.substring(0, separatorIndex).trim()
        val value = header.substring(separatorIndex + 1).trim()
        require(name.isNotEmpty()) {
            "MCP server '$serverName' has invalid header '$header'. Header name cannot be blank."
        }
        name to value
    }
}

private data class McpServerSpec(
    val name: String,
    val url: String,
    val headers: Map<String, String>,
    val envHeaders: Map<String, String>,
)

/** A null [sourceFile] is a failure explained by [message]; otherwise [message] is a warning. */
private data class BindingResolution(
    val sourceFile: File?,
    val message: String? = null,
)

private const val MCP_KTS_PRINT_BINDINGS_PROPERTY = "mcp.kts.printBindings"
private const val GENERATED_DIR_NAME = "mcp-kts-generated"
