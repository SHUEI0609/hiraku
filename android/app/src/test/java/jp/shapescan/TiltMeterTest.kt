package jp.shapescan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class TiltMeterTest {
    private fun held(degreesDown: Double, wobble: Double = 0.0, samples: Int = 200): TiltMeter {
        val meter = TiltMeter()
        val a = Math.toRadians(degreesDown)
        repeat(samples) { i ->
            // Accelerometer at rest reads +g "up" in device axes: y up the screen, z out of the screen.
            val shake = if (i % 2 == 0) wobble else -wobble
            meter.update(floatArrayOf(shake.toFloat(), (9.81 * cos(a)).toFloat(), (9.81 * sin(a)).toFloat()))
        }
        return meter
    }

    @Test
    fun uprightIsLevel() = assertEquals(0.0, held(0.0).tilt, 0.01)

    @Test
    fun lookingDownAtTheTable() {
        assertEquals(25.0, held(25.0).tilt, 0.01)
        assertEquals(90.0, held(90.0).tilt, 0.01)
    }

    @Test
    fun shakingIsNotStill() {
        assertTrue(held(20.0).shake < 0.05)
        assertTrue(held(20.0, wobble = 1.5).shake > 0.35)
        assertEquals(20.0, held(20.0, wobble = 1.5).tilt, 0.5) // gravity survives the shake
    }
}
