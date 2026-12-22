package app.clapchat.server.tools

import app.clapchat.server.ApiFailure
import app.clapchat.server.AssetRecord
import app.clapchat.server.AssetService
import app.clapchat.server.Config
import app.clapchat.server.Media
import app.clapchat.server.Store
import app.clapchat.server.badRequest
import app.clapchat.server.originalOffline
import app.clapchat.shared.api.ApiError
import app.clapchat.shared.api.Asset
import app.clapchat.shared.api.AssetState
import app.clapchat.shared.api.ErrorCodes
import app.clapchat.shared.api.ToolEstimate
import app.clapchat.shared.api.ToolJob
import app.clapchat.shared.api.ToolRequest
import app.clapchat.shared.api.ToolResult
import app.clapchat.shared.api.ToolState
import app.clapchat.shared.model.AnimatedProperty
import app.clapchat.shared.model.AssetOrigin
import app.clapchat.shared.model.AssetRef
import app.clapchat.shared.model.Clip
import app.clapchat.shared.model.Crop
import app.clapchat.shared.model.Keyframe
import app.clapchat.shared.model.MediaKind
import app.clapchat.shared.model.Project
import app.clapchat.shared.model.SourceRange
import app.clapchat.shared.model.TimelineOps
import app.clapchat.shared.model.ToolKind
import app.clapchat.shared.model.Word
import app.clapchat.shared.model.newId
import app.clapchat.shared.model.Backdrop
import app.clapchat.shared.model.Keep
import app.clapchat.shared.model.OverlayItem
import app.clapchat.shared.model.PictureFix
import app.clapchat.shared.model.PictureFixes
import app.clapchat.shared.model.StabilizeLevel
import app.clapchat.shared.model.Subject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Server tools: jobs that read a project and its media and return a [ToolResult] for the app to apply
 * as one undoable edit. The project is never changed here. Jobs run one at a time and are kept as
 * JSON in the data folder; a job interrupted by a restart is failed.
 */
class ToolService(private val config: Config, private val store: Store, private val assets: AssetService) {
    private val log = LoggerFactory.getLogger(ToolService::class.java)
    private val cfg = config.tools
    private val proc = Proc(cfg)
    private val video = VideoTools(cfg, proc, config.ffmpeg, config.ffprobe)
    private val ai = AiHelper(cfg, proc, config.ffmpeg, config.dataDir.resolve("bin"))
    private val workRoot: Path = config.dataDir.resolve("work")
    private val costs = ToolCosts(config.dataDir.resolve("tool-costs.json"), config.dataDir, store.mediaDir, config.diskReserveBytes)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<String>(Channel.UNLIMITED)
    private val checked = CompletableDeferred<AiCheck>()

    @Volatile private var aiStatus: AiCheck? = null
    private val stabilizeFfmpeg = cfg.stabilizeFfmpeg ?: config.ffmpeg
    private val vidstabChecked = CompletableDeferred<Boolean>()
    @Volatile private var vidstab: Boolean? = null
    /** The job being worked on now, to stop it on request. */
    private var running: Pair<String, Job>? = null
    private val runningLock = Any()
    private val unusedFile: Path = config.dataDir.resolve("unused-fixes.json")

    init {
        store.tools().filter { it.state == ToolState.Queued || it.state == ToolState.Running }.forEach {
            store.saveTool(it.copy(state = ToolState.Failed, error = ApiError(ErrorCodes.INTERNAL, "The server restarted while this was running. Try again.")))
        }
        workRoot.toFile().deleteRecursively()
        scope.launch { ai.check().also { aiStatus = it; checked.complete(it) } }
        scope.launch {
            video.hasVidstab(stabilizeFfmpeg).also {
                vidstab = it; vidstabChecked.complete(it)
                if (!it) log.info("Stabilize is off: {} has no vid.stab (set CLAPCHAT_STABILIZE_FFMPEG, see docs/SERVER.md)", stabilizeFfmpeg)
            }
        }
        scope.launch {
            for (id in queue) {
                val job = scope.launch { run(id) }
                synchronized(runningLock) { running = id to job }
                job.join()
                synchronized(runningLock) { running = null }
                runCatching { sweepFixes() }.onFailure { log.warn("Could not clear unused fixed files", it) }
            }
        }
        scope.launch {
            while (true) {
                delay(SWEEP_EVERY_MS)
                runCatching { sweepFixes() }.onFailure { log.warn("Could not clear unused fixed files", it) }
            }
        }
    }

    /** Result of the Python helper's startup check, waiting for it if it is still running. */
    suspend fun aiCheck(): AiCheck = checked.await()

    /** Tools that work now: the ffmpeg ones always, speech and tracking once the Python helper passed its check. */
    fun available(): List<ToolKind> {
        val s = aiStatus
        return ToolKind.entries.filter {
            when (it) {
                ToolKind.Captions -> s?.whisper == true
                ToolKind.Reframe -> s?.matte == true
                ToolKind.Stabilize -> vidstab == true
                ToolKind.RemoveBackground -> s?.matte == true
                else -> true
            }
        }
    }

    /** True when Stabilize can hold a picked subject still: that needs the Python helper's OpenCV. */
    fun holdsSubject(): Boolean = aiStatus?.opencv == true

    /** True when Remove background can keep what stands still: that needs OpenCV too, and no model. */
    fun keepsStill(): Boolean = aiStatus?.opencv == true

