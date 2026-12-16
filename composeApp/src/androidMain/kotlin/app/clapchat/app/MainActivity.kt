package app.clapchat.app

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.metrics.performance.JankStats
import app.clapchat.app.ui.App

class MainActivity : ComponentActivity() {
    private var pairUri by mutableStateOf<String?>(null)
    private lateinit var jankStats: JankStats
    private var frames = 0
    private var janky = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        // Light icons on the dark UI, transparent bars.
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        val model = AppModel(AndroidPlatform(this, onLateScan = { pairUri = it }))
        pairUri = intent?.dataString
        setContent {
            App(model, pairUri, onPairUriConsumed = { pairUri = null }) { enabled, onBack -> BackHandler(enabled, onBack) }
        }
        // Frame timing in the field: a summary line every 600 frames (adb logcat -s ClapchatJank).
        jankStats = JankStats.createAndTrack(window) { f ->
            frames++
            if (f.isJank) janky++
            if (frames % 600 == 0) Log.i("ClapchatJank", "frames=$frames janky=$janky (${"%.1f".format(janky * 100.0 / frames)}%)")
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.dataString?.let { pairUri = it }
    }

    override fun onResume() { super.onResume(); jankStats.isTrackingEnabled = true }
    override fun onPause() { super.onPause(); jankStats.isTrackingEnabled = false }
}
