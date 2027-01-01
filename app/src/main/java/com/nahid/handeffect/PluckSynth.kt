package com.nahid.handeffect

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Tiny Karplus-Strong plucked-string synth. No audio files, low latency:
 * the buffer for a note is generated once, cached, and played with a
 * static-mode AudioTrack.
 */
object PluckSynth {
    private const val SAMPLE_RATE = 44100
    private const val DURATION_SEC = 1.4
    private val cache = ConcurrentHashMap<Int, ShortArray>()

    // Rendering a note + building an AudioTrack used to run on the UI
    // thread (first pluck of each pitch = a visible hitch). Now it runs
    // on one background thread.
    private val audioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pluck-synth").apply { isDaemon = true }
    }

    fun pluck(freqHz: Double, velocity: Float = 0.9f) {
        audioExecutor.execute { pluckNow(freqHz, velocity) }
    }

    private fun pluckNow(freqHz: Double, velocity: Float) {
        val key = freqHz.roundToInt()
        val samples = cache.getOrPut(key) { render(freqHz) }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(samples.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        track.write(samples, 0, samples.size)
        track.setVolume(velocity.coerceIn(0.05f, 1f))
        track.setNotificationMarkerPosition(samples.size)
        track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(t: AudioTrack?) {
                t?.stop()
                t?.release()
            }
            override fun onPeriodicNotification(t: AudioTrack?) = Unit
        })
        track.play()
    }

    private fun render(freqHz: Double): ShortArray {
        val n = (SAMPLE_RATE * DURATION_SEC).toInt()
        val period = (SAMPLE_RATE / freqHz).roundToInt().coerceAtLeast(2)
        val ring = FloatArray(period) { Random.nextFloat() * 2f - 1f }
        val out = ShortArray(n)
        var idx = 0
        var prev = 0f
        for (i in 0 until n) {
            val cur = ring[idx]
            // Karplus-Strong: average with the next sample, slight damping.
            val next = ring[(idx + 1) % period]
            ring[idx] = 0.996f * 0.5f * (cur + next)
            idx = (idx + 1) % period
            // One-pole low-pass to soften the pick noise.
            prev += 0.55f * (cur - prev)
            val fade = if (i > n - 4000) (n - i) / 4000f else 1f
            out[i] = (prev * 0.85f * fade * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }
}
