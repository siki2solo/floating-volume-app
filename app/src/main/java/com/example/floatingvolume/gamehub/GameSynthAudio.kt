package com.example.floatingvolume.gamehub

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Zero-dependency 16-bit mono 22050Hz procedural PCM audio synthesizer for Ferrite Game Hub.
 * Respects independent SFX and Haptics toggles saved in ferrite_game_hub SharedPreferences.
 */
object GameSynthAudio {

    private const val SAMPLE_RATE = 22050
    private const val MAX_CONCURRENT_TRACKS = 5
    private const val KEY_SFX_ENABLED = "gamehub_sfx_enabled"
    private const val KEY_HAPTICS_ENABLED = "gamehub_haptics_enabled"

    sealed class SoundEvent {
        object Swipe : SoundEvent()
        data class MergeStep(val tier: Int) : SoundEvent()
        object Victory2048 : SoundEvent()
        object SnakeEat : SoundEvent()
        object SnakeGolden : SoundEvent()
        object SnakeFrost : SoundEvent()
        object SnakeLevelUp : SoundEvent()
        object SnakeCrash : SoundEvent()
        data class PegPing(val colNorm: Float) : SoundEvent()
        data class BucketHit(val mult: Int) : SoundEvent()
        object FeverStart : SoundEvent()
        data class BrickHit(val hpLeft: Int) : SoundEvent()
        object PaddleHit : SoundEvent()
        object PowerUpGet : SoundEvent()
        object LaserShot : SoundEvent()
        object ShieldBounce : SoundEvent()
        object LifeLost : SoundEvent()
        object LevelClear : SoundEvent()
        object ReactGo : SoundEvent()
        object ReactFalse : SoundEvent()
        object ReactPb : SoundEvent()
        object CountdownTick : SoundEvent()
        object CountdownGo : SoundEvent()
    }

    private enum class Wave { SINE, TRIANGLE, SQUARE }

    private val handler = Handler(Looper.getMainLooper())
    private val activeTracks = ArrayList<AudioTrack>(MAX_CONCURRENT_TRACKS)
    private val trackLock = Any()

    @Volatile
    private var cachedSfxEnabled: Boolean? = null

    @Volatile
    private var cachedHapticsEnabled: Boolean? = null

