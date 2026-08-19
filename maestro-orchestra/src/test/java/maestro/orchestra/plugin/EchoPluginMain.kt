package maestro.orchestra.plugin

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue

/**
 * Test double that speaks the plugin JSON-RPC contract on stdin/stdout.
 */
object EchoPluginMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val mapper = jacksonObjectMapper()
        val stdin = System.`in`.bufferedReader()
        while (true) {
            val line = stdin.readLine() ?: break
            if (line.isBlank()) continue
            val request = mapper.readValue<Map<String, Any?>>(line)
            val method = request["method"] as? String
            val params = (request["params"] as? Map<*, *>) ?: emptyMap<String, Any?>()
            val result: Any = when (method) {
                "manifest" -> mapOf(
                    "commands" to listOf(
                        mapOf("name" to "customLog", "allowBare" to true)
                    )
                )
                "parse" -> mapOf(
                    "payload" to params["value"],
                    "description" to "customLog",
                )
                "execute" -> mapOf(
                    "mutating" to false,
                    "output" to mapOf("PLUGIN_RAN" to "1"),
                    "logs" to listOf("echo"),
                )
                else -> mapOf<String, Any>()
            }
            val response = mapOf(
                "jsonrpc" to "2.0",
                "id" to request["id"],
                "result" to result,
            )
            println(mapper.writeValueAsString(response))
            System.out.flush()
        }
    }
}
