package maestro.test

import kotlinx.coroutines.runBlocking
import maestro.Maestro
import maestro.orchestra.Orchestra
import maestro.orchestra.plugin.CommandRegistry
import maestro.orchestra.plugin.ExecuteResult
import maestro.orchestra.plugin.InProcessPluginEndpoint
import maestro.orchestra.plugin.PluginCommandManifest
import maestro.orchestra.plugin.PluginManifest
import maestro.orchestra.yaml.YamlCommandReader
import maestro.orchestra.yaml.officialYamlCommandNames
import maestro.test.drivers.FakeDriver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

class RunPyScriptPluginIntegrationTest {

    @AfterEach
    fun tearDown() {
        CommandRegistry.clear()
    }

    @Test
    fun `runPyScript writes to js output through Orchestra like runScript`(@TempDir dir: Path) {
        val endpoint = InProcessPluginEndpoint(
            onManifest = {
                PluginManifest(
                    commands = listOf(
                        PluginCommandManifest(name = "runPyScript", capabilities = listOf("env", "output"))
                    )
                )
            },
            onExecute = { request ->
                val payload = request.payload as Map<*, *>
                val env = request.env + (payload["env"] as? Map<String, String> ?: emptyMap())
                val a = env["a"]?.toInt() ?: 0
                val b = env["b"]?.toInt() ?: 0
                ExecuteResult(
                    mutating = false,
                    jsOutput = mapOf(
                        "sum" to (a + b).toString(),
                        "message" to "Hello, ${env["USER"] ?: "world"}! sum=${a + b}",
                    ),
                )
            },
        )
        val registry = CommandRegistry()
        endpoint.manifest().commands.forEach {
            registry.register(it, endpoint, officialYamlCommandNames())
        }
        CommandRegistry.install(registry)

        val flow = dir.resolve("flow.yaml")
        flow.writeText(
            """
            appId: com.example.app
            ---
            - runPyScript:
                file: scripts/calc_sum.py
                env:
                  a: "10"
                  b: "32"
            - assertTrue: ${'$'}{output.sum == '42'}
            - assertTrue: ${'$'}{output.message == 'Hello, world! sum=42'}
            """.trimIndent()
        )

        val commands = YamlCommandReader.readCommands(flow)
        val driver = FakeDriver()
        driver.open()
        Maestro(driver).use { maestro ->
            runBlocking {
                Orchestra(maestro, lookupTimeoutMs = 0L, optionalLookupTimeoutMs = 0L).runFlow(commands)
            }
        }

        driver.assertNoInteraction()
    }
}
