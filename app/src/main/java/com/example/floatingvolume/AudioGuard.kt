package com.example.floatingvolume

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Strictly idempotent & crash-safe media audio silencer for DeviceAppLockOverlay.
 *
 * Guarantees:
 * - Captures prior STREAM_MUSIC mute/volume snapshot ONLY on inactive -> active transition.
 * - NEVER touches STREAM_VOICE_CALL or STREAM_ALARM.
 * - Restores prior volume ONLY when priorMuted == false (keeps already-muted phones muted).
 * - Persists audio_guard_snapshot.json (0600) in noBackupFilesDir/app_lock/ for crash recovery.
 */
class AudioGuard(
    private val context: Context,
    private val snapshotFile: File
) {
    /**
     * Pure-JVM testable state machine capturing transition invariants without Robolectric.
     */
    data class Snapshot(
        val active: Boolean,
        val priorMuted: Boolean,
        val priorVolume: Int,
        val streamType: Int = STREAM_MUSIC_ID,
        val didMuteStream: Boolean = false
    ) {
        fun toJsonString(): String = JSONObject().apply {
            put("active", active)
            put("priorMuted", priorMuted)
            put("priorVolume", priorVolume.coerceAtLeast(0))
            put("streamType", STREAM_MUSIC_ID)
            put("didMuteStream", didMuteStream)
        }.toString()

        companion object {
            const val STREAM_MUSIC_ID = 3 // AudioManager.STREAM_MUSIC

            fun fromJsonString(raw: String?): Snapshot? {
                if (raw.isNullOrBlank()) return null
                return runCatching {
                    val o = JSONObject(raw)
                    val active = o.optBoolean("active", false)
                    val muted = o.optBoolean("priorMuted", false)
                    val vol = o.optInt("priorVolume", 0).coerceAtLeast(0)
                    val st = o.optInt("streamType", STREAM_MUSIC_ID)
                    val didMute = o.optBoolean("didMuteStream", !muted && active)
                    if (st != STREAM_MUSIC_ID) return null // Never restore call/alarm streams
                    Snapshot(
                        active = active,
                        priorMuted = muted,
                        priorVolume = vol,
                        streamType = STREAM_MUSIC_ID,
                        didMuteStream = didMute
                    )
                }.getOrNull()
            }
        }
    }

    class StateMachine {
        var active: Boolean = false
            private set
        var snapshot: Snapshot? = null
            private set

        /** Returns the newly captured snapshot ONLY on inactive -> active transition, else null (no-op). */
        fun engage(currentMuted: Boolean, currentVolume: Int): Snapshot? {
            if (active) return null
            val snap = Snapshot(
                active = true,
                priorMuted = currentMuted,
                priorVolume = currentVolume.coerceAtLeast(0),
                streamType = Snapshot.STREAM_MUSIC_ID,
                didMuteStream = false
            )
            active = true
            snapshot = snap
            return snap
        }

        /** Records whether the OS actually accepted muting STREAM_MUSIC so denied focus never corrupts restore. */
        fun markDidMuteStream(didMute: Boolean): Snapshot? {
            val cur = snapshot ?: return null
            if (!active) return null
            val updated = cur.copy(didMuteStream = didMute)
            snapshot = updated
            return updated
        }

        /** Returns the snapshot to restore on active -> inactive transition, else null (no-op). */
        fun release(): Snapshot? {
            if (!active) return null
            val snap = snapshot
            active = false
            snapshot = null
            return snap
        }

        fun loadRecovery(recovered: Snapshot?) {
            if (recovered != null && recovered.active) {
                active = true
                snapshot = recovered
            }
        }
    }

    private val lock = Any()
    private val machine = StateMachine()
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null

    fun isEngaged(): Boolean = synchronized(lock) { machine.active }

    /**
     * Restores any leftover crash-recovery snapshot if AccessibilityService died while muted.
     */
    fun recoverIfNeeded() {
        synchronized(lock) {
            if (machine.active) return
            val recovered = readSnapshotFile() ?: return
            if (recovered.active) {
                machine.loadRecovery(recovered)
                restoreAudioLocked(recovered)
                machine.release()
            }
            clearSnapshotFile()
        }
    }

    /**
     * Strictly idempotent: repeated calls while already active are safe no-ops.
     */
    fun engage() {
        synchronized(lock) {
            val am = audioManager ?: return
            val currentMuted = runCatching {
                am.isStreamMute(AudioManager.STREAM_MUSIC) || am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
            }.getOrDefault(false)
            val currentVol = runCatching {
                am.getStreamVolume(AudioManager.STREAM_MUSIC)
            }.getOrDefault(0)

            val captured = machine.engage(currentMuted, currentVol) ?: return
            persistSnapshotFile(captured)
            val focusGranted = requestExclusiveFocusLocked(am)
            var didMute = false
            if (!captured.priorMuted) {
                val mutedRes = runCatching {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                    val nowMuted = runCatching {
                        am.isStreamMute(AudioManager.STREAM_MUSIC) || am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
                    }.getOrDefault(focusGranted)
                    nowMuted
                }.getOrElse { err ->
                    if (err is SecurityException) {
                        false
                    } else {
                        runCatching {
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                            am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
                        }.getOrDefault(false)
                    }
                }
                didMute = mutedRes
            }
            if (!didMute && focusGranted) {
                runCatching {
                    focusRequest?.let { req -> am.abandonAudioFocusRequest(req) }
                }
                focusRequest = null
            }
            machine.markDidMuteStream(didMute)?.let { updated ->
                persistSnapshotFile(updated)
            }
            DeviceAppLockOverlay.notifyAudioGuardActive(true)
        }
    }

    /**
     * Safely restores STREAM_MUSIC mute/volume and abandons audio focus exactly once.
     */
    fun release() {
        synchronized(lock) {
            val toRestore = machine.release() ?: run {
                clearSnapshotFile()
                DeviceAppLockOverlay.notifyAudioGuardActive(false)
                return
            }
            restoreAudioLocked(toRestore)
            clearSnapshotFile()
            DeviceAppLockOverlay.notifyAudioGuardActive(false)
        }
    }

    private fun requestExclusiveFocusLocked(am: AudioManager): Boolean {
        return runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(true)
                .setAcceptsDelayedFocusGain(false)
                .build()
            val result = am.requestAudioFocus(req)
            if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                focusRequest = req
                true
            } else {
                focusRequest = null
                false
            }
        }.getOrDefault(false)
    }

    private fun restoreAudioLocked(snap: Snapshot) {
        val am = audioManager ?: return
        runCatching {
            focusRequest?.let { req -> am.abandonAudioFocusRequest(req) }
        }
        focusRequest = null
        // Only unmute & restore prior volume if WE actually muted STREAM_MUSIC and it was previously unmuted.
        if (!snap.priorMuted && snap.didMuteStream) {
            val currentlyMuted = runCatching {
                am.isStreamMute(AudioManager.STREAM_MUSIC) || am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
            }.getOrDefault(false)
            if (currentlyMuted) {
                runCatching {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                }
                runCatching {
                    val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, snap.priorVolume.coerceIn(0, maxVol), 0)
                }
            }
        }
    }

    private fun persistSnapshotFile(snap: Snapshot) {
        SecretBoundaryGuard.writePrivate0600Atomic(snapshotFile, snap.toJsonString())
    }

    private fun readSnapshotFile(): Snapshot? = runCatching {
        if (!snapshotFile.exists() || !snapshotFile.isFile) return null
        Snapshot.fromJsonString(snapshotFile.readText(StandardCharsets.UTF_8))
    }.getOrNull()

    private fun clearSnapshotFile() {
        runCatching { if (snapshotFile.exists()) snapshotFile.delete() }
    }
}
