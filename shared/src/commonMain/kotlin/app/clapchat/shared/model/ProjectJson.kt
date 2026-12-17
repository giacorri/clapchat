package app.clapchat.shared.model

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The one JSON configuration used to read and write projects everywhere. */
object ProjectJson {
    val json: Json = Json {
        ignoreUnknownKeys = true // a newer writer may add fields; readers keep working
        encodeDefaults = true
        explicitNulls = false
        classDiscriminator = "type"
    }

    fun encode(p: Project): String = json.encodeToString(Project.serializer(), p)

    /** Reads any schema up to [Project.SCHEMA]; a newer schema is refused rather than half-read. */
    fun decode(text: String): Project {
        val tree = json.parseToJsonElement(text).jsonObject
        val schema = tree["schema"]?.jsonPrimitive?.int ?: 1
        if (schema > Project.SCHEMA) throw SerializationException("Project schema $schema is newer than this build (${Project.SCHEMA})")
        // Schemas 1 -> 2 -> 3 -> 4 -> 5 only added fields with defaults: the same reader fills them in. Schema 5
        // lets a sound row hold many sounds, so older one-sound tracks are packed into the rows they were drawn in.
        val read = json.decodeFromJsonElement(Project.serializer(), tree)
        return (if (schema < 5) TimelineOps.packSoundRows(read) else read).copy(schema = Project.SCHEMA)
    }
}
