package maestro.orchestra.plugin

/**
 * name → endpoint, filled by calling [CommandPluginEndpoint.manifest] on declared endpoints.
 * Built-in YAML commands are never stored here; the parser checks them first.
 */
class CommandRegistry : AutoCloseable {
    data class Entry(
        val name: String,
        val allowBare: Boolean,
        val inputSchema: Map<String, Any?>?,
        val capabilities: List<String>,
        val endpoint: CommandPluginEndpoint,
    )

    private val byName = LinkedHashMap<String, Entry>()
    private val endpoints = LinkedHashSet<CommandPluginEndpoint>()

    fun names(): Set<String> = byName.keys

    fun isEmpty(): Boolean = byName.isEmpty()

    fun find(name: String): Entry? = byName[name]

    fun register(manifest: PluginCommandManifest, endpoint: CommandPluginEndpoint, reservedNames: Set<String>) {
        val name = manifest.name.trim()
        require(name.isNotEmpty()) { "Plugin command name must not be empty" }
        if (name in reservedNames) {
            throw PluginProtocolException(
                "Plugin command '$name' conflicts with a built-in Maestro command"
            )
        }
        if (name in byName) {
            throw PluginProtocolException(
                "Plugin command '$name' is registered by more than one endpoint"
            )
        }
        byName[name] = Entry(
            name = name,
            allowBare = manifest.allowBare,
            inputSchema = manifest.inputSchema,
            capabilities = manifest.capabilities,
            endpoint = endpoint,
        )
        endpoints.add(endpoint)
    }

    override fun close() {
        endpoints.forEach { runCatching { it.close() } }
        endpoints.clear()
        byName.clear()
    }

    companion object {
        val EMPTY = CommandRegistry()

        /**
         * Process-wide registry for the current test run. Plugin endpoints are loaded once
         * during workspace planning and must stay visible on worker threads that parse flows.
         */
        @Volatile
        private var installed: CommandRegistry = EMPTY

        fun current(): CommandRegistry = installed

        fun install(registry: CommandRegistry): CommandRegistry {
            val previous = installed
            if (previous !== registry && previous !== EMPTY) {
                previous.close()
            }
            installed = if (registry === EMPTY) EMPTY else registry
            return previous
        }

        fun clear() {
            val previous = installed
            installed = EMPTY
            if (previous !== EMPTY) {
                previous.close()
            }
        }

        fun <T> withRegistry(registry: CommandRegistry, block: () -> T): T {
            val previous = install(registry)
            try {
                return block()
            } finally {
                install(previous)
            }
        }
    }
}
