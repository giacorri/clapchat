package app.clapchat.shared.model

/**
 * Undo/redo over immutable project snapshots. A continuous gesture (a drag, a slider) passes the same
 * [coalesceKey] on every step so it undoes as one action.
 */
class History(private val limit: Int = 200) {
    private val past = ArrayDeque<Project>()
    private val future = ArrayDeque<Project>()
    private var lastKey: String? = null

    val canUndo: Boolean get() = past.isNotEmpty()
    val canRedo: Boolean get() = future.isNotEmpty()

    /** Records [before] as the state to return to; call it with the state *before* an edit. */
    fun record(before: Project, coalesceKey: String? = null) {
        if (coalesceKey != null && coalesceKey == lastKey && past.isNotEmpty()) {
            future.clear()
            return
        }
        past.addLast(before)
        if (past.size > limit) past.removeFirst()
        future.clear()
        lastKey = coalesceKey
    }

    /**
     * The step before [current]. It keeps [current]'s revision: the snapshot's own revision is older
     * than the server's, and saving with it would be refused as a conflict.
     */
    fun undo(current: Project): Project? {
        val prev = past.removeLastOrNull() ?: return null
        future.addLast(current)
        lastKey = null
        return prev.copy(revision = current.revision)
    }

    fun redo(current: Project): Project? {
        val next = future.removeLastOrNull() ?: return null
        past.addLast(current)
        lastKey = null
        return next.copy(revision = current.revision)
    }

    /** Ends a coalesced gesture, so the next edit is a separate undo step. */
    fun seal() { lastKey = null }

    fun clear() { past.clear(); future.clear(); lastKey = null }
}