    /** Checks [req] against [project] and queues it; anything wrong with the request fails here, before a job exists. */
    suspend fun start(project: Project, req: ToolRequest): ToolJob {
        val needsWhisper = req.tool == ToolKind.Captions || (req.tool == ToolKind.CutSilences && req.fillers)
        if (needsWhisper || req.tool == ToolKind.Reframe) {
            val s = withTimeoutOrNull(120_000) { aiCheck() }
            if (needsWhisper && s?.whisper != true) throw unavailable("Speech recognition is not installed on the server (faster-whisper). See docs/SERVER.md.")
            if (req.tool == ToolKind.Reframe && s?.matte != true) throw unavailable("Subject tracking is not installed on the server (OpenCV and onnxruntime). See docs/SERVER.md.")
        }
        if (req.tool in PictureFixes.TOOLS) {
            val fix = req.fix?.normalized() ?: throw badRequest("Say which fix to make")
            if (fix.stabilize == StabilizeLevel.Subject) {
                if (withTimeoutOrNull(120_000) { aiCheck() }?.opencv != true)
                    throw unavailable("Holding a subject still is not installed on the server (OpenCV). See docs/SERVER.md.")
            } else if (fix.stabilize != StabilizeLevel.Off && withTimeoutOrNull(30_000) { vidstabChecked.await() } != true)
                throw unavailable("Stabilize needs an ffmpeg with vid.stab on the server. See docs/SERVER.md.")
            if (fix.backdrop != Backdrop.Original) {
                val s = withTimeoutOrNull(120_000) { aiCheck() }
                if (fix.keep == Keep.Still && s?.opencv != true) throw unavailable("Keeping what stands still is not installed on the server (OpenCV). See docs/SERVER.md.")
                if (fix.keep == Keep.Person && s?.matte != true) throw unavailable("Background removal is not installed on the server (onnxruntime). See docs/SERVER.md.")
            }
        }
        costs.check(steps(project, req))
        val job = ToolJob(id = newId(), projectId = project.id, request = req, state = ToolState.Queued, message = "Waiting to start", createdAt = System.currentTimeMillis())
        store.saveTool(job)
        queue.trySend(job.id)
        return job
    }

    /** How long [req] would take and whether the disk holds it; anything else wrong with it is thrown as [start] would. */
    suspend fun estimate(project: Project, req: ToolRequest): ToolEstimate = costs.estimate(steps(project, req))

    /** The steps of [req] that take time and space; none for a tool that is done in a moment or leaves no file. */
    private suspend fun steps(project: Project, req: ToolRequest): List<ToolStep> {
        val targets = plan(project, req)
        val t = targets.firstOrNull()
        suspend fun fps(r: AssetRecord) = try { video.info(store.original(r)).fps } catch (_: ToolException) { 30.0 }
        suspend fun units(r: AssetRecord, us: Long, w: Int = r.asset.width, h: Int = r.asset.height) = w.toDouble() * h / 1e6 * us / 1e6 * fps(r)
        return when (req.tool) {
            ToolKind.Reverse -> if (t!!.origin?.tool == ToolKind.Reverse || made(AssetOrigin(t.record.asset.id, ToolKind.Reverse, t.inUs, t.outUs)) != null) emptyList()
                else listOf(ToolStep(ToolCosts.REVERSE, units(t.record, t.lenUs), copies = 1))
            ToolKind.SlowMotion -> {
                val factor = req.factor!!.toInt()
                val a = t!!.record.asset
                if (made(AssetOrigin(a.id, ToolKind.SlowMotion, t.inUs, t.outUs, factor.toDouble())) != null) emptyList() else listOf(ToolStep(if (cfg.rifeBin != null) ToolCosts.SLOW_RIFE else ToolCosts.SLOW, units(t.record, t.lenUs * factor), copies = 2,
                    scratch = if (cfg.rifeBin != null) video.rifeBytes(a.width, a.height, factor) else 0))
            }
            ToolKind.FlipH, ToolKind.FlipV, ToolKind.Denoise -> {
                val r = t!!.record; val a = r.asset
                if (a.kind != MediaKind.Video || t.origin?.tool == req.tool) return emptyList()
                val linked = store.isLinked(r)
                val us = if (linked) PictureFixes.workWindow(t.inUs, t.outUs, a.durationUs).let { it.second - it.first } else a.durationUs
                val source = (a.size * (us.toDouble() / a.durationUs.coerceAtLeast(1))).roundToLong()
                val denoise = req.tool == ToolKind.Denoise
                listOf(ToolStep(if (denoise) ToolCosts.DENOISE else ToolCosts.FLIP, units(r, us), scratch = if (linked) source else 0, resultBytes = source.takeIf { denoise }))
            }
            ToolKind.Stabilize, ToolKind.RemoveBackground -> {
                val plan = planFix(project, req)
                val a = plan.original.asset
                val us = plan.work.second - plan.work.first
                val steady = AssetOrigin(a.id, ToolKind.Stabilize, plan.work.first, plan.work.second, fix = PictureFix(stabilize = plan.fix.stabilize, subject = plan.fix.subject))
                val cutOut = AssetOrigin(a.id, ToolKind.RemoveBackground, plan.work.first, plan.work.second, fix = plan.fix)
                listOfNotNull(
                    if (plan.fix.stabilize == StabilizeLevel.Off || made(steady) != null) null else if (plan.fix.stabilize == StabilizeLevel.Subject) {
                        val (w, h) = ToolMath.evenFit(a.width, a.height, LOCK_LONG_SIDE)
                        ToolStep(ToolCosts.HOLD, units(plan.original, us, w, h), scratch = (us / 1e6 * fps(plan.original) * LOCK_FRAME_BYTES).toLong())
                    } else ToolStep(ToolCosts.STEADY, units(plan.original, us)),
                    if (plan.fix.backdrop == Backdrop.Original || made(cutOut) != null) null else {
                        val (w, h) = ToolMath.evenFit(a.width, a.height, MATTE_LONG_SIDE)
                        ToolStep(if (plan.fix.keep == Keep.Still) ToolCosts.STILL else if (plan.fix.backdrop == Backdrop.Clear) ToolCosts.CUT_OUT else ToolCosts.BACKDROP, units(plan.original, us, w, h))
                    },
                )
            }
            else -> emptyList()
        }
    }

