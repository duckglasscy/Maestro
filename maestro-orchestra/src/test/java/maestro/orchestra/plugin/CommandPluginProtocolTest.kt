package maestro.orchestra.plugin

import com.google.common.truth.Truth.assertThat
import maestro.orchestra.ApplyConfigurationCommand
import maestro.orchestra.LaunchAppCommand
import maestro.orchestra.PluginCommand
import maestro.orchestra.error.SyntaxError
import maestro.orchestra.yaml.YamlCommandReader
import maestro.orchestra.yaml.officialYamlCommandNames
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

class CommandPluginProtocolTest {

    @AfterEach
    fun tearDown() {
        CommandRegistry.clear()
    }

    @Test
    fun `in-process plugin is discovered via manifest and parsed from YAML`(@TempDir dir: Path) {
        val registry = registryWithCustomLog()
        CommandRegistry.install(registry)

        val flow = dir.resolve("flow.yaml")
        flow.writeText(
            """
            appId: com.example.app
            ---
            - customLog: hello from yaml
            - customLog:
                message: nested
            - customLog
            """.trimIndent()
        )

        val commands = YamlCommandReader.readCommands(flow).mapNotNull { it.asCommand() }
        val plugins = commands.filterIsInstance<PluginCommand>()
        assertThat(plugins).hasSize(3)
        assertThat(plugins[0].payload).isEqualTo("hello from yaml")
        assertThat(plugins[1].payload).isEqualTo(mapOf("message" to "nested"))
        assertThat(plugins[2].payload).isNull()
        assertThat(commands.filterIsInstance<ApplyConfigurationCommand>()).isNotEmpty()
    }

    @Test
    fun `built-in commands still parse when a plugin registry is installed`(@TempDir dir: Path) {
        CommandRegistry.install(registryWithCustomLog())
        val flow = dir.resolve("flow.yaml")
        flow.writeText(
            """
            appId: com.example.app
            ---
            - launchApp
            - customLog: hi
            """.trimIndent()
        )
        val commands = YamlCommandReader.readCommands(flow).mapNotNull { it.asCommand() }
        assertThat(commands.filterIsInstance<LaunchAppCommand>()).hasSize(1)
        assertThat(commands.filterIsInstance<PluginCommand>()).hasSize(1)
    }

    @Test
    fun `unknown command is still rejected`(@TempDir dir: Path) {
        CommandRegistry.install(registryWithCustomLog())
        val flow = dir.resolve("flow.yaml")
        flow.writeText(
            """
            appId: com.example.app
            ---
            - notARealCommand: true
            """.trimIndent()
        )
        val error = assertThrows<SyntaxError> {
            YamlCommandReader.readCommands(flow)
        }
        assertThat(error.message).contains("notARealCommand")
    }

    @Test
    fun `plugin cannot register a built-in command name`() {
        val endpoint = InProcessPluginEndpoint(
            onManifest = {
                PluginManifest(commands = listOf(PluginCommandManifest(name = "tapOn")))
            }
        )
        val error = assertThrows<PluginProtocolException> {
            CommandRegistry().register(
                PluginCommandManifest(name = "tapOn"),
                endpoint,
                reservedNames = officialReservedNames(),
            )
        }
        assertThat(error.message).contains("tapOn")
    }

    @Test
    fun `stdio JSON-RPC plugin speaks the contract`() {
        val java = ProcessHandle.current().info().command().orElse("java")
        val classpath = System.getProperty("java.class.path")
        StdioPluginEndpoint(
            command = listOf(java, "-cp", classpath, "maestro.orchestra.plugin.EchoPluginMain"),
        ).use { endpoint ->
            val manifest = endpoint.manifest()
            assertThat(manifest.commands.map { it.name }).containsExactly("customLog")
            val parsed = endpoint.parse(ParseRequest(name = "customLog", value = "hi"))
            assertThat(parsed.payload).isEqualTo("hi")
            val executed = endpoint.execute(ExecuteRequest(name = "customLog", payload = "hi"))
            assertThat(executed.output).containsEntry("PLUGIN_RAN", "1")
        }
    }

    @Test
    fun `python stdio plugin speaks the same contract`() {
        val script = Path.of(System.getenv("PROJECT_DIR") ?: error("PROJECT_DIR not set"))
            .resolve("src/test/resources/plugins/echo_plugin.py")
        val python = listOf("python3", "python").firstOrNull { commandExists(it) }
            ?: return
        StdioPluginEndpoint(command = listOf(python, script.toString())).use { endpoint ->
            val manifest = endpoint.manifest()
            assertThat(manifest.commands.map { it.name }).containsExactly("customLog")
            val executed = endpoint.execute(ExecuteRequest(name = "customLog", payload = "hi"))
            assertThat(executed.logs!!.first()).contains("customLog")
        }
    }

    @Test
    fun `runPyScript python plugin injects env and writes jsOutput`() {
        val projectDir = Path.of(System.getenv("PROJECT_DIR") ?: error("PROJECT_DIR not set"))
        val plugin = projectDir.resolve("src/test/resources/plugins/run_py_script_plugin.py")
        val calcScript = projectDir.resolve("src/test/resources/plugins/scripts/calc_sum.py")
        val python = listOf("python3", "python").firstOrNull { commandExists(it) }
            ?: return

        StdioPluginEndpoint(command = listOf(python, plugin.toString())).use { endpoint ->
            assertThat(endpoint.manifest().commands.map { it.name }).containsExactly("runPyScript")

            val parsed = endpoint.parse(
                ParseRequest(
                    name = "runPyScript",
                    value = mapOf(
                        "file" to calcScript.toString(),
                        "env" to mapOf("a" to "10", "b" to "32"),
                    ),
                )
            )
            assertThat(parsed.payload).isEqualTo(
                mapOf(
                    "file" to calcScript.toString(),
                    "env" to mapOf("a" to "10", "b" to "32"),
                )
            )

            val executed = endpoint.execute(
                ExecuteRequest(
                    name = "runPyScript",
                    payload = parsed.payload,
                    env = mapOf("USER" to "maestro"),
                    output = emptyMap(),
                )
            )
            assertThat(executed.error).isNull()
            assertThat(executed.jsOutput).containsEntry("sum", "42")
            assertThat(executed.jsOutput).containsEntry("message", "Hello, maestro! sum=42")
        }
    }

