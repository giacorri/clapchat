package app.clapchat.app

import app.clapchat.shared.api.AgentEvent
import app.clapchat.shared.api.AgentEvents
import app.clapchat.shared.api.AgentStatus
import app.clapchat.shared.api.ApiException
import app.clapchat.shared.api.ChatLine
import app.clapchat.shared.api.ChatRole
import app.clapchat.shared.api.ClapchatClient
import app.clapchat.shared.api.TurnState
import app.clapchat.shared.model.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChatUi(
    /** Null until the server answered once. */
    val status: AgentStatus? = null,
    val lines: List<ChatLine> = emptyList(),
    /** The agent's reply as it is written, while a turn runs. */
    val live: ChatLine? = null,
    /** The tool the agent is using right now (an MCP tool name). */
    val doing: String? = null,
    val busy: Boolean = false,
    /** The server is turning a voice message into words. */
    val listening: Boolean = false,
    /** A message the server refused, in its words; cleared by the next send. */
    val problem: String? = null,
    /** The server could not be reached. */
    val offline: Boolean = false,
)

/** One chat per project, kept for the process like the editor: closing the sheet does not stop a turn. */
object ChatSessions {
    private val chats = mutableMapOf<String, ChatModel>()

    /** Called from the UI thread only. */
    fun open(app: AppModel, projectId: String): ChatModel =
        chats.getOrPut(projectId) { ChatModel(app, projectId) }.also { it.app = app }

    /** Tests share one process: each starts without the chats of the last. */
    fun clear() = chats.clear()
}

/**
 * The chat with the server's agent. A turn streams its events; if the stream drops while the agent works
 * on the server, the chat polls until the agent's line is there.
 */
class ChatModel(internal var app: AppModel, val projectId: String) {
    private val scope = CoroutineScope(SupervisorJob() + app.dispatcher)
    private val _state = MutableStateFlow(ChatUi())
    val state: StateFlow<ChatUi> = _state
    private var job: Job? = null

    companion object {
        const val POLL_MS = 1_500L
        private const val LOCAL = "local-"
    }

    fun refresh() {
        if (_state.value.busy) return
        scope.launch { load() }
    }

    private suspend fun load(): Boolean {
        val c = app.client() ?: return false.also { offline() }
        return try {
            val chat = c.agentChat(projectId)
            _state.update { it.copy(status = chat.status, lines = chat.lines, offline = false) }
            if (chat.openTurnId != null && !_state.value.busy) follow(c)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            _state.update { it.copy(problem = e.error.message, offline = false) }; false
        } catch (e: Exception) {
            offline(); false
        }
    }

    fun send(text: String) {
        val message = text.trim()
        if (message.isEmpty() || _state.value.busy) return
        val local = ChatLine(LOCAL + newId(), ChatRole.User, message, 0)
        _state.update { it.copy(busy = true, problem = null, offline = false, lines = it.lines + local, live = null, doing = null) }
        startTurn(local.id) { c -> c.sendToAgent(projectId, message, ::onEvent) }
    }

    fun sendVoice(clip: VoiceClip) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, listening = true, problem = null, offline = false, live = null, doing = null) }
        startTurn(null) { c -> c.sendVoiceToAgent(projectId, clip.bytes, clip.mimeType, ::onEvent) }
    }

    fun stop() {
        val c = app.client() ?: return
        scope.launch { runCatching { c.stopAgent(projectId) } }
    }

    @kotlin.concurrent.Volatile private var turnStarted = false

    private fun startTurn(localId: String?, call: suspend (ClapchatClient) -> Unit) {
        turnStarted = false
        job = scope.launch {
            val c = app.client() ?: return@launch offline().also { drop(localId) }
            try {
                call(c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                drop(localId)
                _state.update { it.copy(busy = false, listening = false, problem = e.error.message) }
            } catch (e: Exception) {
                // Before the turn started nothing happened; after, the agent goes on on the server.
                if (!turnStarted) { drop(localId); offline() } else follow(c)
            }
        }
    }

    private fun onEvent(e: AgentEvent) {
        _state.update { s ->
            when (e.type) {
                AgentEvents.HEARD -> s.copy(listening = false)
                AgentEvents.TURN -> {
                    turnStarted = true
                    val user = e.line ?: return@update s
                    val lines = s.lines.filterNot { it.id.startsWith(LOCAL) } + user
                    s.copy(lines = lines, listening = false, live = ChatLine("live", ChatRole.Agent, "", 0, e.turnId, TurnState.Running))
                }
                AgentEvents.TEXT -> s.copy(live = s.live?.let { it.copy(text = it.text + (e.text ?: "")) })
                AgentEvents.TOOL -> s.copy(doing = e.tool)
                AgentEvents.EDIT -> s.copy(live = s.live?.let { it.copy(edits = it.edits + 1) })
                AgentEvents.DONE, AgentEvents.ERROR -> {
                    val line = e.line ?: return@update s.copy(busy = false, live = null, doing = null)
                    s.copy(lines = s.lines + line, live = null, doing = null, busy = false, listening = false)
                }
                else -> s
            }
        }
    }

    /** The stream is gone but a turn is running on the server: poll until its line is there. */
    private suspend fun follow(c: ClapchatClient) {
        _state.update { it.copy(busy = true, listening = false) }
        while (true) {
            val chat = runCatching { c.agentChat(projectId) }.getOrNull()
            if (chat != null) {
                _state.update { it.copy(status = chat.status, lines = chat.lines, offline = false) }
                if (chat.openTurnId == null) break
            } else _state.update { it.copy(offline = true) }
            delay(POLL_MS)
        }
        _state.update { it.copy(busy = false, live = null, doing = null) }
    }

    private fun drop(localId: String?) {
        if (localId != null) _state.update { s -> s.copy(lines = s.lines.filterNot { it.id == localId }) }
    }

    private fun offline() = _state.update { it.copy(offline = true, busy = false, listening = false) }
}
