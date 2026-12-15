package jp.shapescan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QuizTest {
    @Test
    fun threeDifferentChoicesWithTheAnswer() {
        for (answer in ShapeKind.entries) for (seed in 0 until 20) {
            val choices = quizChoices(answer, Random(seed))
            assertEquals(3, choices.size)
            assertEquals(3, choices.toSet().size)
            assertTrue(answer in choices)
        }
    }

    @Test
    fun soundsHaveTheirLengthAndAreNotSilent() {
        val pcm = Chime.samples(listOf(1000.0 to 0.1, 0.0 to 0.05), square = false)
        assertEquals((0.1 * 22050).toInt() + (0.05 * 22050).toInt(), pcm.size)
        assertTrue(pcm.take(2205).any { it > 5000 })
        assertTrue(pcm.drop(2205).all { it.toInt() == 0 }) // the rest is silent
    }
}
