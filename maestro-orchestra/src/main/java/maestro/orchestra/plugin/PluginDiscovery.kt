package maestro.orchestra.plugin

import maestro.orchestra.PluginEndpointConfig
import maestro.orchestra.WorkspaceConfig
import maestro.orchestra.yaml.officialYamlCommandNames
import java.nio.file.Path
import kotlin.io.path.absolute
import kotlin.io.path.exists

object PluginDiscovery {
    const val ENV_PLUGINS = "MAESTRO_PLUGINS"

    fun load(
        workspaceConfig: WorkspaceConfig,
        workspaceRoot: Path,
        env: Map<String, String> = System.getenv(),
        reservedNames: Set<String> = officialYamlCommandNames(),
    ): CommandRegistry {
        val specs = workspaceEndpoints(workspaceConfig) + envEndpoints(env)
        if (specs.isEmpty()) return CommandRegistry.EMPTY

        val registry = CommandRegistry()
        try {
            specs.forEach { spec ->
                val endpoint = openEndpoint(spec, workspaceRoot)
                val manifest = try {
                    endpoint.manifest()
                } catch (e: Exception) {
                    endpoint.close()
                    throw PluginProtocolException("Failed to load plugin manifest from ${spec.display}: ${e.message}", e)
                }
                if (manifest.commands.isEmpty()) {
                    endpoint.close()
                    throw PluginProtocolException("Plugin ${spec.display} returned an empty manifest")
                }
                manifest.commands.forEach { command ->
                    registry.register(command, endpoint, reservedNames)
                }
            }
        } catch (e: Exception) {
            registry.close()
            throw e
        }
        return registry
    }

    fun install(
        workspaceConfig: WorkspaceConfig,
        workspaceRoot: Path,
        env: Map<String, String> = System.getenv(),
    ): CommandRegistry {
        val registry = load(workspaceConfig, workspaceRoot, env)
        if (!registry.isEmpty()) {
            CommandRegistry.install(registry)
        }
        return registry
    }

    private fun workspaceEndpoints(workspaceConfig: WorkspaceConfig): List<EndpointSpec> {
        return workspaceConfig.plugins.orEmpty().map { config ->
            EndpointSpec.fromArgv(config.endpoint)
        }
    }

    private fun envEndpoints(env: Map<String, String>): List<EndpointSpec> {
        val raw = env[ENV_PLUGINS]?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { token ->
            EndpointSpec.fromArgv(listOf(token))
        }
    }

    private fun openEndpoint(spec: EndpointSpec, workspaceRoot: Path): CommandPluginEndpoint {
        return when (spec) {
            is EndpointSpec.Http -> HttpPluginEndpoint(spec.url)
            is EndpointSpec.Stdio -> StdioPluginEndpoint(
                command = resolveArgv(spec.argv, workspaceRoot),
                workingDirectory = workspaceRoot,
            )
        }
    }

    private fun resolveArgv(argv: List<String>, workspaceRoot: Path): List<String> {
        if (argv.isEmpty()) throw PluginProtocolException("Plugin endpoint argv must not be empty")
        return argv.map { token ->
            if (token.startsWith("-") || token.startsWith("http://") || token.startsWith("https://")) {
                token
            } else {
                val candidate = workspaceRoot.resolve(token)
                if (candidate.exists()) candidate.absolute().normalize().toString() else token
            }
        }
    }

    private sealed class EndpointSpec {
        abstract val display: String

        data class Stdio(val argv: List<String>) : EndpointSpec() {
            override val display: String = argv.joinToString(" ")
        }

        data class Http(val url: String) : EndpointSpec() {
            override val display: String = url
        }

        companion object {
            fun fromArgv(argv: List<String>): EndpointSpec {
                require(argv.isNotEmpty()) { "plugin endpoint must not be empty" }
                val first = argv.first()
                return if (argv.size == 1 && (first.startsWith("http://") || first.startsWith("https://"))) {
                    Http(first)
                } else {
                    Stdio(argv)
                }
            }
        }
    }
}
