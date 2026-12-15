package com.example.floatingvolume

import android.app.Application
import android.content.ComponentCallbacks2

/**
 * Process-level Application lifecycle hook ensuring Android memory trims
 * evict resident LLM / LiteRT-LM / EmbeddingGemma weights even when
 * FloatingVolumeService is stopped and only MainActivity (Chat/Models) is running.
 */
class FerriteApplication : Application() {

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            runCatching {
                AsmModelOrchestrator.getInstance(this).onTrimMemory(level)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        super.onLowMemory()
        runCatching {
            AsmModelOrchestrator.getInstance(this)
                .onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        }
    }
}
