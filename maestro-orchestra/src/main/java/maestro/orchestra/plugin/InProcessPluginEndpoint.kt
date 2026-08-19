package maestro.orchestra.plugin

/** JVM test/host adapter. Not required for plugins written in other languages. */
class InProcessPluginEndpoint(
    private val onManifest: () -> PluginManifest,
    private val onParse: (ParseRequest) -> ParseResult = { request ->
        ParseResult(
            payload = request.value,
            description = "Run plugin command ${request.name}",
        )
    },
    private val onExecute: (ExecuteRequest) -> ExecuteResult = { ExecuteResult(mutating = false) },
) : CommandPluginEndpoint {
    override fun manifest(): PluginManifest = onManifest()
    override fun parse(request: ParseRequest): ParseResult = onParse(request)
    override fun execute(request: ExecuteRequest): ExecuteResult = onExecute(request)
}
