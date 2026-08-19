package maestro.orchestra.plugin

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.JsonNode

/**
 * Language-agnostic command plugin I/O. Transports (stdio, HTTP, in-process)
 * serialize these shapes; they are not a JVM interface authors must implement.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PluginManifest(
    val commands: List<PluginCommandManifest> = emptyList(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PluginCommandManifest(
    val name: String,
    val allowBare: Boolean = false,
    val inputSchema: Map<String, Any?>? = null,
    val capabilities: List<String> = emptyList(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ParseRequest(
    val name: String,
    val value: Any? = null,
    val source: PluginSource? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PluginSource(
    val path: String? = null,
    val startLine: Int? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ParseResult(
    val payload: Any? = null,
    val description: String? = null,
    val optional: Boolean = false,
    val label: String? = null,
    val error: PluginError? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ExecuteRequest(
    val name: String,
    val payload: Any? = null,
    val env: Map<String, String> = emptyMap(),
    val output: Map<String, Any?> = emptyMap(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class ExecuteResult(
    val mutating: Boolean = false,
    /** Flow env vars written via [maestro.js.JsEngine.putEnv]. */
    val output: Map<String, String>? = null,
    /** Keys written to the JS `output` object (same as [runScript]). */
    val jsOutput: Map<String, String>? = null,
    val logs: List<String>? = null,
    val error: PluginError? = null,
    val retryable: Boolean = false,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PluginError(
    val message: String,
    val code: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class JsonRpcRequest(
    val jsonrpc: String = "2.0",
    val id: Int,
    val method: String,
    val params: Any? = emptyMap<String, Any>(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class JsonRpcResponse(
    val jsonrpc: String? = null,
    val id: Int? = null,
    val result: JsonNode? = null,
    val error: JsonRpcError? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
internal data class JsonRpcError(
    val code: Int = 0,
    val message: String = "Unknown error",
)

class PluginProtocolException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
