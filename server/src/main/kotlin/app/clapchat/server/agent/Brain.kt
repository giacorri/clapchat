package app.clapchat.server.agent

import app.clapchat.shared.api.ChatLine
import app.clapchat.shared.api.ChatRole

/** One chat turn handed to a brain. */
data class Turn(
    val projectId: String,
    val projectName: String,
    val turnId: String,
    val message: String,
    /** Earlier lines of the chat, oldest first, for context: each brain run starts fresh. */
    val history: List<ChatLine> = emptyList(),
)

sealed interface BrainEvent {
    /** The next piece of the reply the user reads. */
    data class Text(val delta: String) : BrainEvent
    /** The brain is calling a Clapchat tool (name without any server prefix). */
    data class Tool(val name: String) : BrainEvent
}

/** The brain stopped without a reply; [message] is shown to the user as is. */
class BrainFailure(message: String) : Exception(message)

/** What thinks for the in-app agent. It edits only through Clapchat's MCP tools, with the turn's id on every call. */
interface Brain {
    /** "codex", "claude" or "api". */
    val kind: String
    /** Plain name for the user. */
    val label: String

    /** Null when the brain can run now; otherwise why not, in plain words. */
    suspend fun check(): String?

    /** Runs [turn], streaming [emit]; returns the final reply. Cancelling stops it. */
    suspend fun run(turn: Turn, emit: suspend (BrainEvent) -> Unit): String
}

/** The words every brain gets. Short: the tool descriptions carry the details. */
object AgentPrompt {
    const val HISTORY_LINES = 8

    fun system(turn: Turn): String = """
        You are the video editor inside Clapchat, a phone app. The user talks to you from the app's chat while looking at the project "${turn.projectName}" (projectId "${turn.projectId}").
        You change the project only with the clapchat tools. Call read_timeline first, then edit. Every edit is saved at once and appears on the user's phone; the user can undo your whole turn, so do ordinary edits without asking.
        Times are in seconds. Edit only this project. You have no files, shell or web: do not look for them.
        If a request is unclear or the tools cannot do it, say so in one sentence and suggest what you can do.
        Reply in the user's language, in one or two short plain sentences that say what you changed.
    """.trimIndent()

    fun user(turn: Turn): String {
        val earlier = turn.history.takeLast(HISTORY_LINES).filter { it.text.isNotBlank() }
        if (earlier.isEmpty()) return turn.message
        val lines = earlier.joinToString("\n") { (if (it.role == ChatRole.User) "User: " else "You: ") + it.text.replace('\n', ' ') }
        return "Earlier in this chat:\n$lines\n\nThe user now says:\n${turn.message}"
    }
}