    // --- planning: which clips, and is the request possible -------------------------------------

    private class Target(val clip: Clip, val record: AssetRecord, val origin: AssetOrigin?, val startUs: Long) {
        val inUs get() = clip.sourceInUs
        val outUs get() = if (record.asset.durationUs > 0) min(clip.sourceOutUs, record.asset.durationUs) else clip.sourceOutUs
        val lenUs get() = outUs - inUs
        /** Offset on the timeline, from the clip's start, of [s] seconds into its source window. */
        fun localUs(s: Double) = clip.localAt(inUs + (s * 1e6).roundToLong())
    }

    private fun plan(project: Project, req: ToolRequest): List<Target> {
        val clips = TimelineOps.clips(project)
        fun target(c: Clip): Target {
            val r = store.asset(c.assetId) ?: throw badRequest("The media of this clip is not on the server")
            if (r.asset.state == AssetState.Failed) throw ApiFailure(422, ApiError(ErrorCodes.ASSET_FAILED, "The server could not read ${r.asset.name}."))
            if (r.asset.state != AssetState.Ready) throw ApiFailure(409, ApiError(ErrorCodes.ASSETS_NOT_READY, "This clip is still uploading or processing. Try again when it is ready."))
            if (req.tool != ToolKind.Reframe || trackable(r) == null) needOriginal(r)
            return Target(c, r, TimelineOps.asset(project, c.assetId)?.origin ?: r.origin, TimelineOps.clipStartUs(project, c.id) ?: 0)
        }
        fun one(): Target {
            val id = req.clipId ?: throw badRequest("Pick a clip first")
            return target(clips.firstOrNull { it.id == id } ?: throw badRequest("That clip is no longer on the timeline"))
        }
        fun videoOnly(t: Target, what: String) = t.also { if (t.record.asset.kind != MediaKind.Video) throw badRequest("$what works on video clips, not photos") }
        fun many(filter: (Target) -> Boolean, none: String): List<Target> {
            val list = if (req.clipId != null) listOf(one()) else clips.map { target(it) }
            return list.filter(filter).ifEmpty { throw badRequest(none) }
        }

        return when (req.tool) {
            ToolKind.Stabilize, ToolKind.RemoveBackground -> { planFix(project, req); emptyList() }
            ToolKind.Reverse -> listOf(videoOnly(one(), "Reverse"))
            ToolKind.FlipH, ToolKind.FlipV -> listOf(one()).onEach { if (it.record.asset.kind == MediaKind.Audio) throw badRequest("Sound has no picture to flip") }
            ToolKind.Freeze -> {
                val at = req.atUs ?: throw badRequest("Pick the moment to freeze")
                val clip = req.clipId?.let { id -> clips.firstOrNull { it.id == id } } ?: TimelineOps.clipAt(project, at)?.first
                    ?: throw badRequest("There is no clip at that moment")
                listOf(videoOnly(target(clip), "Freeze frame"))
            }
            ToolKind.Denoise -> listOf(one()).onEach {
                if (!it.record.asset.hasAudio) throw badRequest("This clip has no sound to clean")
                if (it.origin?.tool == ToolKind.Denoise) throw badRequest("The sound of this clip is already cleaned")
            }
            ToolKind.SlowMotion -> {
                val f = req.factor
                if (f != 2.0 && f != 4.0) throw badRequest("Slow motion is 2× or 4×")
                listOf(videoOnly(one(), "Slow motion"))
            }
            ToolKind.CutSilences -> many({ it.record.asset.hasAudio && it.lenUs > 0 }, "No clip with sound to work on")
            ToolKind.Captions -> many({ it.record.asset.hasAudio && !it.clip.muted && it.lenUs > 0 }, "No clip with sound to caption")
            ToolKind.Reframe -> {
                val ids = req.clipIds.ifEmpty { listOfNotNull(req.clipId) }
                val wanted = if (ids.isEmpty()) clips else ids.distinct().map { id -> clips.firstOrNull { it.id == id } ?: throw badRequest("No clip with id $id on the timeline") }
                wanted.map { target(it) }.ifEmpty { throw badRequest("Add a clip first") }
            }
        }
    }

    private fun needOriginal(r: AssetRecord) { if (store.isOffline(r)) throw ApiFailure(409, originalOffline(r.asset.name)) }

    /** What a picture fix works on: the item's own file, its window there and the part of the file to make. */
    private class FixPlan(val itemId: String, val original: AssetRecord, val inUs: Long, val outUs: Long, val fix: PictureFix) {
        val work: Pair<Long, Long> = PictureFixes.workWindow(inUs, outUs, original.asset.durationUs)
    }

    private fun planFix(project: Project, req: ToolRequest): FixPlan {
        val id = req.clipId ?: throw badRequest("Pick a clip first")
        val item = TimelineOps.item(project, id)
        if (item !is Clip && item !is OverlayItem) throw badRequest("That clip is no longer on the timeline")
        val src = PictureFixes.source(project, id) ?: throw badRequest("The media of this clip is not on the server")
        val r = store.asset(src.asset.id) ?: throw badRequest("The media of this clip is not on the server")
        if (r.asset.state != AssetState.Ready) throw ApiFailure(409, ApiError(ErrorCodes.ASSETS_NOT_READY, "This clip is still uploading or processing. Try again when it is ready."))
        val fix = req.fix?.normalized() ?: throw badRequest("Say which fix to make")
        if (!fix.isNone) needOriginal(r)
        val what = if (req.tool == ToolKind.Stabilize) "Stabilize" else "Remove background"
        if (r.asset.kind != MediaKind.Video) throw badRequest("$what works on video clips, not photos")
        val plan = FixPlan(id, r, src.inUs, src.outUs, fix)
        if (fix.stabilize == StabilizeLevel.Subject) {
            val s = fix.subject?.takeIf { it.isValid } ?: throw badRequest("Pick what to hold still first")
            if (s.atUs < plan.work.first || s.atUs > plan.work.second) throw badRequest("The subject was picked on a part no longer in this clip. Pick it again.")
        }
        return plan
    }

