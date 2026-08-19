package maestro.orchestra.plugin

import com.fasterxml.jackson.databind.JsonNode
import java.util.concurrent.atomic.AtomicInteger

internal class JsonRpcPluginClient(
    private val sendAndReceive: (requestJson: String) -> String,
) {
    private val nextId = AtomicInteger(1)

    fun call(method: String, params: Any?): JsonNode {
        val request = JsonRpcRequest(id = nextId.getAndIncrement(), method = method, params = params)
        val raw = sendAndReceive(PluginJson.encode(request))
        val response = try {
            PluginJson.decode<JsonRpcResponse>(raw)
        } catch (e: Exception) {
            throw PluginProtocolException("Plugin returned invalid JSON-RPC: $raw", e)
        }
        if (response.error != null) {
            throw PluginProtocolException("Plugin error (${response.error.code}): ${response.error.message}")
        }
        return response.result ?: throw PluginProtocolException("Plugin JSON-RPC response missing result: $raw")
    }

    fun manifest(): PluginManifest = PluginJson.decode(call("manifest", emptyMap<String, Any>()))

    fun parse(request: ParseRequest): ParseResult = PluginJson.decode(call("parse", request))

    fun execute(request: ExecuteRequest): ExecuteResult = PluginJson.decode(call("execute", request))
}
