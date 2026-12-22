package app.clapchat.app.ui

/** Handles UI tests use to find surfaces that have no text of their own (canvases, gesture areas). */
object TestTags {
    const val TIMELINE = "timeline"
    const val PREVIEW = "preview"
    /** The other clip of a crossfade, mixed over the one that plays. */
    const val CROSSFADE = "crossfade"
    const val TOOLS = "tools"
    const val PANEL = "panel"
    const val AGENT_CHIP = "agent-chip"
    const val VOICE_OVER = "voice-over"
    const val RECORD = "record"
    const val FROM_PHONE = "from-phone"
    const val STICKER_SEARCH = "sticker-search"
    const val FX_INTENSITY = "fx-intensity"
    const val STICKER_OPACITY = "sticker-opacity"
    /** Hold to see the clip's own file in the Stabilize and Remove background panels. */
    const val COMPARE = "compare"
    const val SPEED_GRAPH = "speed-graph"
    /** The picture with the box around the subject to hold still. */
    const val SUBJECT = "subject"
    /** Stops the server tool at work, from the line under the preview. */
    const val TOOL_STOP = "tool-stop"
    fun sticker(id: String) = "sticker-$id"
    fun stickerFamily(id: String) = "sticker-family-$id"
    fun effect(kind: String) = "effect-$kind"
    fun motion(direction: String, kind: String) = "motion-$direction-$kind"
    const val TOOL_ASK = "tool-ask"
    fun original(name: String) = "original-$name"
    fun originalAdd(name: String) = "original-add-$name"
    fun libraryRow(id: String) = "library-row-$id"
    fun libraryAdd(id: String) = "library-add-$id"
}