    // --- running --------------------------------------------------------------------------------

    private inner class Reporter(job: ToolJob) {
        @Volatile var job = job
        private var lastSave = 0L
        private val startedAt = System.currentTimeMillis()
        /** How long the job should take, by [ToolCosts]. */
        var guessS = 0.0
        /** The file had been made before: this job says nothing about how long making it takes. */
        var reused = false

        /** The guess at first, then what the work done so far tells. */
        private fun eta(progress: Double): Long? {
            val elapsed = (System.currentTimeMillis() - startedAt) / 1000.0
            val left = if (progress < 0.15) guessS - elapsed else elapsed / progress * (1 - progress)
            return left.takeIf { guessS > 0 && it >= 1 }?.roundToLong()
        }

        @Synchronized fun report(fraction: Double, message: String = job.message) {
            val changed = message != job.message
            job = job.copy(progress = fraction.coerceIn(job.progress, 0.99), message = message).let { it.copy(etaSeconds = eta(it.progress)) }
            val now = System.currentTimeMillis()
            if (changed || now - lastSave > 400) { store.saveTool(job); lastSave = now }
        }

        /** Progress of a step that covers [from, to] of the whole job. */
        fun step(from: Double, to: Double, message: String): (Double) -> Unit {
            report(from, message)
            return { f -> report(from + (to - from) * f.coerceIn(0.0, 1.0)) }
        }
    }

    /** Stops a queued or running job; a finished one is returned as it is. */
    fun cancel(id: String): ToolJob? {
        val job = store.tool(id) ?: return null
        log.info("Tool {} {}: stop asked while {}", job.request.tool, id, job.state.name.lowercase())
        if (job.state == ToolState.Done || job.state == ToolState.Failed) return job
        val stopped = job.copy(state = ToolState.Failed, error = ApiError(ErrorCodes.TOOL_CANCELLED, "Stopped"))
        store.saveTool(stopped)
        synchronized(runningLock) { running?.takeIf { it.first == id }?.second?.cancel() }
        return stopped
    }

    private suspend fun run(id: String) {
        val queued = store.tool(id)?.takeIf { it.state == ToolState.Queued } ?: return
        val r = Reporter(queued.copy(state = ToolState.Running, message = "Starting"))
        store.saveTool(r.job)
        val work = workRoot.resolve(id).createDirectories()
        val started = System.currentTimeMillis()
        val final = try {
            val project = store.project(queued.projectId) ?: throw ToolException("The project was deleted", ErrorCodes.NOT_FOUND)
            val targets = try { plan(project, queued.request) } catch (e: ApiFailure) { throw ToolException(e.error.message, e.error.code) }
            // Again: the disk may have filled while the job waited its turn.
            val steps = try { steps(project, queued.request).also(costs::check) } catch (e: ApiFailure) { throw ToolException(e.error.message, e.error.code) }
            r.guessS = costs.seconds(steps)
            val result = when (queued.request.tool) {
                ToolKind.Reverse -> reverse(targets.single(), work, r)
                ToolKind.FlipH, ToolKind.FlipV -> flip(targets.single(), queued.request.tool, work, r)
                ToolKind.Freeze -> freeze(project, targets.single(), queued.request.atUs!!, work, r)
                ToolKind.Denoise -> denoise(targets.single(), work, r)
                ToolKind.SlowMotion -> slowMotion(targets.single(), queued.request.factor!!.toInt(), work, r)
                ToolKind.CutSilences -> cutSilences(targets, queued.request, work, r)
                ToolKind.Captions -> captions(targets, queued.request, work, r)
                ToolKind.Reframe -> reframe(project, targets, r)
                ToolKind.Stabilize, ToolKind.RemoveBackground -> fix(project, queued.request, work, r)
            }
            log.info("Tool {} {} done in {} ms: {}", queued.request.tool, id, System.currentTimeMillis() - started, result.summary)
            if (!r.reused) costs.learn(steps, (System.currentTimeMillis() - started) / 1000.0, result.asset?.let { store.asset(it.id)?.asset?.size })
            r.job.copy(state = ToolState.Done, progress = 1.0, message = result.summary, result = result)
        } catch (e: CancellationException) {
            log.info("Tool {} {} stopped", queued.request.tool, id)
            r.job.copy(state = ToolState.Failed, error = ApiError(ErrorCodes.TOOL_CANCELLED, "Stopped"))
        } catch (e: ToolException) {
            log.warn("Tool {} {} failed: {}", queued.request.tool, id, e.message)
            val gone = store.project(queued.projectId)?.assets?.mapNotNull { store.asset(it.id) }?.firstOrNull { store.isOffline(it) }
            r.job.copy(state = ToolState.Failed, error = gone?.let { originalOffline(it.asset.name) } ?: ApiError(e.code, e.message ?: "The tool failed"))
        } catch (e: Exception) {
            log.error("Tool {} {} crashed", queued.request.tool, id, e)
            r.job.copy(state = ToolState.Failed, error = ApiError(ErrorCodes.INTERNAL, "The tool failed: ${e.message}"))
        } finally {
            work.toFile().deleteRecursively()
        }
        store.saveTool(final)
    }