    @Test
    fun `runPyScript reads env and writes jsOutput`() {
        val projectDir = Path.of(System.getenv("PROJECT_DIR") ?: error("PROJECT_DIR not set"))
        val plugin = projectDir.resolve("src/test/resources/plugins/run_py_script_plugin.py")
        val conditionalScript = projectDir.resolve("src/test/resources/plugins/scripts/calc_conditional.py")
        val python = listOf("python3", "python").firstOrNull { commandExists(it) }
            ?: return

        StdioPluginEndpoint(command = listOf(python, plugin.toString())).use { endpoint ->
            val withEnv = endpoint.execute(
                ExecuteRequest(
                    name = "runPyScript",
                    payload = mapOf(
                        "file" to conditionalScript.toString(),
                        "env" to mapOf("THIS_THING" to "six"),
                    ),
                    env = emptyMap(),
                )
            )
            assertThat(withEnv.jsOutput).containsEntry("something", "foo")

            val withoutEnv = endpoint.execute(
                ExecuteRequest(
                    name = "runPyScript",
                    payload = mapOf("file" to conditionalScript.toString()),
                    env = emptyMap(),
                )
            )
            assertThat(withoutEnv.jsOutput).containsEntry("something", "bar")
        }
    }

    @Test
    fun `workspace plugins yaml accepts a string or argv list`(@TempDir dir: Path) {
        val config = dir.resolve("config.yaml")
        config.writeText(
            """
            plugins:
              - endpoint: python3
              - endpoint:
                  - python3
                  - -m
                  - acme.plugin
              - endpoint: http://127.0.0.1:9100
            """.trimIndent()
        )
        val parsed = YamlCommandReader.readWorkspaceConfig(config)
        assertThat(parsed.plugins).hasSize(3)
        assertThat(parsed.plugins!![0].endpoint).containsExactly("python3")
        assertThat(parsed.plugins!![1].endpoint).containsExactly("python3", "-m", "acme.plugin").inOrder()
        assertThat(parsed.plugins!![2].endpoint).containsExactly("http://127.0.0.1:9100")
    }

    @Test
    fun `execute writes output vars through the in-process adapter`() {
        val endpoint = InProcessPluginEndpoint(
            onManifest = {
                PluginManifest(commands = listOf(PluginCommandManifest(name = "customLog", allowBare = true)))
            },
            onExecute = {
                ExecuteResult(mutating = false, output = mapOf("FROM_PLUGIN" to "yes"), logs = listOf("ok"))
            },
        )
        val result = endpoint.execute(ExecuteRequest(name = "customLog", payload = "x"))
        assertThat(result.output).containsEntry("FROM_PLUGIN", "yes")
    }

    @Test
    fun `pySwipe python plugin calls official swipe via nested JSON-RPC`() {
        val projectDir = Path.of(System.getenv("PROJECT_DIR") ?: error("PROJECT_DIR not set"))
        val plugin = projectDir.resolve("src/test/resources/plugins/py_swipe_plugin.py")
        val python = listOf("python3", "python").firstOrNull { commandExists(it) }
            ?: return

        val calls = mutableListOf<String>()
        val host = PluginDriverInvoker { method, _ ->
            calls.add(method)
            mapOf("ok" to true)
        }

        PluginDriverSession.withHost(host) {
            StdioPluginEndpoint(command = listOf(python, plugin.toString())).use { endpoint ->
                assertThat(endpoint.manifest().commands.map { it.name }).containsExactly("pySwipe")

                val parsed = endpoint.parse(ParseRequest(name = "pySwipe", value = "LEFT"))
                assertThat(parsed.payload).isEqualTo(mapOf("direction" to "LEFT"))

                val directional = endpoint.execute(
                    ExecuteRequest(
                        name = "pySwipe",
                        payload = mapOf("direction" to "up", "duration" to "800"),
                    )
                )
                assertThat(directional.error).isNull()
                assertThat(directional.mutating).isTrue()
                assertThat(calls).containsExactly("command/swipe")

                calls.clear()
                val relative = endpoint.execute(
                    ExecuteRequest(
                        name = "pySwipe",
                        payload = mapOf("start" to "10%, 90%", "end" to "10%, 10%", "duration" to "400"),
                    )
                )
                assertThat(relative.error).isNull()
                assertThat(calls).containsExactly("command/swipe")
            }
        }
    }

    private fun registryWithCustomLog(): CommandRegistry {
        val endpoint = InProcessPluginEndpoint(
            onManifest = {
                PluginManifest(
                    commands = listOf(PluginCommandManifest(name = "customLog", allowBare = true))
                )
            }
        )
        val registry = CommandRegistry()
        endpoint.manifest().commands.forEach {
            registry.register(it, endpoint, officialReservedNames())
        }
        return registry
    }

    private fun officialReservedNames(): Set<String> = officialYamlCommandNames()

    private fun commandExists(name: String): Boolean {
        return try {
            ProcessBuilder(name, "--version").start().waitFor() == 0
        } catch (_: Exception) {
            false
        }
    }
}
