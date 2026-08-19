package maestro.test

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import maestro.Maestro
import maestro.SwipeDirection
import maestro.orchestra.Orchestra
import maestro.orchestra.plugin.CommandRegistry
import maestro.orchestra.plugin.ExecuteResult
import maestro.orchestra.plugin.InProcessPluginEndpoint
import maestro.orchestra.plugin.PluginCommandManifest
import maestro.orchestra.plugin.PluginDriverSession
import maestro.orchestra.plugin.PluginManifest
import maestro.orchestra.yaml.YamlCommandReader
import maestro.orchestra.yaml.officialYamlCommandNames
import maestro.test.drivers.FakeDriver
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText

class PluginCommandIntegrationTest {

    @AfterEach
    fun tearDown() {
        CommandRegistry.clear()
    }

    @Test
    fun `plugin command executes through Orchestra without touching built-in paths`(@TempDir dir: Path) {
        val executed = mutableListOf<Any?>()
        val endpoint = InProcessPluginEndpoint(
            onManifest = {
                PluginManifest(commands = listOf(PluginCommandManifest(name = "customLog", allowBare = true)))
            },
            onExecute = { request ->
                executed.add(request.payload)
                ExecuteResult(mutating = false, output = mapOf("PLUGIN_RAN" to "1"), logs = listOf("logged"))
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
            - customLog: hello plugin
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

        assertThat(executed).containsExactly("hello plugin")
        driver.assertNoInteraction()
    }

    @Test
    fun `plugin logs appear in command metadata like console log`(@TempDir dir: Path) {
        val endpoint = InProcessPluginEndpoint(
            onManifest = {
                PluginManifest(commands = listOf(PluginCommandManifest(name = "pyLog", allowBare = true)))
            },
            onExecute = {
                ExecuteResult(mutating = false, logs = listOf("pyLog: hello from plugin"))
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
            - pyLog: hello
            """.trimIndent()
        )
        val commands = YamlCommandReader.readCommands(flow)
        val seenLogs = mutableListOf<String>()

        val driver = FakeDriver()
        driver.open()
        Maestro(driver).use { maestro ->
            runBlocking {
                Orchestra(
                    maestro,
                    lookupTimeoutMs = 0L,
                    optionalLookupTimeoutMs = 0L,
                    onCommandMetadataUpdate = { _, metadata ->
                        seenLogs += metadata.logMessages
                    },
                ).runFlow(commands)
            }
        }

        assertThat(seenLogs).contains("pyLog: hello from plugin")
        driver.assertNoInteraction()
    }

    @Test
    fun `pySwipe interpolates params and calls official swipe`(@TempDir dir: Path) {
        val endpoint = InProcessPluginEndpoint(
            onManifest = {
                PluginManifest(
                    commands = listOf(
                        PluginCommandManifest(name = "pySwipe", capabilities = listOf("driver"))
                    )
                )
            },
            onExecute = { request ->
                @Suppress("UNCHECKED_CAST")
                val payload = request.payload as Map<String, Any?>
                val host = PluginDriverSession.current()
                    ?: error("driver host missing")
                host.invoke("command/swipe", payload)
                ExecuteResult(mutating = true, logs = listOf("pySwipe via command/swipe"))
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
            - evalScript: ${'$'}{output.dir = 'LEFT'}
            - evalScript: ${'$'}{output.dur = '800'}
            - pySwipe:
                direction: ${'$'}{output.dir}
                duration: ${'$'}{output.dur}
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

        driver.assertHasEvent(FakeDriver.Event.SwipeWithDirection(SwipeDirection.LEFT, 800L))
    }
}