    private suspend fun reverse(t: Target, work: Path, r: Reporter): ToolResult {
        val origin = t.origin
        if (origin?.tool == ToolKind.Reverse) {
            val original = store.asset(origin.sourceAssetId) ?: throw ToolException("The original file of this clip is no longer on the server")
            // Time t in the reversed file is (end of the window it was made from) - t in the original.
            val end = if (origin.sourceOutUs > 0) origin.sourceOutUs else original.asset.durationUs
            return ToolResult(asset = ref(original), sourceInUs = end - t.outUs, sourceOutUs = end - t.inUs, summary = "Plays forward again")
        }
        val src = t.record
        val info = video.info(store.original(src))
        val asset = derive(src, AssetOrigin(src.asset.id, ToolKind.Reverse, t.inUs, t.outUs), "reversed", "mp4", work, r) { out ->
            video.reverse(store.original(src), info, src.asset.width, src.asset.height, src.asset.hasAudio, t.inUs / 1e6, t.lenUs / 1e6, work, out, r.step(0.0, 0.85, "Reversing"))
        }
        return ToolResult(asset = asset, sourceInUs = 0, sourceOutUs = asset.durationUs, summary = "Plays backwards")
    }

    private suspend fun flip(t: Target, tool: ToolKind, work: Path, r: Reporter): ToolResult {
        val origin = t.origin
        val summary = if (tool == ToolKind.FlipH) "Mirrored" else "Upside down"
        if (origin?.tool == tool) {
            val original = store.asset(origin.sourceAssetId) ?: throw ToolException("The original file of this clip is no longer on the server")
            return ToolResult(asset = ref(original), sourceInUs = t.inUs + origin.sourceInUs, sourceOutUs = t.outUs + origin.sourceInUs, summary = "Back to the original")
        }
        val src = t.record
        val (file, fromUs, toUs) = part(t, work)
        val asset = derive(src, AssetOrigin(src.asset.id, tool, fromUs, toUs), if (tool == ToolKind.FlipH) "mirrored" else "flipped",
            if (src.asset.kind == MediaKind.Image) "jpg" else "mp4", work, r) { out ->
            if (src.asset.kind == MediaKind.Image) video.flipImage(file, if (tool == ToolKind.FlipH) "hflip" else "vflip", out)
            else video.flip(file, video.info(file), if (tool == ToolKind.FlipH) "hflip" else "vflip", out, r.step(0.0, 0.85, "Flipping"))
        }
        return ToolResult(asset = asset, sourceInUs = t.inUs - fromUs, sourceOutUs = t.outUs - fromUs, summary = summary)
    }

    /**
     * What a tool that makes a whole new file reads, and the part of the source that is (0 to 0: all of it). Of a linked
     * original only the clip's window with some room around it: the whole can be tens of gigabytes.
     */
    private suspend fun part(t: Target, work: Path): Triple<Path, Long, Long> {
        val whole = store.original(t.record)
        if (!store.isLinked(t.record) || t.record.asset.kind != MediaKind.Video) return Triple(whole, 0, 0)
        val (inUs, outUs) = PictureFixes.workWindow(t.inUs, t.outUs, t.record.asset.durationUs)
        val (fromS, file) = video.copyWindow(whole, inUs / 1e6, outUs / 1e6) { work.resolve("source.${t.record.ext}") }
        return Triple(file, (fromS * 1e6).roundToLong(), outUs)
    }

    private suspend fun freeze(project: Project, t: Target, atUs: Long, work: Path, r: Reporter): ToolResult {
        val offset = (atUs - t.startUs).coerceIn(0, t.clip.durationUs)
        val sourceUs = (t.inUs + t.clip.sourceAt(offset) - t.clip.sourceInUs).coerceIn(t.inUs, t.outUs)
        val src = t.record
        val asset = derive(src, AssetOrigin(src.asset.id, ToolKind.Freeze, sourceUs, sourceUs), "still", "jpg", work, r) { out ->
            r.report(0.2, "Taking the picture")
            video.still(store.original(src), video.info(store.original(src)), sourceUs / 1e6, out)
        }
        return ToolResult(asset = asset, summary = "Freeze frame at ${ToolMath.seconds(atUs.coerceIn(0, TimelineOps.totalDurationUs(project)))}")
    }

    private suspend fun denoise(t: Target, work: Path, r: Reporter): ToolResult {
        val src = t.record
        val ext = when { src.asset.kind == MediaKind.Audio -> "m4a"; src.ext == "mov" -> "mov"; else -> "mp4" }
        val (file, fromUs, toUs) = part(t, work)
        val asset = derive(src, AssetOrigin(src.asset.id, ToolKind.Denoise, fromUs, toUs), "clean sound", ext, work, r) { out ->
            video.denoise(file, video.info(file), out, r.step(0.0, 0.85, "Cleaning the sound"))
        }
        return ToolResult(asset = asset, sourceInUs = t.inUs - fromUs, sourceOutUs = t.outUs - fromUs, summary = "Background noise reduced")
    }

    private suspend fun slowMotion(t: Target, factor: Int, work: Path, r: Reporter): ToolResult {
        val src = t.record
        val asset = derive(src, AssetOrigin(src.asset.id, ToolKind.SlowMotion, t.inUs, t.outUs, factor.toDouble()), "slow ${factor}x", "mp4", work, r) { out ->
            video.slowMotion(store.original(src), video.info(store.original(src)), src.asset.width, src.asset.height, src.asset.hasAudio, t.inUs / 1e6, t.lenUs / 1e6, factor, work, out,
                r.step(0.0, 0.9, "Making the in-between frames"))
        }
        return ToolResult(asset = asset, sourceInUs = 0, sourceOutUs = asset.durationUs, speed = 1.0, summary = "${factor}× slow motion")
    }

