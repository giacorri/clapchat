package app.clapchat.app.ui

/** Handles UI tests use to find surfaces that have no text of their own (canvases, gesture areas). */
object TestTags {
    const val TIMELINE = "timeline"
    const val PREVIEW = "preview"
    const val TOOLS = "tools"
    const val PANEL = "panel"
    const val AGENT_CHIP = "agent-chip"
    const val VOICE_OVER = "voice-over"
    const val RECORD = "record"
    const val FROM_PHONE = "from-phone"
    fun libraryRow(id: String) = "library-row-$id"
    fun libraryAdd(id: String) = "library-add-$id"
}
