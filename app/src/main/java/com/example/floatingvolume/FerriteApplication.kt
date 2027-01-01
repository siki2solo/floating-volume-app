package com.example.floatingvolume

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.StrictMode

/**
 * Process-level Application lifecycle hook ensuring Android memory trims
 * evict resident LLM / LiteRT-LM / EmbeddingGemma weights even when
 * FloatingVolumeService is stopped and only MainActivity (Chat/Models) is running.
 */
class FerriteApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        CrashLogStore.install(this)
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .detectNetwork()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .detectActivityLeaks()
                    .penaltyLog()
                    .build()
            )
        }
        FerriteExecutors.executeIo {
            runCatching { ZArchiverController.pruneStagingDirs(this, forceAll = true) }
            runCatching { VoiceLabController.pruneVoiceLabClips(this, keepCount = SharedMicFanOutCore.MAX_SAVED_CLIPS) }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val decision = MemoryPressureAndroidHelper.evaluate(this, level)
        if (decision.trimIconCache) {
            runCatching { FerriteAppIconCache.onTrimMemory(level) }
        }
        if (decision.trimThumbnails) {
            runCatching { FilesThumbnailLoader.onTrimMemory(level) }
        }
        if (decision.pruneStaging || TrimMemoryCompat.shouldTrimBackgroundCaches(level)) {
            FerriteExecutors.executeIo {
                runCatching { ZArchiverController.pruneStagingDirs(this, forceAll = false) }
                runCatching { VoiceLabController.pruneVoiceLabClips(this, keepCount = SharedMicFanOutCore.MAX_SAVED_CLIPS) }
            }
        }
        if (decision.unloadHeavyModels || TrimMemoryCompat.shouldTrimBackgroundCaches(level)) {
            FerriteExecutors.executeIo {
                runCatching { AsmModelOrchestrator.getInstance(this).onTrimMemory(level) }
                runCatching { NativeAsrBridge.onHostMemoryPressure(critical = decision.unloadHeavyModels) }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { FerriteAppIconCache.clear() }
        runCatching { FilesThumbnailLoader.clearCache() }
        FerriteExecutors.executeIo {
            runCatching { ZArchiverController.pruneStagingDirs(this, forceAll = false) }
            runCatching { VoiceLabController.pruneVoiceLabClips(this, keepCount = SharedMicFanOutCore.MAX_SAVED_CLIPS) }
            runCatching {
                AsmModelOrchestrator.getInstance(this)
                    .onTrimMemory(MemoryPressureGuard.LEVEL_COMPLETE)
            }
            runCatching { NativeAsrBridge.onHostMemoryPressure(critical = true) }
        }
    }
}
