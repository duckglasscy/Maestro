package maestro.orchestra.plugin

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.fasterxml.jackson.module.kotlin.convertValue
import com.fasterxml.jackson.module.kotlin.readValue

internal object PluginJson {
    val mapper: ObjectMapper = ObjectMapper()
        .registerModule(KotlinModule.Builder().build())
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    inline fun <reified T> decode(node: JsonNode): T = mapper.convertValue(node)

    inline fun <reified T> decode(json: String): T = mapper.readValue(json)

    fun encode(value: Any?): String = mapper.writeValueAsString(value)
}

internal fun JsonNode.toJavaValue(): Any? = when {
    isNull || isMissingNode -> null
    isTextual -> textValue()
    isBoolean -> booleanValue()
    isInt -> intValue()
    isLong -> longValue()
    isNumber -> if (canConvertToInt()) intValue() else if (canConvertToLong()) longValue() else doubleValue()
    isArray -> map { it.toJavaValue() }
    isObject -> fields().asSequence().associate { it.key to it.value.toJavaValue() }
    else -> null
}
