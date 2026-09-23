# `.mcp.kts`: call MCP tools from a Kotlin script

This example adds a new script type, `.mcp.kts`. In such a script you connect to an
[MCP](https://modelcontextprotocol.io) server and call its tools as ordinary Kotlin functions:

```kotlin
@file:McpServer("youtrack", "https://youtrack.jetbrains.com/mcp")

youtrack.searchIssues(query = "project: KT #Unresolved").issues.forEach { println(it.summary) }
```

Nobody writes `youtrack` or `searchIssues` by hand. When the script is compiled, the script
definition asks the server which tools it has and generates Kotlin code for them. The script is
compiled together with that code, so the editor completes tool names and checks argument types.
This works in IntelliJ IDEA and on the command line.

## What you can learn from it

- `refineConfiguration { onAnnotations(...) }`: the definition reads `@file:McpServer`, connects to
  the server and generates code while the script is compiled.
- `importScripts`: the generated code is a Kotlin script too. It declares the class `YoutrackBindings`
  and `val youtrack`, and it is compiled together with the user's script.
- `updateClasspath`: the definition lists the jars the script compiles against.
- `ScriptDefinitionsProvider`: the IntelliJ IDEA plugin registers the definition in the IDE. In
  `provideDefinitions` it adds an IDE-only step: refresh the generated files in the IDE's virtual file
  system, so the editor sees them.

## Building

This example is a separate Gradle build, and the root project does not include it: its plugin module
downloads IntelliJ IDEA (about 1.5 GB) to compile against. To open it in IntelliJ IDEA, use
`File | Open...` and select `jvm/mcp-kts`, or press **+** in the Gradle tool window of the root
project and select `jvm/mcp-kts/build.gradle.kts`.

Run the commands from the repository root:

```bash
./gradlew -p jvm/mcp-kts build -x :mcp-intellij-plugin:build   # the definition and its tests, no IDE download
./gradlew -p jvm/mcp-kts buildPlugin                           # the plugin zip
./gradlew -p jvm/mcp-kts runIde                                # IntelliJ IDEA 2026.3 with the plugin installed
```

To install the plugin in your IDE, use `Settings | Plugins | ⚙ | Install Plugin from Disk...`.

## Trying it

Start the demo server. You need only the `kotlin` command from the Kotlin compiler:

```bash
kotlin jvm/mcp-kts/samples/demo-server.main.kts   # port 3000; pass another port as an argument
```

Then open [`samples/hello.mcp.kts`](samples/hello.mcp.kts) in the IDE that `runIde` starts.

[`samples/idea.mcp.kts`](samples/idea.mcp.kts) calls the MCP server that is built into IntelliJ IDEA.
That server needs an auth token, and if several projects are open, also the project path. The script
reads both from environment variables:

```kotlin
@file:McpServer(
    name = "idea",
    url = "http://127.0.0.1:64342/sse",
    envHeaders = [
        "IJ_MCP_AUTH_TOKEN=IJ_MCP_AUTH_TOKEN",
        "IJ_MCP_SERVER_PROJECT_PATH=IJ_MCP_SERVER_PROJECT_PATH",
    ]
)
```

Set them in the shell that starts the IDE:

```bash
export IJ_MCP_AUTH_TOKEN="$(cat "<IDE config dir>/global_mcp_server_token.txt")"   # see Settings | Tools | MCP Server
export IJ_MCP_SERVER_PROJECT_PATH=/path/to/project
./gradlew -p jvm/mcp-kts runIde
```

### Headers and tokens

- `headers = ["Name=Value"]`: the value is written into the generated code next to the script. Do
  not put secrets here.
- `envHeaders = ["Name=ENV_VARIABLE"]`: the value is read from the environment variable on every
  call. If the variable is not set, the header is not sent.
- A bearer token is read from the environment variable `MCP_KTS_TOKEN_<SERVERNAME>`.

A URL that ends in `/sse` uses SSE, any other URL uses streamable HTTP. `stdio` servers are not
supported.

## Generated code

The definition writes the generated code next to the script. You can commit it or add it to
`.gitignore`:

```
foo.mcp.kts
mcp-kts-generated/foo/<ServerName>Bindings.mcp.kts
```

Each time the script is compiled, the definition asks the server for its tools again:

- The server answers and the tools did not change: the file stays as it is.
- The server answers and the tools changed: the file is rewritten, with a warning.
- The server does not answer and the file exists: the old file is used, with a warning. So the script
  also compiles offline.
- The server does not answer and there is no file: compilation fails. Open the script once while the
  server is running.

If the definition cannot write next to the script (a read-only directory), or the script is not a file
on disk (for example, it is compiled from a string), the generated code goes to a new temporary
directory. Such a script does not compile offline. Add `-Dmcp.kts.printBindings=true` to print the
generated code during compilation.
