// Frame pacing and stale-command rules, after skydive-ios (Apache-2.0). Modified for Android.
package app.skydive.core

/**
 * After an input, wait for a settled screenshot before accepting more commands,
 * and reject commands that were issued against the old screen. Times are in ms
 * on one monotonic clock.
 */
class NavigationFeedback {
    var pendingSince: Long? = null
        private set
    private var scrolling = false
    private var publishedAt = 0L

    fun began(now: Long, scroll: Boolean) { pendingSince = now; scrolling = scroll }

    fun accepts(arrival: Long, type: String?) = when (type) {
        "computer.inspect", "computer.sleep", "computer.wait" -> true
        else -> pendingSince == null && arrival >= publishedAt
    }

    /** `changed` is the fraction of sampled pixels that differ from the previous capture. */
    fun ready(captured: Long, previousCapture: Long, changed: Double): Boolean {
        val since = pendingSince ?: return true
        val waited = captured - since
        if (waited < 350) return false
        if (!scrolling) return true
        if (waited >= 2000) return true
        return previousCapture > since && changed <= 0.01
    }

    fun published(now: Long) {
        if (pendingSince == null) return
        pendingSince = null
        publishedAt = now
    }

    fun reset() { pendingSince = null; publishedAt = 0 }
}

/** Fraction of samples that differ, ignoring the status bar (top 5%). */
fun changedFraction(a: IntArray, b: IntArray, width: Int, height: Int): Double {
    if (a.size != b.size || a.size != width * height) return 1.0
    var changed = 0
    var samples = 0
    for (y in height / 20 until height step 4) {
        for (x in 0 until width step 4) {
            val p = a[y * width + x]
            val q = b[y * width + x]
            samples++
            if (p != q && (0..16 step 8).any { kotlin.math.abs((p shr it and 255) - (q shr it and 255)) > 24 }) changed++
        }
    }
    return if (samples == 0) 1.0 else changed.toDouble() / samples
}

/** BT.601 limited-range conversion of ARGB pixels to I420 planes. Width and height must be even. */
fun argbToI420(argb: IntArray, width: Int, height: Int, y: ByteArray, u: ByteArray, v: ByteArray) {
    for (row in 0 until height) {
        for (col in 0 until width) {
            val p = argb[row * width + col]
            val r = p shr 16 and 255
            val g = p shr 8 and 255
            val b = p and 255
            y[row * width + col] = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte()
            if (row and 1 == 0 && col and 1 == 0) {
                val i = (row / 2) * (width / 2) + col / 2
                u[i] = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte()
                v[i] = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte()
            }
        }
    }
}
