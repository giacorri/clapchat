package app.clapchat.app

import android.content.Context

/** Release builds always use the real camera scanner. */
object DebugScan {
    fun activity(context: Context): Class<*>? = null
}
