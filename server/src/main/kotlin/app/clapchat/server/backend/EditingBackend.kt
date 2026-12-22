package app.clapchat.server.backend

import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.BackendStatus
import app.clapchat.shared.api.ExportRequest
import app.clapchat.shared.model.Project
import java.nio.file.Path

/**
 * An asset the backend needs, with the path of its original as this server sees it. A [linked] original stays on a disk of
 * its own that the backend may not see, and can be very large.
 */
data class RenderAsset(val asset: Asset, val original: Path, val ext: String, val linked: Boolean = false)

data class RenderRequest(
    val project: Project,
    val assets: Map<String, RenderAsset>,
    val shortSide: Int,
    val fps: Int,
    /** Video bitrate in bits per second, or null for the backend's default. */
    val videoBitrate: Long? = null,
    /** Where the finished MP4 must end up. */
    val output: Path,
    val hadSpeedCurves: Boolean = false,
) {
    companion object {
        /**
         * Key in [assets] of the audio-only copy of video [assetId], there when a sound on the timeline plays
         * from a video (audio taken out of a clip). Its file sits next to the original, named after the key.
         */
        fun audioKey(assetId: String) = "$assetId.audio"
    }
}

data class RenderProgress(val fraction: Double, val message: String)

data class RenderResult(val warnings: List<String> = emptyList())

/** A failure with a stable [code] (see ErrorCodes) and a message that says what to do. */
class BackendException(val code: String, message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The editing engine that turns a project into a video. The app never talks to it: this interface is
 * the one place that changes when a backend's API changes.
 */
interface EditingBackend {
    val kind: String
    val maxExportShortSide: Int get() = ExportRequest.DEFAULT_SHORT_SIDE

    suspend fun status(): BackendStatus

    /**
     * Renders [request] to [RenderRequest.output]. Cancelling the calling coroutine cancels the export:
     * the backend must stop its own render too, not only stop waiting for it.
     */
    suspend fun render(request: RenderRequest, progress: suspend (RenderProgress) -> Unit): RenderResult
}

/** Used when no backend is configured: everything but export works. */
class NoBackend : EditingBackend {
    override val kind = "none"
    override suspend fun status() = BackendStatus(kind, false, "No editing backend configured: exports are disabled")
    override suspend fun render(request: RenderRequest, progress: suspend (RenderProgress) -> Unit): RenderResult =
        throw BackendException(app.clapchat.shared.api.ErrorCodes.BACKEND_UNAVAILABLE, "This server has no editing backend. Set CLAPCHAT_BACKEND and restart it.")
}
