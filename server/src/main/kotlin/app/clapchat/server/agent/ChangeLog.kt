package app.clapchat.server.agent

import app.clapchat.server.Store
import app.clapchat.shared.api.ChangeActor
import app.clapchat.shared.api.ChangeEntry
import app.clapchat.shared.api.ChangesReply
import app.clapchat.shared.api.OpenTurn
import app.clapchat.shared.model.Limits
import app.clapchat.shared.model.newId
import kotlinx.serialization.builtins.ListSerializer
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories

/**
 * Who wrote each revision of a project (docs/AGENT-VISUALS.md §1.6): the app, the in-app agent under a
 * chat turn, or an outside MCP client, whose writes are folded into one turn per session until it pauses
 * for [Limits.AGENT_TURN_GAP_MS]. Kept per project, last [Limits.CHANGE_LOG_ENTRIES] writes.
 */
class ChangeLog(private val store: Store, dataDir: Path, private val clock: () -> Long = System::currentTimeMillis) {
    private val dir: Path = dataDir.resolve("agent").resolve("changes").also { it.createDirectories() }
    private val logs = ConcurrentHashMap<String, MutableList<ChangeEntry>>()

    /** Chat turns in progress: turn id → (project id, agent name). */
    private val chatTurns = ConcurrentHashMap<String, Pair<String, String>>()

    private class Anonymous(val turnId: String, var lastWrite: Long)
    /** Outside clients: session key → their current turn. */
    private val anonymous = ConcurrentHashMap<String, Anonymous>()

    /** Called, inside the write, for each entry of a chat turn: no write is missed by a slow reader. */
    private val listeners = ConcurrentHashMap<String, (ChangeEntry) -> Unit>()

    fun openChatTurn(turnId: String, projectId: String, agentName: String, onWrite: (ChangeEntry) -> Unit = {}) {
        listeners[turnId] = onWrite
        chatTurns[turnId] = projectId to agentName
    }

    /** The brain changed mid-turn (an automatic fallback): later writes carry the new name. */
    fun renameChatTurn(turnId: String, agentName: String) { chatTurns.computeIfPresent(turnId) { _, v -> v.first to agentName } }

    fun closeChatTurn(turnId: String) {
        chatTurns.remove(turnId)
        listeners.remove(turnId)
    }

    /** The project a chat turn may edit; null for a turn id the server did not start. */
    fun chatTurnProject(turnId: String): String? = chatTurns[turnId]?.first

    /**
     * The turn an MCP write belongs to: the chat turn named by the client, else the outside session's
     * current turn, renewed after a pause.
     */
    fun turnFor(turnHeader: String?, sessionKey: String): String {
        if (turnHeader != null) return turnHeader
        val now = clock()
        val a = anonymous.compute(sessionKey) { _, cur ->
            if (cur != null && now - cur.lastWrite < Limits.AGENT_TURN_GAP_MS) cur.also { it.lastWrite = now } else Anonymous("mcp-" + newId(), now)
        }!!
        return a.turnId
    }

    fun recordApp(projectId: String, revision: Long) = record(projectId, ChangeEntry(revision, ChangeActor.App, at = clock()))

    fun recordAgent(projectId: String, revision: Long, turnId: String, tool: String, summary: String? = null) {
        val name = chatTurns[turnId]?.second ?: "MCP client"
        record(projectId, ChangeEntry(revision, ChangeActor.Agent, agentName = name, turnId = turnId, tool = tool, summary = summary, at = clock()))
    }

    private fun record(projectId: String, e: ChangeEntry) {
        val list = log(projectId)
        val snapshot = synchronized(list) {
            list += e
            while (list.size > Limits.CHANGE_LOG_ENTRIES) list.removeAt(0)
            list.toList()
        }
        store.write(dir, projectId, snapshot, ListSerializer(ChangeEntry.serializer()))
        e.turnId?.let { listeners[it] }?.invoke(e)
    }

    fun since(projectId: String, revision: Long): ChangesReply {
        val list = log(projectId)
        val entries = synchronized(list) { list.filter { it.revision > revision } }
        return ChangesReply(entries, openTurn(projectId, entries.lastOrNull() ?: synchronized(list) { list.lastOrNull() }))
    }

    private fun openTurn(projectId: String, last: ChangeEntry?): OpenTurn? {
        chatTurns.entries.firstOrNull { it.value.first == projectId }?.let { return OpenTurn(it.key, it.value.second) }
        val now = clock()
        val turn = last?.takeIf { it.actor == ChangeActor.Agent && it.turnId != null } ?: return null
        val live = anonymous.values.any { it.turnId == turn.turnId && now - it.lastWrite < Limits.AGENT_TURN_GAP_MS }
        return if (live) OpenTurn(turn.turnId!!, turn.agentName) else null
    }

    private fun log(projectId: String): MutableList<ChangeEntry> = logs.computeIfAbsent(projectId) {
        (store.read(dir, projectId, ListSerializer(ChangeEntry.serializer())) ?: emptyList()).toMutableList()
    }
}