    private suspend fun cutSilences(targets: List<Target>, req: ToolRequest, work: Path, r: Reporter): ToolResult {
        val threshold = (req.factor?.let { -kotlin.math.abs(it) } ?: DEFAULT_SILENCE_DB).coerceIn(-80.0, -10.0)
        val perClip = LinkedHashMap<Target, MutableList<Pair<Double, Double>>>()
        targets.forEachIndexed { i, t ->
            r.report(0.4 * i / targets.size, "Listening for silences")
            val silences = video.silences(store.original(t.record), t.inUs / 1e6, t.lenUs / 1e6, threshold, MIN_SILENCE_S)
            perClip[t] = ToolMath.silenceCuts(silences, t.lenUs / 1e6, SILENCE_PAD_S).toMutableList()
        }
        if (req.fillers) {
            val wavs = targets.mapIndexed { i, t -> work.resolve("speech_$i.wav").also { video.speechAudio(store.original(t.record), t.inUs / 1e6, t.lenUs / 1e6, it) } }
            val heard = ai.transcribe(wavs, req.language, fillers = true, r.step(0.45, 0.95, "Listening for filler words"))
            targets.zip(heard).forEach { (t, tr) ->
                val lang = req.language ?: tr.language
                tr.words.filter { ToolMath.isFiller(it.text, lang) }.forEach { w -> perClip.getValue(t) += (w.start - 0.02).coerceAtLeast(0.0) to w.end + 0.02 }
            }
        }
        val cuts = LinkedHashMap<String, List<SourceRange>>()
        var removedUs = 0L
        var places = 0
        perClip.forEach { (t, ranges) ->
            val merged = ToolMath.merge(ranges.map { it.first.coerceAtLeast(0.0) to min(it.second, t.lenUs / 1e6) })
            if (merged.isNotEmpty()) {
                cuts[t.clip.id] = ToolMath.toSource(merged, t.inUs)
                removedUs += merged.sumOf { t.localUs(it.second) - t.localUs(it.first) }
                places += merged.size
            }
        }
        val what = if (req.fillers) "silences and filler words" else "silences"
        val summary = if (places == 0) "No $what found" else "Removes ${ToolMath.seconds(removedUs)} in $places ${if (places == 1) "place" else "places"}"
        return ToolResult(cuts = cuts, summary = summary)
    }

