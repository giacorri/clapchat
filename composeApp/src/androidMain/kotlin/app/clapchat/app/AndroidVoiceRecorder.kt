package app.clapchat.app

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import app.clapchat.shared.api.Waveform
import app.clapchat.shared.model.Limits
import java.io.File

/**
 * Voice messages as AAC in MP4, 16 kHz mono: small, and what the server's speech recognition wants. Voice-over
 * takes are AAC at 48 kHz, 128 kb/s, from the plain microphone source, kept in the app's files until uploaded.
 * The permission launcher must be registered while the activity is created, hence the constructor.
 */
class AndroidVoiceRecorder(private val activity: ComponentActivity) : VoiceRecorder {
    private var pending: ((Boolean) -> Unit)? = null
    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        pending?.invoke(granted)
        pending = null
    }
    private var take = false

    private fun allowed() = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun allowMicrophone(onResult: (Boolean) -> Unit) {
        if (allowed()) return onResult(true)
        pending = onResult
        permission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L

    override fun start(onResult: (VoiceStart) -> Unit) {
        if (!allowed()) {
            // The finger left the button while the dialog was up: the next hold records.
            allowMicrophone { granted -> onResult(if (granted) VoiceStart.Asked else VoiceStart.Denied) }
            return
        }
        onResult(if (record(File(activity.cacheDir, "voice-${System.currentTimeMillis()}.m4a"), voiceOver = false)) VoiceStart.Recording else VoiceStart.Failed)
    }

    override fun startTake(): Boolean {
        if (!allowed()) return false
        val dir = File(activity.filesDir, "voice-over").apply { mkdirs() }
        return record(File(dir, "take-${System.currentTimeMillis()}.m4a"), voiceOver = true).also { take = it }
    }

    private fun record(out: File, voiceOver: Boolean): Boolean {
        cancel()
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(activity) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            r.setAudioSource(if (voiceOver) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_RECOGNITION)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(if (voiceOver) 48_000 else 16_000)
            r.setAudioEncodingBitRate(if (voiceOver) 128_000 else 32_000)
            r.setMaxDuration(((if (voiceOver) Limits.VOICE_OVER_US else Limits.AGENT_VOICE_US) / 1000).toInt())
            r.setOutputFile(out.absolutePath)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            r.release()
            out.delete()
            return false
        }
        recorder = r
        file = out
        startedAt = SystemClock.elapsedRealtime()
        return true
    }

    override fun level(): Float {
        val r = recorder ?: return 0f
        val peak = runCatching { r.maxAmplitude }.getOrDefault(0) / 32767.0
        return Waveform.level(peak) / 255f
    }

    override fun stopTake(): VoiceTake? {
        if (!take) return null
        take = false
        val r = recorder ?: return null
        val f = file
        recorder = null
        file = null
        val ok = runCatching { r.stop() }.isSuccess
        r.release()
        val kept = f?.takeIf { ok && it.length() > 0 } ?: run { f?.delete(); return null }
        // The file's own length, not the wall clock: the encoder starts a little after start() returns.
        val us = runCatching {
            val m = MediaMetadataRetriever()
            try { m.setDataSource(kept.absolutePath); m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong() * 1000 } finally { m.release() }
        }.getOrElse { (SystemClock.elapsedRealtime() - startedAt) * 1000 }
        return VoiceTake(Uri.fromFile(kept).toString(), kept.length(), us)
    }

    override fun stop(): VoiceClip? {
        val r = recorder ?: return null
        val f = file
        recorder = null
        file = null
        // stop() throws when nothing was recorded yet (a very short press).
        val ok = runCatching { r.stop() }.isSuccess
        r.release()
        val bytes = if (ok) f?.takeIf { it.length() > 0 }?.readBytes() else null
        f?.delete()
        return bytes?.let { VoiceClip(it, "audio/mp4", (SystemClock.elapsedRealtime() - startedAt) * 1000) }
    }

    override fun cancel() {
        take = false
        recorder?.let { runCatching { it.stop() }; it.release() }
        recorder = null
        file?.delete()
        file = null
    }
}
