package jp.shapescan

import kotlin.math.asin
import kotlin.math.sqrt

/**
 * Camera tilt from gravity, as the accelerometer measures it: degrees the back camera looks below
 * horizontal (phone upright = 0, flat on a table facing down = 90). [shake] is what isn't gravity.
 */
class TiltMeter {
    private var gravity: FloatArray? = null
    var tilt = 0.0
        private set
    var shake = Double.MAX_VALUE
        private set

    fun update(a: FloatArray) {
        val g = gravity ?: a.copyOf().also { gravity = it }
        for (i in 0..2) g[i] = 0.9f * g[i] + 0.1f * a[i] // low-pass: gravity stays, hand movement goes
        val norm = sqrt((g[0] * g[0] + g[1] * g[1] + g[2] * g[2]).toDouble())
        tilt = Math.toDegrees(asin((g[2] / norm).coerceIn(-1.0, 1.0)))
        val dx = a[0] - g[0]
        val dy = a[1] - g[1]
        val dz = a[2] - g[2]
        val now = sqrt((dx * dx + dy * dy + dz * dz).toDouble())
        shake = if (shake == Double.MAX_VALUE) now else 0.8 * shake + 0.2 * now
    }
}