    private suspend fun captions(targets: List<Target>, req: ToolRequest, work: Path, r: Reporter): ToolResult {
        r.report(0.02, "Preparing the sound")
        val wavs = targets.mapIndexed { i, t -> work.resolve("speech_$i.wav").also { video.speechAudio(store.original(t.record), t.inUs / 1e6, t.lenUs / 1e6, it) } }
        val heard = ai.transcribe(wavs, req.language, fillers = false, r.step(0.1, 0.98, "Listening"))
        val captions = targets.zip(heard).flatMap { (t, tr) ->
            val end = t.startUs + t.clip.durationUs
            val words = tr.words.map { w ->
                fun at(s: Double) = (t.startUs + t.localUs(s)).coerceIn(t.startUs, end)
                Word(w.text, at(w.start), at(w.end))
            }.filter { it.endUs > it.startUs }
            ToolMath.captions(words)
        }
        if (captions.isEmpty()) throw ToolException("No speech found in ${if (targets.size == 1) "this clip" else "these clips"}")
        val language = req.language ?: heard.firstNotNullOfOrNull { it.language }
        val name = language?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.ENGLISH) }?.takeIf { it.isNotBlank() }
        return ToolResult(captions = captions, summary = "${captions.size} captions${name?.let { " in $it" } ?: ""}")
    }

    /** The size of the part of the picture a clip shows. */
    private fun shown(t: Target): Pair<Double, Double> = (t.clip.crop ?: Crop()).let { t.record.asset.width * it.width to t.record.asset.height * it.height }

    /** Why Reframe leaves a clip as it is; null when it can work on it. */
    private fun keepsFraming(t: Target, project: Project): String? {
        val a = t.record.asset
        val (outW, outH) = project.format.size(1080)
        return when {
            a.kind != MediaKind.Video -> "a photo, not a video"
            a.width <= 0 || a.height <= 0 -> "its size is unknown"
            t.clip.blurFill > 0 -> "shows its whole picture over a blurred background"
            t.clip.transform.rotation != 0.0 || t.clip.keyframes.any { it.property == AnimatedProperty.Rotation } -> "is turned"
            shown(t).let { (w, h) -> ToolMath.room(w, h, outW, outH).axis } == null -> "already fits the ${project.format.label} frame"
            else -> null
        }
    }

    /** The preview copy, unless it only stands in for the original's: its framing can differ. */
    private fun trackable(r: AssetRecord): Path? =
        store.assetCache(r.asset.id).resolve("proxy.mp4").takeIf { it.exists() && !(store.isLinked(r) && r.proxyVersion < Media.PROXY_VERSION) }

    private suspend fun reframe(project: Project, targets: List<Target>, r: Reporter): ToolResult {
        val (outW, outH) = project.format.size(1080)
        val skipped = LinkedHashMap<String, String>()
        val todo = targets.filter { t -> keepsFraming(t, project)?.also { skipped[t.clip.id] = it } == null }
        val wide = LinkedHashMap<String, List<Keyframe>>()
        val tall = LinkedHashMap<String, List<Keyframe>>()
        var people = 0
        todo.forEachIndexed { i, t ->
            val (w, h) = shown(t)
            val room = ToolMath.room(w, h, outW, outH)
            // The preview copy has the same timing, is larger than what the detector looks at, and decodes many times faster.
            val track = ai.track(trackable(t.record) ?: store.original(t.record), t.inUs / 1e6, t.outUs / 1e6, w.roundToInt(), h.roundToInt(), t.clip.crop,
                room.axis!!, 1 / room.zoom, TRACK_FPS, r.step(i.toDouble() / todo.size, (i + 1.0) / todo.size, "Following the person"))
            val keys = ToolMath.reframe(track.samples, track.fps, room.zoom, t.clip.durationUs) { s -> (t.clip.sourceAt((s * 1e6).roundToLong()) - t.inUs) / 1e6 }
            if (keys.isEmpty()) { skipped[t.clip.id] = "has no picture to follow"; return@forEachIndexed }
            (if (room.axis == "x") wide else tall)[t.clip.id] = keys
            if (track.method == "person") people++
            log.info("Reframe clip {}: {} samples by {}, {} keyframes", t.clip.id, track.samples.size, track.method, keys.size)
        }
        val done = wide.size + tall.size
        fun clips(n: Int) = "$n ${if (n == 1) "clip" else "clips"}"
        val summary = when {
            done == 0 && targets.size == 1 -> "Nothing to reframe: this clip ${skipped.values.single().let { if (it.startsWith("a photo")) "is $it" else it }}"
            done == 0 -> "Nothing to reframe in these ${clips(targets.size)}"
            else -> listOfNotNull(
                people.takeIf { it > 0 }?.let { "Follows the person in ${clips(it)}" },
                (done - people).takeIf { it > 0 }?.let { if (people > 0) "holds still in $it with nobody in view" else "Nobody in view: ${clips(it)} held still on the best view" },
                skipped.size.takeIf { it > 0 }?.let { "$it left as they were" },
            ).joinToString(", ")
        }
        return ToolResult(reframe = wide, reframeY = tall, skipped = skipped, reframeScale = 1.0, summary = summary)
    }

    private suspend fun fix(project: Project, req: ToolRequest, work: Path, r: Reporter): ToolResult {
        val plan = planFix(project, req)
        val fix = plan.fix
        val orig = plan.original
        if (fix.isNone) return ToolResult(asset = ref(orig), sourceInUs = plan.inUs, sourceOutUs = plan.outUs, summary = "Back to the original")
        val (workIn, workOut) = plan.work
        val lenS = (workOut - workIn) / 1e6
        val info = video.info(store.original(orig))
        val both = fix.stabilize != StabilizeLevel.Off && fix.backdrop != Backdrop.Original
        var input = store.original(orig)
        var inputStartS = workIn / 1e6
        var made: AssetRef? = null
        var followed = false
        if (fix.stabilize != StabilizeLevel.Off) {
            val origin = AssetOrigin(orig.asset.id, ToolKind.Stabilize, workIn, workOut, fix = PictureFix(stabilize = fix.stabilize, subject = fix.subject))
            made = derive(orig, origin, "stabilized", "mp4", work, r) { out ->
                val subject = fix.subject
                if (subject != null) followed = !holdSubject(orig, info, subject, workIn, workOut, work, out, r.step(0.0, if (both) 0.45 else 0.88, "Following the subject"))
                else video.stabilize(stabilizeFfmpeg, input, info, minOf(orig.asset.width, orig.asset.height), orig.asset.hasAudio, inputStartS, lenS, fix.stabilize, work, out,
                    r.step(0.0, if (both) 0.45 else 0.88, "Steadying the picture"))
            }
            input = store.original(store.asset(made.id) ?: throw ToolException("The stabilized file disappeared"))
            inputStartS = 0.0
        }
        if (fix.backdrop != Backdrop.Original) {
            val clear = fix.backdrop == Backdrop.Clear
            val origin = AssetOrigin(orig.asset.id, ToolKind.RemoveBackground, workIn, workOut, fix = fix)
            made = derive(orig, origin, "cut out", if (clear) "mov" else "mp4", work, r) { out ->
                val (w, h) = ToolMath.evenFit(orig.asset.width, orig.asset.height, MATTE_LONG_SIDE)
                val sound = if (orig.asset.hasAudio) listOf("-ss", "%.6f".format(Locale.ROOT, inputStartS), "-t", "%.6f".format(Locale.ROOT, lenS),
                    "-i", input.toString(), "-map", "0:v", "-map", "1:a:0", "-c:a", "aac", "-b:a", "192k") else listOf("-map", "0:v")
                // ProRes 4444 keeps the transparency, and the export renderer takes a transparent .mov as such.
                val codec = if (clear) listOf("-c:v", "prores_ks", "-profile:v", "4", "-qscale:v", "13", "-pix_fmt", "yuva444p10le", "-alpha_bits", "8", "-vendor", "apl0")
                else video.videoCodec() + listOf("-movflags", "+faststart")
                val still = fix.keep == Keep.Still
                val stats = ai.matte(still, input, inputStartS, inputStartS + lenS, w, h, info.fpsText, fix.backdrop.name.lowercase(), fix.color, sound + codec + listOf(out.toString()),
                    r.step(if (both) 0.45 else 0.0, 0.88, if (still) "Finding what stands still" else "Cutting out the person"))
                when (stats.error) {
                    null -> Unit
                    "still" -> throw ToolException("Nothing moves in this clip, so there is no background to remove.")
                    "moving" -> throw ToolException("Nothing stands still in this clip. Stabilize it on a subject first, or use a shot from a fixed camera.")
                    else -> throw ToolException("This clip is too short to tell what stands still.")
                }
                log.info("Matte of {}: {} frames at {} ms each on {}", orig.asset.id, stats.frames, stats.msPerFrame, stats.provider)
            }
        }
        val summary = when {
            followed -> "The subject moves too far to stay still: steadied and followed"
            both -> "Stabilized, background removed"
            fix.stabilize == StabilizeLevel.Subject -> "Subject held still"
            fix.stabilize != StabilizeLevel.Off -> "Stabilized: ${fix.stabilize.name}"
            else -> "Background removed"
        }
        return ToolResult(asset = made, sourceInUs = plan.inUs - workIn, sourceOutUs = plan.outUs - workIn, summary = summary)
    }

    /** Writes [out] with [subject] kept in one place; false when it moves too far for that and is only steadied and followed. */
    private suspend fun holdSubject(orig: AssetRecord, info: StreamInfo, subject: Subject, workIn: Long, workOut: Long, work: Path, out: Path, progress: (Double) -> Unit): Boolean {
        val file = store.original(orig)
        val startS = workIn / 1e6
        val lenS = (workOut - workIn) / 1e6
        val (w, h) = ToolMath.evenFit(orig.asset.width, orig.asset.height, LOCK_LONG_SIDE)
        val sound = if (orig.asset.hasAudio) listOf("-ss", "%.6f".format(Locale.ROOT, startS), "-t", "%.6f".format(Locale.ROOT, lenS),
            "-i", file.toString(), "-map", "0:v", "-map", "1:a:0", "-c:a", "aac", "-b:a", "192k") else listOf("-map", "0:v")
        val stats = ai.lock(file, startS, startS + lenS, (subject.atUs - workIn) / 1e6, subject.box, w, h, info.fpsText, work,
            sound + video.colorTags(info) + video.videoCodec() + listOf("-movflags", "+faststart", out.toString()), progress)
        when (stats.error) {
            null -> Unit
            "plain" -> throw ToolException("There is too little detail there to follow. Pick something with clear edges.")
            "lost" -> throw ToolException("Lost sight of the subject in part of this clip. Trim the clip to where it is in view, or fit the box closer to it.")
            else -> throw ToolException("The subject moves too much to hold still.")
        }
        log.info("Subject of {} held: {} frames, seen in {} %, zoom {}, still {}", orig.asset.id, stats.frames, (stats.found * 100).roundToLong(), stats.zoom, stats.held)
        return stats.held
    }

    /**
     * Fixed files no clip or overlay plays any more: noted the first time they are seen unused, deleted once that has lasted
     * [ToolsConfig.fixKeepHours]. Until then picking the same fix again reuses the file, and undo finds it.
     */
    internal fun sweepFixes(now: Long = System.currentTimeMillis()) {
        val used = store.projects().flatMap { p -> p.tracks.flatMap { it.items } }.mapNotNullTo(HashSet()) {
            when (it) { is Clip -> it.assetId; is OverlayItem -> it.assetId; else -> null }
        }
        val marks = runCatching { kotlinx.serialization.json.Json.decodeFromString<Map<String, Long>>(Files.readString(unusedFile)) }.getOrDefault(emptyMap()).toMutableMap()
        val busy = store.tools().filter { it.state == ToolState.Running || it.state == ToolState.Queued }.isNotEmpty()
        val fixes = store.assets().filter { it.origin?.tool in PictureFixes.TOOLS }
        marks.keys.retainAll(fixes.map { it.asset.id }.toSet())
        for (a in fixes) {
            val id = a.asset.id
            if (id in used) { marks.remove(id); continue }
            val since = marks.getOrPut(id) { now }
            if (!busy && now - since >= cfg.fixKeepHours * 3_600_000) {
                log.info("Deleting {} ({}), unused since {}", id, a.asset.name, java.time.Instant.ofEpochMilli(since))
                store.deleteAsset(id)
                marks.remove(id)
            }
        }
        Files.writeString(unusedFile, kotlinx.serialization.json.Json.encodeToString(marks))
    }

    // --- derived assets -------------------------------------------------------------------------

    /**
     * A new asset made by [make] from [src]: written into the media folder and processed like an upload
     * (proxy, thumbnail, filmstrip), Ready before it is returned. The same [origin] made earlier is reused.
     */
    private suspend fun derive(src: AssetRecord, origin: AssetOrigin, label: String, ext: String, work: Path, r: Reporter, make: suspend (Path) -> Unit): AssetRef {
        made(origin)?.let {
            log.info("Reusing {} for {} of {}", it.asset.id, origin.tool, src.asset.id)
            r.reused = true
            return ref(it)
        }
        val out = work.resolve("result.$ext")
        make(out)
        // ffmpeg can end well on a file whose disk went away half way through.
        if (store.isOffline(src)) throw ToolException("The original went offline", ErrorCodes.ORIGINAL_OFFLINE)
        if (!out.exists() || out.fileSize() == 0L) throw ToolException("The tool produced no file")
        val id = newId()
        val kind = if (ext == "jpg") MediaKind.Image else src.asset.kind
        val name = "${src.asset.name.substringBeforeLast('.')} ($label).$ext"
        val record = AssetRecord(Asset(id, name, kind, out.fileSize(), AssetState.Processing), ext, origin)
        Files.move(out, store.original(record), StandardCopyOption.REPLACE_EXISTING)
        store.saveAsset(record)
        r.report(0.9, "Preparing the preview")
        try { assets.process(id) } catch (e: CancellationException) { store.deleteAsset(id); throw e }
        val done = store.asset(id) ?: throw ToolException("The new file disappeared")
        if (done.asset.state != AssetState.Ready) throw ToolException("The new file could not be read: ${done.asset.error}")
        return ref(done)
    }

    private fun made(origin: AssetOrigin): AssetRecord? =
        store.assets().firstOrNull { it.origin == origin && it.asset.state == AssetState.Ready && store.original(it).exists() }

    private fun ref(r: AssetRecord) = r.ref()

    private fun unavailable(msg: String) = ApiFailure(503, ApiError(ErrorCodes.TOOL_UNAVAILABLE, msg))

    companion object {
        const val DEFAULT_SILENCE_DB = -32.0
        const val MIN_SILENCE_S = 0.4
        const val SILENCE_PAD_S = 0.12
        const val TRACK_FPS = 8.0
        /** Longest side of a cut-out; larger sources are cut out at this size. */
        const val MATTE_LONG_SIDE = 1920
        /** Longest side of a clip with its subject held still; larger sources are made at this size. */
        const val LOCK_LONG_SIDE = 3840
        /** The most `clapchat_ai.py lock` keeps of each frame while it works. */
        const val LOCK_FRAME_BYTES = 500_000L
        const val SWEEP_EVERY_MS = 3_600_000L
    }
}
