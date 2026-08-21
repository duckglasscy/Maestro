package maestro.cli.session

import maestro.cli.db.KeyValueStore
import maestro.device.Platform
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

class SessionStore(private val keyValueStore: KeyValueStore) {

    fun heartbeat(sessionId: String, platform: Platform, deviceId: String) {
        synchronized(keyValueStore) {
            keyValueStore.set(
                key = key(sessionId, platform, deviceId),
                value = System.currentTimeMillis().toString(),
            )

            pruneInactiveSessions()
        }
    }

    private fun pruneInactiveSessions() {
        keyValueStore.keys()
            .forEach { key ->
                val lastHeartbeat = keyValueStore.get(key)?.toLongOrNull()
                if (lastHeartbeat != null && System.currentTimeMillis() - lastHeartbeat >= TimeUnit.SECONDS.toMillis(21)) {
                    keyValueStore.delete(key)
                }
            }
    }

    fun delete(sessionId: String, platform: Platform, deviceId: String) {
        synchronized(keyValueStore) {
            keyValueStore.delete(
                key(sessionId, platform, deviceId)
            )
        }
    }

    fun activeSessions(): List<String> {
        synchronized(keyValueStore) {
            return keyValueStore
                .keys()
                .filter { key ->
                    val lastHeartbeat = keyValueStore.get(key)?.toLongOrNull()
                    lastHeartbeat != null && System.currentTimeMillis() - lastHeartbeat < TimeUnit.SECONDS.toMillis(21)
                }
        }
    }

    fun shouldCloseSession(platform: Platform, deviceId: String): Boolean {
        return activeSessionsForDevice(platform, deviceId).isEmpty()
    }

    fun activeSessionsForDevice(platform: Platform, deviceId: String): List<String> {
        val devicePrefix = "${platform}_${deviceId}_"
        synchronized(keyValueStore) {
            return activeSessions().filter { it.startsWith(devicePrefix) }
        }
    }

    fun hasActiveSessionForDevice(
        sessionId: String,
        platform: Platform,
        deviceId: String
    ): Boolean {
        val currentKey = key(sessionId, platform, deviceId)
        val devicePrefix = "${platform}_${deviceId}_"
        synchronized(keyValueStore) {
            pruneInactiveSessions()
            return activeSessions()
                .any { it.startsWith(devicePrefix) && it != currentKey }
        }
    }

    /**
     * Drop every session for [deviceId] except [sessionId] (if provided).
     * CLI test runs should call this so a stale Studio/previous-run heartbeat
     * cannot skip driver open while pointing at a fresh random port.
     */
    fun clearSessionsForDevice(
        platform: Platform,
        deviceId: String,
        keepSessionId: String? = null,
    ) {
        val devicePrefix = "${platform}_${deviceId}_"
        val keepKey = keepSessionId?.let { key(it, platform, deviceId) }
        synchronized(keyValueStore) {
            keyValueStore.keys()
                .filter { it.startsWith(devicePrefix) && it != keepKey }
                .forEach { keyValueStore.delete(it) }
        }
    }

    private fun key(sessionId: String, platform: Platform, deviceId: String): String {
        return "${platform}_${deviceId}_$sessionId"
    }

    companion object {
        val default by lazy {
            SessionStore(
                KeyValueStore(
                    dbFile = Paths
                        .get(System.getProperty("user.home"), ".maestro", "sessions")
                        .toFile()
                        .also { it.parentFile.mkdirs() }
                )
            )
        }
    }
}
