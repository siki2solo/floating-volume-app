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
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        runCatching { FerriteAppIconCache.onTrimMemory(level) }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            runCatching {
                ZArchiverController.pruneStagingDirs(this, forceAll = false)
            }
            runCatching {
                AsmModelOrchestrator.getInstance(this).onTrimMemory(level)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        runCatching { FerriteAppIconCache.clear() }
        runCatching { ZArchiverController.pruneStagingDirs(this, forceAll = false) }
        runCatching {
            AsmModelOrchestrator.getInstance(this)
                .onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        }
    }
}
