package app.clapchat.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.google.zxing.client.android.Intents
import java.io.File

/**
 * Debug builds only: when `fake-scan.txt` exists in the app's external files folder, the scanner is replaced by
 * [FakeScanActivity], which returns that text as if the camera had read it. Lets a test phone exercise the
 * whole scan → pairing path without pointing a camera at a screen:
 * `adb push code.txt /sdcard/Android/data/app.clapchat/files/fake-scan.txt`.
 */
object DebugScan {
    fun file(context: Context): File? = context.getExternalFilesDir(null)?.let { File(it, "fake-scan.txt") }
    fun activity(context: Context): Class<*>? = FakeScanActivity::class.java.takeIf { file(context)?.exists() == true }
}

/** Landscape like the real scanner, so the app behind it goes through the same rotation. */
class FakeScanActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = DebugScan.file(this)?.takeIf { it.exists() }?.readText()?.trimEnd('\n')
        Handler(Looper.getMainLooper()).postDelayed({
            if (text == null) setResult(RESULT_CANCELED)
            else setResult(RESULT_OK, Intent().putExtra(Intents.Scan.RESULT, text).putExtra(Intents.Scan.RESULT_FORMAT, "QR_CODE"))
            finish()
        }, 1500)
    }
}
