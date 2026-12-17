package app.clapchat.server.agent

import app.clapchat.server.Config
import app.clapchat.server.tools.AiHelper
import app.clapchat.server.tools.Proc
import app.clapchat.server.tools.ToolService
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.model.newId
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes

/** Speech to text for voice messages, with the same Whisper helper the captions use. */
open class Voice(private val config: Config, private val tools: ToolService?) {
    private val proc by lazy { Proc(config.tools) }
    private val ai by lazy { AiHelper(config.tools, proc, config.ffmpeg, config.dataDir.resolve("bin")) }
    private val work: Path = config.dataDir.resolve("agent").resolve("voice")

    /** True once the speech helper passed its startup check. */
    open fun available(): Boolean = tools?.available()?.contains(ToolKind.Captions) == true

    /** The words in [audio] (any format ffmpeg reads), or an empty string for silence. */
    open suspend fun transcribe(audio: ByteArray, ext: String): String {
        val dir = work.resolve(newId()).createDirectories()
        try {
            val input = dir.resolve("in.$ext").also { it.writeBytes(audio) }
            val wav = dir.resolve("speech.wav")
            proc.run(listOf(config.ffmpeg, "-y", "-v", "error", "-i", input.toString(), "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", wav.toString()),
                timeoutS = 60, failure = "The server could not read the recording")
            return ai.transcribe(listOf(wav), null, fillers = false) {}.firstOrNull()?.words.orEmpty().joinToString(" ") { it.text }.trim()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
