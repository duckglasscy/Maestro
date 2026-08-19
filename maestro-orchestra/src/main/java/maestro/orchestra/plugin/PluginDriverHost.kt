package maestro.orchestra.plugin

import maestro.Driver
import maestro.Point
import maestro.SwipeDirection
import maestro.TreeNode
import okio.Buffer
import maestro.orchestra.ElementSelector
import maestro.orchestra.SwipeCommand
import maestro.orchestra.TapOnPointV2Command
import java.nio.file.Files

/**
 * Bound for the duration of [CommandPluginEndpoint.execute] so a plugin can call
 * host methods over nested JSON-RPC:
 * - `command/swipe` — existing Orchestra swipe (same as YAML `swipe`)
 * - `driver/...` — raw Driver methods, for plugins that cannot use a command
 */
fun interface PluginDriverInvoker {
    fun invoke(method: String, params: Map<String, Any?>): Map<String, Any?>
}

object PluginDriverSession {
    private val current = ThreadLocal<PluginDriverInvoker>()

    fun current(): PluginDriverInvoker? = current.get()

    fun <T> withHost(host: PluginDriverInvoker, block: () -> T): T {
        val previous = current.get()
        current.set(host)
        return try {
            block()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }
}

class PluginDriverHost(
    private val driver: Driver,
    private val runSwipeCommand: ((SwipeCommand) -> Unit)? = null,
    private val runTapOnPointV2Command: ((TapOnPointV2Command) -> Unit)? = null,
) : PluginDriverInvoker {

    override fun invoke(method: String, params: Map<String, Any?>): Map<String, Any?> {
        return when (method) {
            "command/swipe" -> {
                val swipe = swipeCommandFromParams(params)
                val run = runSwipeCommand
                    ?: throw PluginProtocolException("command/swipe is not bound")
                run(swipe)
                mapOf("ok" to true)
            }
            "command/tapOnPointV2" -> {
                val tap = tapOnPointV2CommandFromParams(params)
                val run = runTapOnPointV2Command
                    ?: throw PluginProtocolException("command/tapOnPointV2 is not bound")
                run(tap)
                mapOf("ok" to true)
            }
            "driver/deviceInfo" -> {
                val info = driver.deviceInfo()
                mapOf(
                    "platform" to info.platform.toString(),
                    "widthPixels" to info.widthPixels,
                    "heightPixels" to info.heightPixels,
                    "widthGrid" to info.widthGrid,
                    "heightGrid" to info.heightGrid,
                )
            }
            "driver/swipe" -> {
                val start = point(params["start"], "start")
                val end = point(params["end"], "end")
                val duration = longVal(params["durationMs"], default = 400L)
                driver.swipe(start, end, duration)
                mapOf("ok" to true)
            }
            "driver/swipeDirection" -> {
                val direction = direction(params["direction"])
                val duration = longVal(params["durationMs"], default = 400L)
                driver.swipe(direction, duration)
                mapOf("ok" to true)
            }
            "driver/swipeFrom" -> {
                val origin = Point(intVal(params["x"], "x"), intVal(params["y"], "y"))
                val direction = direction(params["direction"])
                val duration = longVal(params["durationMs"], default = 400L)
                driver.swipe(origin, direction, duration)
                mapOf("ok" to true)
            }
            "driver/waitForAppToSettle" -> {
                val timeout = intOrNull(params["timeoutMs"])
                driver.waitForAppToSettle(null, null, timeout)
                mapOf("ok" to true)
            }
            "driver/contentDescriptor" -> {
                val excludeKeyboard = params["excludeKeyboardElements"] as? Boolean ?: false
                mapOf("root" to tree(driver.contentDescriptor(excludeKeyboard)))
            }

            "driver/takeScreenshot" -> {
                val compressed = params["compressed"] as? Boolean ?: false
                val buffer = Buffer()
                driver.takeScreenshot(buffer, compressed)
                val bytes = buffer.readByteArray()
                val tmpFile = Files.createTempFile("maestro_plugin_screenshot_", ".png").toFile()
                tmpFile.deleteOnExit()
                tmpFile.writeBytes(bytes)
                mapOf("path" to tmpFile.absolutePath, "compressed" to compressed)
            }

            else -> throw PluginProtocolException("Unknown host method '$method'")
        }
    }

    /**
     * Same shapes as YAML `swipe`: direction, start/end (pixels or `%`), or `from` + direction.
     */
    internal fun swipeCommandFromParams(params: Map<String, Any?>): SwipeCommand {
        val direction = params["direction"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            SwipeDirection.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: throw PluginProtocolException("Invalid swipe direction: $raw")
        }
        val start = params["start"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val end = params["end"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val duration = longVal(params["duration"] ?: params["durationMs"], default = 400L)
        val wait = intOrNull(params["waitToSettleTimeoutMs"])
        val optional = params["optional"] as? Boolean ?: false
        val label = params["label"]?.toString()
        val from = params["from"]
        val relativePoint = params["point"]?.toString()
            ?: (from as? Map<*, *>)?.get("point")?.toString()
        val selector = elementSelector(from)

        if ((start == null) != (end == null)) {
            throw PluginProtocolException("Provide both start and end")
        }
        if (direction != null && start != null) {
            throw PluginProtocolException("Do not mix direction with start/end")
        }

        return when {
            selector != null && direction != null -> SwipeCommand(
                direction = direction,
                elementSelector = selector,
                duration = duration,
                waitToSettleTimeoutMs = wait,
                relativePoint = relativePoint,
                label = label,
                optional = optional,
            )
            start != null && end != null && (start.contains("%") || end.contains("%")) -> SwipeCommand(
                startRelative = start,
                endRelative = end,
                duration = duration,
                waitToSettleTimeoutMs = wait,
                label = label,
                optional = optional,
            )
            start != null && end != null -> SwipeCommand(
                startPoint = parsePoint(start),
                endPoint = parsePoint(end),
                duration = duration,
                waitToSettleTimeoutMs = wait,
                label = label,
                optional = optional,
            )
            direction != null -> SwipeCommand(
                direction = direction,
                duration = duration,
                waitToSettleTimeoutMs = wait,
                label = label,
                optional = optional,
            )
            else -> throw PluginProtocolException("Need direction, start/end, or direction+from")
        }
    }

    /**
     * Same shapes as YAML `tapOn: <point>` / `tapOn: { point: ... }` where we only need:
     * - `point` in form "50%, 25%" (or "x, y" form if you ever want to extend this)
     */
    internal fun tapOnPointV2CommandFromParams(params: Map<String, Any?>): TapOnPointV2Command {
        val point = params["point"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw PluginProtocolException("tapOnPointV2 point is required")
        val retryIfNoChange = params["retryIfNoChange"] as? Boolean
        val longPress = params["longPress"] as? Boolean
        val wait = intOrNull(params["waitToSettleTimeoutMs"])
        val optional = params["optional"] as? Boolean ?: false
        val label = params["label"]?.toString()
        return TapOnPointV2Command(
            point = point,
            retryIfNoChange = retryIfNoChange,
            longPress = longPress,
            waitToSettleTimeoutMs = wait,
            label = label,
            optional = optional,
        )
    }

    private fun elementSelector(raw: Any?): ElementSelector? = when (raw) {
        null -> null
        is String -> raw.trim().takeIf { it.isNotEmpty() }?.let { ElementSelector(textRegex = it) }
        is Map<*, *> -> {
            val text = raw["text"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val id = raw["id"]?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            if (text == null && id == null) {
                throw PluginProtocolException("from must include text or id")
            }
            ElementSelector(textRegex = text, idRegex = id)
        }
        else -> throw PluginProtocolException("from must be a string or selector object")
    }

    private fun parsePoint(raw: String): Point {
        val parts = raw.split(",").map { it.trim() }
        if (parts.size != 2) {
            throw PluginProtocolException("coordinate must be \"x, y\", found: $raw")
        }
        val x = parts[0].toIntOrNull() ?: throw PluginProtocolException("Invalid x in $raw")
        val y = parts[1].toIntOrNull() ?: throw PluginProtocolException("Invalid y in $raw")
        return Point(x, y)
    }

    private fun tree(node: TreeNode): Map<String, Any?> = mapOf(
        "attributes" to node.attributes,
        "clickable" to node.clickable,
        "enabled" to node.enabled,
        "focused" to node.focused,
        "checked" to node.checked,
        "selected" to node.selected,
        "children" to node.children.map { tree(it) },
    )

    private fun point(raw: Any?, name: String): Point {
        val map = raw as? Map<*, *>
            ?: throw PluginProtocolException("driver/swipe $name must be {x, y}")
        return Point(intVal(map["x"], "$name.x"), intVal(map["y"], "$name.y"))
    }

    private fun direction(raw: Any?): SwipeDirection {
        val name = raw?.toString()?.trim()?.uppercase()
            ?: throw PluginProtocolException("direction is required")
        return SwipeDirection.entries.firstOrNull { it.name == name }
            ?: throw PluginProtocolException("Invalid swipe direction: $raw")
    }

    private fun longVal(raw: Any?, default: Long): Long = when (raw) {
        null -> default
        is Number -> raw.toLong()
        is String -> raw.trim().toLongOrNull() ?: default
        else -> default
    }

    private fun intVal(raw: Any?, name: String): Int = when (raw) {
        is Number -> raw.toInt()
        is String -> raw.trim().toIntOrNull()
            ?: throw PluginProtocolException("$name must be an int")
        else -> throw PluginProtocolException("$name must be an int")
    }

    private fun intOrNull(raw: Any?): Int? = when (raw) {
        null -> null
        is Number -> raw.toInt()
        is String -> raw.trim().toIntOrNull()
        else -> null
    }
}