    fun isSfxEnabled(context: Context): Boolean {
        cachedSfxEnabled?.let { return it }
        val valPref = context.applicationContext
            .getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SFX_ENABLED, true)
        cachedSfxEnabled = valPref
        return valPref
    }

    fun setSfxEnabled(context: Context, enabled: Boolean) {
        cachedSfxEnabled = enabled
        context.applicationContext
            .getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SFX_ENABLED, enabled)
            .apply()
        if (!enabled) releaseAll()
    }

    fun isHapticsEnabled(context: Context): Boolean {
        cachedHapticsEnabled?.let { return it }
        val valPref = context.applicationContext
            .getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HAPTICS_ENABLED, true)
        cachedHapticsEnabled = valPref
        return valPref
    }

    fun setHapticsEnabled(context: Context, enabled: Boolean) {
        cachedHapticsEnabled = enabled
        context.applicationContext
            .getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HAPTICS_ENABLED, enabled)
            .apply()
    }

    fun vibrateIfEnabled(context: Context, durationMs: Long = 16L) {
        if (!isHapticsEnabled(context)) return
        CrosshairOverlayController.vibrateTick(context, durationMs)
    }

    fun play(context: Context, event: SoundEvent) {
        if (!isSfxEnabled(context)) return
        runCatching {
            val pcm = synthesize(event) ?: return
            playPcm(pcm)
        }
    }

    fun releaseAll() {
        synchronized(trackLock) {
            for (track in activeTracks) {
                runCatching {
                    track.pause()
                    track.flush()
                    track.release()
                }
            }
            activeTracks.clear()
        }
    }

    private fun playPcm(samples: ShortArray) {
        if (samples.isEmpty()) return
        val bufferBytes = samples.size * 2
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val track = AudioTrack(
            attrs,
            format,
            bufferBytes,
            AudioTrack.MODE_STATIC,
            android.media.AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            return
        }
        track.write(samples, 0, samples.size)

        synchronized(trackLock) {
            while (activeTracks.size >= MAX_CONCURRENT_TRACKS) {
                val oldest = activeTracks.removeAt(0)
                runCatching {
                    oldest.stop()
                    oldest.release()
                }
            }
            activeTracks.add(track)
        }

        track.play()
        val durationMs = ((samples.size * 1000L) / SAMPLE_RATE) + 45L
        handler.postDelayed({
            synchronized(trackLock) {
                if (activeTracks.remove(track)) {
                    runCatching {
                        track.stop()
                        track.release()
                    }
                }
            }
        }, durationMs)
    }

    private fun synthesize(event: SoundEvent): ShortArray? {
        return when (event) {
            SoundEvent.Swipe -> sweep(260f, 390f, 45, 0.22f, Wave.SINE)
            is SoundEvent.MergeStep -> {
                val f0 = (330f * Math.pow(1.09, event.tier.coerceIn(0, 12).toDouble())).toFloat()
                sweep(f0, f0 * 1.25f, 85, 0.34f, Wave.TRIANGLE)
            }
            SoundEvent.Victory2048 -> arpeggio(floatArrayOf(523.25f, 659.25f, 783.99f, 1046.5f), 75, 0.36f, Wave.TRIANGLE)
            SoundEvent.SnakeEat -> sweep(520f, 880f, 75, 0.34f, Wave.TRIANGLE)
            SoundEvent.SnakeGolden -> arpeggio(floatArrayOf(784f, 987.77f, 1318.5f), 65, 0.36f, Wave.TRIANGLE)
            SoundEvent.SnakeFrost -> sweep(960f, 540f, 120, 0.32f, Wave.SINE)
            SoundEvent.SnakeLevelUp -> arpeggio(floatArrayOf(440f, 554.37f, 659.25f, 880f), 60, 0.34f, Wave.TRIANGLE)
            SoundEvent.SnakeCrash -> sweep(280f, 72f, 210, 0.42f, Wave.SQUARE)
            is SoundEvent.PegPing -> {
                val idx = (event.colNorm.coerceIn(0f, 0.99f) * PENTATONIC_HZ.size).toInt()
                sweep(PENTATONIC_HZ[idx], PENTATONIC_HZ[idx] * 1.03f, 55, 0.28f, Wave.SINE)
            }
            is SoundEvent.BucketHit -> {
                val notes = if (event.mult >= 3) floatArrayOf(587.33f, 880f, 1174.66f) else floatArrayOf(523.25f, 783.99f)
                arpeggio(notes, 65, 0.35f, Wave.TRIANGLE)
            }
            SoundEvent.FeverStart -> arpeggio(floatArrayOf(523.25f, 659.25f, 783.99f, 1046.5f, 1318.5f), 55, 0.38f, Wave.TRIANGLE)
            is SoundEvent.BrickHit -> {
                val base = if (event.hpLeft <= 0) 640f else 420f
                sweep(base, base * 1.18f, 60, 0.32f, Wave.TRIANGLE)
            }
            SoundEvent.PaddleHit -> sweep(300f, 430f, 55, 0.30f, Wave.SINE)
            SoundEvent.PowerUpGet -> arpeggio(floatArrayOf(587.33f, 739.99f, 987.77f), 60, 0.36f, Wave.TRIANGLE)
            SoundEvent.LaserShot -> sweep(1150f, 380f, 65, 0.24f, Wave.SQUARE)
            SoundEvent.ShieldBounce -> sweep(220f, 560f, 95, 0.32f, Wave.SINE)
            SoundEvent.LifeLost -> sweep(360f, 110f, 200, 0.38f, Wave.SQUARE)
            SoundEvent.LevelClear -> arpeggio(floatArrayOf(523.25f, 659.25f, 783.99f, 1046.5f), 75, 0.38f, Wave.TRIANGLE)
            SoundEvent.ReactGo -> sweep(880f, 920f, 55, 0.30f, Wave.SINE)
            SoundEvent.ReactFalse -> sweep(185f, 120f, 160, 0.36f, Wave.SQUARE)
            SoundEvent.ReactPb -> arpeggio(floatArrayOf(659.25f, 880f, 1318.5f), 65, 0.36f, Wave.TRIANGLE)
            SoundEvent.CountdownTick -> sweep(520f, 520f, 55, 0.26f, Wave.SINE)
            SoundEvent.CountdownGo -> sweep(980f, 1120f, 110, 0.36f, Wave.TRIANGLE)
        }
    }

    private fun sweep(startHz: Float, endHz: Float, durationMs: Int, gain: Float, wave: Wave): ShortArray {
        val count = ((SAMPLE_RATE * durationMs) / 1000).coerceAtLeast(64)
        val out = ShortArray(count)
        var phase = 0.0
        val attackSamples = (count * 0.08f).coerceAtLeast(8f)
        for (i in 0 until count) {
            val t = i.toFloat() / count
            val freq = startHz + (endHz - startHz) * t
            phase += 2.0 * PI * freq / SAMPLE_RATE
            val env = if (i < attackSamples) i / attackSamples else exp((-3.6f * (t - 0.08f)).toDouble()).toFloat()
            val s = sampleWave(wave, phase) * env * gain
            out[i] = (s * 32767f).roundToInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun arpeggio(notesHz: FloatArray, stepMs: Int, gain: Float, wave: Wave): ShortArray {
        val stepCount = ((SAMPLE_RATE * stepMs) / 1000).coerceAtLeast(64)
        val out = ShortArray(stepCount * notesHz.size)
        for (nIdx in notesHz.indices) {
            val seg = sweep(notesHz[nIdx], notesHz[nIdx] * 1.01f, stepMs, gain, wave)
            System.arraycopy(seg, 0, out, nIdx * stepCount, seg.size)
        }
        return out
    }

    private fun sampleWave(wave: Wave, phaseRad: Double): Float {
        return when (wave) {
            Wave.SINE -> sin(phaseRad).toFloat()
            Wave.TRIANGLE -> ((2.0 / PI) * kotlin.math.asin(sin(phaseRad))).toFloat()
            Wave.SQUARE -> if (sin(phaseRad) >= 0.0) 0.65f else -0.65f
        }
    }

    private val PENTATONIC_HZ = floatArrayOf(440f, 493.88f, 554.37f, 659.25f, 739.99f, 880f)
}
