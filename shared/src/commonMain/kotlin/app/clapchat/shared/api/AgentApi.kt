package app.clapchat.shared.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A message to the agent: what the user typed. */
@Serializable
data class AgentMessage(val text: String)

/** Which brain the server runs for the in-app agent, and whether it can answer now. */
@Serializable
data class AgentStatus(
    /** "codex", "claude", "api", or null when none is set up. */
    val brain: String? = null,
    val ready: Boolean = false,
    /** Plain words for the user: what runs, or how to set one up. */
    val detail: String = "",
    /** True when the server can turn speech into a message. */
    val voice: Boolean = false,
)

@Serializable
enum class ChatRole { @SerialName("user") User, @SerialName("agent") Agent }

@Serializable
enum class TurnState { @SerialName("running") Running, @SerialName("done") Done, @SerialName("stopped") Stopped, @SerialName("failed") Failed }

/** One line of the chat. An agent line belongs to a turn: the edits it made carry the same [turnId]. */
@Serializable
data class ChatLine(
    val id: String,
    val role: ChatRole,
    val text: String,
    val at: Long,
    val turnId: String? = null,
    val state: TurnState? = null,
    /** Project writes the turn made. */
    val edits: Int = 0,
    /** Why a turn stopped early, as the server says it. */
    val error: String? = null,
)

/** The chat of one project as the server keeps it. */
@Serializable
data class AgentChat(val status: AgentStatus, val lines: List<ChatLine> = emptyList(), val openTurnId: String? = null)

/**
 * One server-sent event of a turn (`data:` lines of `text/event-stream`). [type] is one of [AgentEvents];
 * the stream ends after [AgentEvents.DONE] or [AgentEvents.ERROR].
 */
@Serializable
data class AgentEvent(
    val type: String,
    val turnId: String,
    /** [AgentEvents.TEXT]: the next piece of the agent's reply. [AgentEvents.HEARD]: what the server heard. */
    val text: String? = null,
    /** [AgentEvents.EDIT]: the project revision this write made. */
    val revision: Long? = null,
    /** [AgentEvents.EDIT]: the MCP tool that wrote; [AgentEvents.TOOL]: the tool the agent is calling. */
    val tool: String? = null,
    /** [AgentEvents.TURN]: the user's line; [AgentEvents.DONE] and [AgentEvents.ERROR]: the agent's final line. */
    val line: ChatLine? = null,
    val error: ApiError? = null,
)

object AgentEvents {
    const val TURN = "turn"
    const val HEARD = "heard"
    const val TEXT = "text"
    const val TOOL = "tool"
    const val EDIT = "edit"
    const val DONE = "done"
    const val ERROR = "error"
}

@Serializable
enum class ChangeActor { @SerialName("app") App, @SerialName("agent") Agent }

/** One write to a project, kept by the server so the app can name and group what changed. */
@Serializable
data class ChangeEntry(
    val revision: Long,
    val actor: ChangeActor,
    val agentName: String? = null,
    val turnId: String? = null,
    /** The MCP tool name, e.g. `trim_clip`. */
    val tool: String? = null,
    val summary: String? = null,
    val at: Long = 0,
)

@Serializable
data class OpenTurn(val turnId: String, val agentName: String? = null)

/** Reply of [ApiPaths.projectChanges]: writes after the asked revision, and the agent turn still open, if any. */
@Serializable
data class ChangesReply(val entries: List<ChangeEntry> = emptyList(), val openTurn: OpenTurn? = null)
