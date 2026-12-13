package com.example.btchat

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Lets the phone you are sharing with tap, swipe and press Back / Home / Recents on this screen.
 *
 * It does nothing on its own: it listens to no events and only acts on commands that ScreenShare
 * passes in, and ScreenShare only does that while this phone is sharing its screen and the person
 * sharing chose to allow control. Android requires the user to switch it on in Accessibility settings.
 */
class RemoteControlService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _available.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        goneNow()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        goneNow()
        super.onDestroy()
    }

    private fun goneNow() {
        if (instance === this) instance = null
        _available.value = false
    }

    private fun screen(): Pair<Float, Float> {
        val dm = DisplayMetrics()
        val d = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        d.getRealMetrics(dm)
        return dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
    }

    private fun ok(v: Float) = !v.isNaN() && !v.isInfinite()

    private fun stroke(path: Path, ms: Long) {
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms.coerceAtLeast(1)))
            .build()
        main.post {
            try { dispatchGesture(g, null, null) } catch (_: Exception) {}
        }
    }

    /** x and y are fractions (0..1) of the screen. */
    fun tap(x: Float, y: Float) {
        if (!ok(x) || !ok(y)) return
        val (w, h) = screen()
        stroke(Path().apply { moveTo(x.coerceIn(0f, 1f) * w, y.coerceIn(0f, 1f) * h) }, 50)
    }

    fun longPress(x: Float, y: Float) {
        if (!ok(x) || !ok(y)) return
        val (w, h) = screen()
        stroke(Path().apply { moveTo(x.coerceIn(0f, 1f) * w, y.coerceIn(0f, 1f) * h) }, 700)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Int) {
        if (!ok(x1) || !ok(y1) || !ok(x2) || !ok(y2)) return
        val (w, h) = screen()
        val p = Path().apply {
            moveTo(x1.coerceIn(0f, 1f) * w, y1.coerceIn(0f, 1f) * h)
            lineTo(x2.coerceIn(0f, 1f) * w, y2.coerceIn(0f, 1f) * h)
        }
        stroke(p, ms.coerceIn(60, 3000).toLong())
    }

    fun back() = global(GLOBAL_ACTION_BACK)
    fun home() = global(GLOBAL_ACTION_HOME)
    fun recents() = global(GLOBAL_ACTION_RECENTS)

    private fun global(action: Int) {
        main.post {
            try { performGlobalAction(action) } catch (_: Exception) {}
        }
    }

    companion object {
        @Volatile var instance: RemoteControlService? = null
            private set

        private val _available = MutableStateFlow(false)

        /** True while the user has this service switched on in Accessibility settings. */
        val available: StateFlow<Boolean> = _available
    }
}
