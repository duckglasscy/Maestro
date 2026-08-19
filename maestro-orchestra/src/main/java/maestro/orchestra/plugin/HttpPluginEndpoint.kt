package maestro.orchestra.plugin

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** JSON-RPC over HTTP POST to a single URL. */
class HttpPluginEndpoint(
    private val url: String,
    timeoutMs: Long = 30_000,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build(),
) : CommandPluginEndpoint {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val client = JsonRpcPluginClient { requestJson ->
        val httpRequest = Request.Builder()
            .url(url)
            .post(requestJson.toRequestBody(jsonMedia))
            .build()
        httpClient.newCall(httpRequest).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw PluginProtocolException("Plugin HTTP ${response.code} from $url: $body")
            }
            body
        }
    }

    override fun manifest(): PluginManifest = client.manifest()

    override fun parse(request: ParseRequest): ParseResult = client.parse(request)

    override fun execute(request: ExecuteRequest): ExecuteResult = client.execute(request)
}
