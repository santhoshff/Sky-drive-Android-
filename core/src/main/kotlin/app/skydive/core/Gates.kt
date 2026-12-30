package app.skydive.core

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
