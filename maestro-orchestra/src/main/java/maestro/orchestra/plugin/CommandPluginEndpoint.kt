package maestro.orchestra.plugin

/**
 * Host-side adapter that can complete the three protocol operations.
 * Authors never need this type — they speak JSON I/O over stdio or HTTP.
 */
interface CommandPluginEndpoint : AutoCloseable {
    fun manifest(): PluginManifest
    fun parse(request: ParseRequest): ParseResult
    fun execute(request: ExecuteRequest): ExecuteResult
    override fun close() {}
}
