package app.clapchat.shared.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Writes effects as `{"type": "...", ...}` and reads unknown types back as [UnknownEffect]. */
object EffectSerializer : KSerializer<Effect> {
    private val known: Map<String, KSerializer<out Effect>> = mapOf(
        "fade" to FadeEffect.serializer(),
        "color" to ColorEffect.serializer(),
        "filter" to FilterEffect.serializer(),
        "audio-fade" to AudioFadeEffect.serializer(),
    )

    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun deserialize(decoder: Decoder): Effect {
        val json = decoder as? JsonDecoder ?: throw SerializationException("Effects are JSON only")
        val obj = json.decodeJsonElement().jsonObject
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: throw SerializationException("Effect without type")
        val serializer = known[type] ?: return UnknownEffect(type, obj)
        return json.json.decodeFromJsonElement(serializer, JsonObject(obj - "type"))
    }

    override fun serialize(encoder: Encoder, value: Effect) {
        val json = encoder as? JsonEncoder ?: throw SerializationException("Effects are JSON only")
        val element = when (value) {
            is UnknownEffect -> value.raw
            is FadeEffect -> tagged("fade", json.json.encodeToJsonElement(FadeEffect.serializer(), value).jsonObject)
            is ColorEffect -> tagged("color", json.json.encodeToJsonElement(ColorEffect.serializer(), value).jsonObject)
            is FilterEffect -> tagged("filter", json.json.encodeToJsonElement(FilterEffect.serializer(), value).jsonObject)
            is AudioFadeEffect -> tagged("audio-fade", json.json.encodeToJsonElement(AudioFadeEffect.serializer(), value).jsonObject)
        }
        json.encodeJsonElement(element)
    }

    private fun tagged(type: String, body: JsonObject) = JsonObject(mapOf("type" to JsonPrimitive(type)) + body)
}
