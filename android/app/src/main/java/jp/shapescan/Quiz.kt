package jp.shapescan

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.random.Random

/** 「この りったいの なまえは？」: the answer and two other solids, in a random order. */
fun quizChoices(answer: ShapeKind, random: Random): List<ShapeKind> =
    ((ShapeKind.entries - answer).shuffled(random).take(2) + answer).shuffled(random)

/** The quiz sounds, made on the spot: a rising-falling chime when right, a low buzz when wrong. */
object Chime {
    private const val RATE = 22050
    private val RIGHT = listOf(1318.5 to 0.16, 1046.5 to 0.6) // ピンポーン (E6, C6)
    private val WRONG = listOf(196.0 to 0.16, 0.0 to 0.06, 196.0 to 0.32) // ブッブー

    fun right() = play(samples(RIGHT, square = false))
    fun wrong() = play(samples(WRONG, square = true))

    /** 16-bit mono samples for (frequency Hz, seconds) notes; 0 Hz is a rest. */
    fun samples(notes: List<Pair<Double, Double>>, square: Boolean): ShortArray {
        val out = ShortArray(notes.sumOf { (_, seconds) -> (seconds * RATE).toInt() })
        var i = 0
        for ((hz, seconds) in notes) {
            val n = (seconds * RATE).toInt()
            for (k in 0 until n) {
                val t = k.toDouble() / RATE
                val wave = sin(2 * PI * hz * t).let { if (square) sign(it) * 0.45 else it }
                val envelope = min(1.0, k / (0.005 * RATE)) * exp(-3.0 * t / seconds) // no click, then fade
                out[i++] = (wave * envelope * 0.6 * Short.MAX_VALUE).toInt().toShort()
            }
        }
        return out
    }

    private fun play(pcm: ShortArray) {
        runCatching { // a missing sound must never stop the quiz
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            track.write(pcm, 0, pcm.size)
            track.notificationMarkerPosition = pcm.size
            track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                override fun onMarkerReached(t: AudioTrack) = t.release()
                override fun onPeriodicNotification(t: AudioTrack) = Unit
            })
            track.play()
        }
    }
}
