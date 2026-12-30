package app.skydive.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Bundle
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.skydive.core.Point
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Screenshots and input. This one service replaces the pairing, developer
 * services and local VPN that the iOS app needs.
 */
class PhoneControl : AccessibilityService() {
    companion object {
        val instance = MutableStateFlow<PhoneControl?>(null)

        /** Android's own consent screens always need the person. */
        private val protectedPackages = setOf(
            "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            "com.android.packageinstaller", "com.google.android.packageinstaller",
        )
    }

    private var held: GestureDescription.StrokeDescription? = null
    private var last = Point(0.5, 0.5)

    override fun onServiceConnected() { instance.value = this }
    override fun onUnbind(intent: Intent?): Boolean { instance.value = null; return super.onUnbind(intent) }
    override fun onDestroy() { instance.value = null; super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    val foregroundPackage: String? get() = rootInActiveWindow?.packageName?.toString()
    val onProtectedScreen get() = foregroundPackage in protectedPackages
    val inOwnApp get() = foregroundPackage == packageName

    /** Android allows about three of these a second. Returns null if refused. */
    suspend fun screenshot(): Bitmap? = suspendCancellableCoroutine { done ->
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val buffer = result.hardwareBuffer
                val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    ?.copy(Bitmap.Config.ARGB_8888, false)
                buffer.close()
                done.resume(bitmap)
            }
            override fun onFailure(errorCode: Int) = done.resume(null)
        })
    }

    private fun path(from: Point, to: Point = from): Path {
        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        fun x(p: Point) = (p.x * bounds.width()).toFloat().coerceIn(0f, bounds.width() - 1f)
        fun y(p: Point) = (p.y * bounds.height()).toFloat().coerceIn(0f, bounds.height() - 1f)
        return Path().apply {
            moveTo(x(from), y(from))
            if (from != to) lineTo(x(to), y(to))
        }
    }

    private suspend fun send(stroke: GestureDescription.StrokeDescription): Boolean =
        suspendCancellableCoroutine { done ->
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(description: GestureDescription?) = done.resume(true)
                override fun onCancelled(description: GestureDescription?) = done.resume(false)
            }, null)
            if (!accepted) done.resume(false)
        }

    suspend fun tap(at: Point) = send(GestureDescription.StrokeDescription(path(at), 0, 60))

    /** For scrolls, rest the finger before lifting so the list does not fling. */
    suspend fun swipe(from: Point, to: Point, durationMs: Long, rest: Boolean): Boolean {
        val move = GestureDescription.StrokeDescription(path(from, to), 0, durationMs, rest)
        if (!send(move)) return false
        return !rest || send(move.continueStroke(path(to), 0, 140, false))
    }

    suspend fun touchDown(at: Point): Boolean {
        val stroke = GestureDescription.StrokeDescription(path(at), 0, 600, true)
        held = stroke
        last = at
        return send(stroke).also { if (!it) held = null }
    }

    suspend fun touchMove(to: Point, durationMs: Long): Boolean {
        val next = held?.continueStroke(path(last, to), 0, durationMs, true) ?: return false
        held = next
        last = to
        return send(next).also { if (!it) held = null }
    }

    suspend fun touchUp(at: Point): Boolean {
        if (at != last && !touchMove(at, 200)) return false
        val end = held?.continueStroke(path(last), 0, 160, false) ?: return false
        held = null
        return send(end)
    }

    suspend fun releaseAll() {
        val end = held?.continueStroke(path(last), 0, 10, false) ?: return
        held = null
        send(end)
    }

    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)

    /** Inserts text at the cursor of the focused field. Never types into password fields. */
    fun type(text: String): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!node.isEditable || node.isPassword) return false
        val current = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val start = node.textSelectionStart.takeIf { it in 0..current.length } ?: current.length
        val end = node.textSelectionEnd.takeIf { it in start..current.length } ?: start
        val next = current.substring(0, start) + text + current.substring(end)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
        }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        val caret = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start + text.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, start + text.length)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, caret)
        return true
    }

    /** Exact label first, otherwise a partial match only if it is unambiguous. */
    fun openApp(name: String): Boolean {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launcher, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
        val match = apps.firstOrNull { it.first.equals(name, ignoreCase = true) }
            ?: apps.filter { it.first.contains(name, ignoreCase = true) }.singleOrNull()
            ?: return false
        val intent = packageManager.getLaunchIntentForPackage(match.second) ?: return false
        return runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }
}
