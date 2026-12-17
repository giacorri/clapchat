package app.clapchat.server.agent

import app.clapchat.server.ApiFailure
import app.clapchat.server.Store
import app.clapchat.shared.api.AgentChat
import app.clapchat.shared.api.AgentEvent
import app.clapchat.shared.api.AgentEvents
import app.clapchat.shared.api.AgentStatus
import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.ChatLine
import app.clapchat.shared.api.ChatRole
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.TurnState
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories

/**
 * The in-app agent: one turn at a time per project. A turn runs the [Brain] in the background (it goes on
 * if the phone drops the stream), tags its writes with the turn id through [ChangeLog], and ends with the
 * agent's line in the chat, kept on disk with the project's last [KEEP_LINES] lines.
 */
class AgentService(
    private val store: Store,
    private val changes: ChangeLog,
    private val config: AgentConfig,
    dataDir: Path,
    /** In order of preference; the first one that can run is used unless the config names one. */
    private val brains: List<Brain>,
    private val voice: Voice? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val KEEP_LINES = 100
        /** Status checks start processes: a ready brain is checked again after this long, a missing one sooner. */
        const val READY_CACHE_MS = 5 * 60_000L
        const val MISSING_CACHE_MS = 20_000L
        /** A brain that failed a turn before doing anything (no credits, expired login) is skipped this long. */
        const val SICK_MS = 10 * 60_000L
        const val SETUP = "On the server machine, log in once with `codex login` or `claude` (then /login), or set ANTHROPIC_API_KEY. See docs/SERVER.md."
    }

    private val log = LoggerFactory.getLogger(AgentService::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val chatDir: Path = dataDir.resolve("agent").resolve("chats").also { it.createDirectories() }
    private val chatLock = Mutex()

    class Running(val turnId: String, val projectId: String, internal val events: MutableSharedFlow<AgentEvent>) {
        internal lateinit var job: Job
    }

    private val running = ConcurrentHashMap<String, Running>()

    private class Picked(val brain: Brain?, val status: AgentStatus, val at: Long)
    @Volatile private var picked: Picked? = null
    private val pickLock = Mutex()
    /** Brains that just failed a turn without doing anything, until when, and why. */
    private val sick = ConcurrentHashMap<String, Pair<Long, String>>()

    private fun sickReason(b: Brain): String? = sick[b.kind]?.takeIf { it.first > clock() }?.second

    /** The brain to use and the status the app shows. */
    suspend fun pick(fresh: Boolean = false): Pair<Brain?, AgentStatus> = pickLock.withLock {
        val now = clock()
        picked?.takeIf { !fresh && now - it.at < (if (it.brain != null) READY_CACHE_MS else MISSING_CACHE_MS) }?.let { return@withLock it.brain to it.status.withVoice() }
        val p = choose()
        picked = Picked(p.first, p.second, now)
        p.first to p.second.withVoice()
    }

    private fun AgentStatus.withVoice() = copy(voice = this@AgentService.voice?.available() == true)

    private suspend fun choose(): Pair<Brain?, AgentStatus> {
        val wanted = config.brain
        if (wanted == "off") return null to AgentStatus(null, false, "The agent is switched off on this server.")
        if (wanted != null) {
            val b = brains.firstOrNull { it.kind == wanted } ?: return null to AgentStatus(null, false, "The server asks for agent \"$wanted\", which it does not know. $SETUP")
            val why = b.check()
            return if (why == null) b to AgentStatus(b.kind, true, ready(b)) else null to AgentStatus(b.kind, false, "$why. $SETUP")
        }
        val reasons = mutableListOf<String>()
        for (b in brains) {
            val why = sickReason(b) ?: b.check() ?: return b to AgentStatus(b.kind, true, ready(b))
            reasons += "${b.label}: $why"
        }
        log.info("No agent brain can run: {}", reasons.joinToString("; "))
        return null to AgentStatus(null, false, "No agent is set up on the server yet. $SETUP")
    }

    private fun ready(b: Brain) = "${b.label} edits for you on the server."

    /** Marks [failed] as sick and returns the next brain that can run, if any. */
    private suspend fun fallback(failed: Brain, e: BrainFailure): Brain? {
        log.warn("{} failed before doing anything, trying the next brain: {}", failed.label, e.message)
        sick[failed.kind] = (clock() + SICK_MS) to (e.message ?: "failed")
        picked = null
        return pick().first?.takeIf { it !== failed }
    }

    suspend fun chat(projectId: String): AgentChat =
        AgentChat(pick().second, lines(projectId), running[projectId]?.turnId)

    /** Starts a turn; fails at once (no turn) when the message is empty, the agent is busy or none is set up. */
    suspend fun start(projectId: String, text: String, heard: Boolean = false): Running {
        val message = text.trim()
        if (message.isEmpty()) throw ApiFailure(400, ApiError(ErrorCodes.BAD_REQUEST, if (heard) "Nothing was heard. Hold the button and speak." else "Write a message first."))
        if (message.length > Limits.AGENT_MESSAGE_CHARS) throw ApiFailure(400, ApiError(ErrorCodes.BAD_REQUEST, "That message is too long: keep it under ${Limits.AGENT_MESSAGE_CHARS} characters."))
        val project = store.project(projectId) ?: throw ApiFailure(404, ApiError(ErrorCodes.NOT_FOUND, "Project not found"))
        val (brain, status) = pick()
        if (brain == null) throw ApiFailure(503, ApiError(ErrorCodes.AGENT_UNAVAILABLE, status.detail))

        val turnId = newId()
        val events = MutableSharedFlow<AgentEvent>(replay = Int.MAX_VALUE)
        val r = Running(turnId, projectId, events)
        if (running.putIfAbsent(projectId, r) != null) throw ApiFailure(409, ApiError(ErrorCodes.AGENT_BUSY, "The agent is still working on your last message."))

        val history = lines(projectId)
        val userLine = ChatLine(newId(), ChatRole.User, message, clock(), turnId)
        append(projectId, userLine)
        val edits = java.util.concurrent.atomic.AtomicInteger()
        changes.openChatTurn(turnId, projectId, brain.label) { e ->
            edits.incrementAndGet()
            events.tryEmit(AgentEvent(AgentEvents.EDIT, turnId, revision = e.revision, tool = e.tool))
        }
        if (heard) events.tryEmit(AgentEvent(AgentEvents.HEARD, turnId, text = message))
        events.tryEmit(AgentEvent(AgentEvents.TURN, turnId, line = userLine))

        r.job = scope.launch(start = CoroutineStart.LAZY) {
            val reply = StringBuilder()
            var state = TurnState.Done
            var error: String? = null
            try {
                withTimeout(config.timeoutSeconds * 1000) {
                    var current: Brain = brain
                    while (true) {
                        val final = try {
                            current.run(Turn(projectId, project.name, turnId, message, history)) { ev ->
                                when (ev) {
                                    is BrainEvent.Text -> { reply.append(ev.delta); events.emit(AgentEvent(AgentEvents.TEXT, turnId, text = ev.delta)) }
                                    is BrainEvent.Tool -> events.emit(AgentEvent(AgentEvents.TOOL, turnId, tool = ev.name))
                                }
                            }
                        } catch (e: BrainFailure) {
                            // Chosen automatically and failed before doing anything: the next brain takes the same turn.
                            val next = if (config.brain == null && edits.get() == 0 && reply.isEmpty()) fallback(current, e) else null
                            current = next ?: throw e
                            changes.renameChatTurn(turnId, current.label)
                            continue
                        }
                        // A brain that streams nothing still has its final reply.
                        if (reply.isEmpty() && final.isNotBlank()) { reply.append(final); events.emit(AgentEvent(AgentEvents.TEXT, turnId, text = final)) }
                        break
                    }
                }
            } catch (e: TimeoutCancellationException) {
                state = TurnState.Failed; error = "The agent took longer than ${config.timeoutSeconds} s and was stopped"
            } catch (e: CancellationException) {
                state = TurnState.Stopped; error = "Stopped"
            } catch (e: BrainFailure) {
                state = TurnState.Failed; error = e.message
            } catch (e: Exception) {
                log.error("Agent turn failed", e)
                state = TurnState.Failed; error = "The agent failed: ${e.message}"
            } finally {
                withContext(NonCancellable) {
                    changes.closeChatTurn(turnId)
                    val n = edits.get()
                    if (state != TurnState.Done && n > 0) error = "Stopped after $n ${if (n == 1) "change" else "changes"}: $error"
                    val line = ChatLine(newId(), ChatRole.Agent, reply.toString().trim(), clock(), turnId, state, n, error)
                    append(projectId, line)
                    running.remove(projectId, r)
                    events.emit(
                        if (state == TurnState.Done) AgentEvent(AgentEvents.DONE, turnId, line = line)
                        else AgentEvent(AgentEvents.ERROR, turnId, line = line, error = ApiError(ErrorCodes.AGENT_FAILED, error ?: "Stopped")),
                    )
                    if (state == TurnState.Failed) picked = null
                }
            }
        }
        r.job.start()
        return r
    }

    /** Voice: what the server heard becomes the message. */
    suspend fun startVoice(projectId: String, audio: ByteArray, ext: String): Running {
        val v = voice?.takeIf { it.available() } ?: throw ApiFailure(503, ApiError(ErrorCodes.TOOL_UNAVAILABLE, "Speech recognition is not installed on the server. Type your message instead."))
        if (store.project(projectId) == null) throw ApiFailure(404, ApiError(ErrorCodes.NOT_FOUND, "Project not found"))
        if (running.containsKey(projectId)) throw ApiFailure(409, ApiError(ErrorCodes.AGENT_BUSY, "The agent is still working on your last message."))
        return start(projectId, v.transcribe(audio, ext), heard = true)
    }

    /** The turn's events from its start; the flow ends after [AgentEvents.DONE] or [AgentEvents.ERROR]. */
    fun events(r: Running): Flow<AgentEvent> = r.events.transformWhile { emit(it); it.type != AgentEvents.DONE && it.type != AgentEvents.ERROR }

    fun stop(projectId: String): Boolean = running[projectId]?.job?.let { it.cancel(); true } ?: false

    fun lines(projectId: String): List<ChatLine> = store.read(chatDir, projectId, ListSerializer(ChatLine.serializer())) ?: emptyList()

    private suspend fun append(projectId: String, line: ChatLine) = chatLock.withLock {
        store.write(chatDir, projectId, (lines(projectId) + line).takeLast(KEEP_LINES), ListSerializer(ChatLine.serializer()))
    }
}
