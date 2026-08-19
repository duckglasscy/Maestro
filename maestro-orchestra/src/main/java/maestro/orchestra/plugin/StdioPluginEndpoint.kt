package maestro.orchestra.plugin

import org.slf4j.LoggerFactory
import java.io.BufferedReader
import java.io.BufferedWriter
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Line-delimited JSON-RPC over a child process stdin/stdout. Language-agnostic:
 * any executable that speaks the three methods is a valid plugin.
 */
class StdioPluginEndpoint(
    private val command: List<String>,
    private val workingDirectory: Path? = null,
    private val timeoutMs: Long = 30_000,
) : CommandPluginEndpoint {

    private val lock = ReentrantLock()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private val client = JsonRpcPluginClient { request -> transact(request) }

    override fun manifest(): PluginManifest = client.manifest()

    override fun parse(request: ParseRequest): ParseResult = client.parse(request)

    override fun execute(request: ExecuteRequest): ExecuteResult = client.execute(request)

    override fun close() {
        lock.withLock {
            runCatching { writer?.close() }
            runCatching { reader?.close() }
            process?.destroy()
            if (process?.waitFor(2, TimeUnit.SECONDS) == false) {
                process?.destroyForcibly()
            }
            process = null
            writer = null
            reader = null
        }
    }

    private fun transact(requestJson: String): String = lock.withLock {
        ensureStarted()
        val out = writer ?: throw PluginProtocolException("Plugin process has no stdin: $command")
        val input = reader ?: throw PluginProtocolException("Plugin process has no stdout: $command")
        out.write(requestJson)
        out.newLine()
        out.flush()
        var response: String? = null
        while (response == null) {
            val line = input.readLine()
                ?: throw PluginProtocolException("Plugin process closed stdout: $command")
            val node = try {
                PluginJson.mapper.readTree(line)
            } catch (_: Exception) {
                throw PluginProtocolException("Plugin returned invalid JSON-RPC: $line")
            }
            if (node.hasNonNull("method")) {
                handlePluginHostCall(out, node)
            } else {
                response = line
            }
        }
        response
    }

    private fun handlePluginHostCall(out: BufferedWriter, node: com.fasterxml.jackson.databind.JsonNode) {
        val method = node.get("method").asText()
        val id = node.get("id")
        @Suppress("UNCHECKED_CAST")
        val params = (node.get("params")?.toJavaValue() as? Map<String, Any?>) ?: emptyMap()
        val host = PluginDriverSession.current()
        val response: Map<String, Any?> = try {
            if (host == null) {
                throw PluginProtocolException("Plugin called $method but no driver host is bound (stdio nested RPC only during execute)")
            }
            mapOf(
                "jsonrpc" to "2.0",
                "id" to (id?.toJavaValue() ?: 0),
                "result" to host.invoke(method, params),
            )
        } catch (e: Exception) {
            mapOf(
                "jsonrpc" to "2.0",
                "id" to (id?.toJavaValue() ?: 0),
                "error" to mapOf(
                    "code" to -32000,
                    "message" to (e.message ?: "driver call failed"),
                ),
            )
        }
        out.write(PluginJson.encode(response))
        out.newLine()
        out.flush()
    }

    private fun ensureStarted() {
        val existing = process
        if (existing != null && existing.isAlive) return
        val builder = ProcessBuilder(command)
            .redirectError(ProcessBuilder.Redirect.PIPE)
        workingDirectory?.let { builder.directory(it.toFile()) }
        val started = try {
            builder.start()
        } catch (e: Exception) {
            throw PluginProtocolException("Failed to start plugin endpoint $command", e)
        }
        process = started
        writer = started.outputStream.bufferedWriter()
        reader = started.inputStream.bufferedReader()
        Thread({
            started.errorStream.bufferedReader().useLines { lines ->
                lines.forEach { logger.debug("plugin[{}]: {}", command.firstOrNull(), it) }
            }
        }, "maestro-plugin-stderr").apply {
            isDaemon = true
            start()
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(StdioPluginEndpoint::class.java)
    }
}
