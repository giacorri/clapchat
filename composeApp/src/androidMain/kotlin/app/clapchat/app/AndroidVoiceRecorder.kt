package app.clapchat.app

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import app.clapchat.shared.model.Limits
import java.io.File

/**
 * Voice messages as AAC in MP4, 16 kHz mono: small, and what the server's speech recognition wants. The
 * permission launcher must be registered while the activity is created, hence the constructor.
 */
class AndroidVoiceRecorder(private val activity: ComponentActivity) : VoiceRecorder {
    private var pending: ((VoiceStart) -> Unit)? = null
    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // The finger left the button while the dialog was up: the next hold records.
        pending?.invoke(if (granted) VoiceStart.Asked else VoiceStart.Denied)
        pending = null
    }

    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L

    override fun start(onResult: (VoiceStart) -> Unit) {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pending = onResult
            permission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        cancel()
        val out = File(activity.cacheDir, "voice-${System.currentTimeMillis()}.m4a")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(activity) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(16_000)
            r.setAudioEncodingBitRate(32_000)
            r.setMaxDuration((Limits.AGENT_VOICE_US / 1000).toInt())
            r.setOutputFile(out.absolutePath)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            r.release()
            out.delete()
            return onResult(VoiceStart.Failed)
        }
        recorder = r
        file = out
        startedAt = SystemClock.elapsedRealtime()
        onResult(VoiceStart.Recording)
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
        recorder?.let { runCatching { it.stop() }; it.release() }
        recorder = null
        file?.delete()
        file = null
    }
}
