package maestro.js

interface JsEngine : AutoCloseable {
    fun onLogMessage(callback: (String) -> Unit)
    fun enterScope()
    fun leaveScope()
    fun putEnv(key: String, value: String)
    fun putOutput(key: String, value: String) {}
    fun envVars(): Map<String, String> = emptyMap()
    fun outputVars(): Map<String, Any?> = emptyMap()
    fun setCopiedText(text: String?)
    fun evaluateScript(
        script: String,
        env: Map<String, String> = emptyMap(),
        sourceName: String = "inline-script",
        runInSubScope: Boolean = false,
        scriptDir: String? = null,
    ): Any?
    
    fun enterEnvScope()
    fun leaveEnvScope()
}
