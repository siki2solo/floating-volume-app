package com.example.floatingvolume

import android.content.Context

/**
 * Phase B core/full decoupling contracts.
 * Core provides zero-dependency no-op implementations; Full can bind rich optional subsystems
 * without coupling FloatingVolumeService or MainActivity directly to AI/ASR/AppLock/GameHub/Sketch.
 */
interface OverlayFeatureHooks {
    fun onOverlayStarted(context: Context) {}
    fun onOverlayStopped() {}
    fun onThemeChanged(isDark: Boolean) {}
    fun onScreenInteractiveChanged(interactive: Boolean) {}
    fun onMemoryTrim(level: Int) {}
    fun onCaptureVisibilityChanged(hidden: Boolean) {}
    fun isOptionalOrbActive(): Boolean = false
}

object NoOpOverlayFeatureHooks : OverlayFeatureHooks

interface TabRegistry {
    data class TabDescriptor(
        val id: String,
        val label: String,
        val isCore: Boolean
    )

    fun registeredTabs(): List<TabDescriptor>
    fun isTabAvailable(tabId: String): Boolean = registeredTabs().any { it.id == tabId }
}

object CoreTabRegistry : TabRegistry {
    private val coreTabs = listOf(
        TabRegistry.TabDescriptor(id = "home", label = "Home", isCore = true),
        TabRegistry.TabDescriptor(id = "customize", label = "Customize", isCore = true),
        TabRegistry.TabDescriptor(id = "more", label = "More", isCore = true)
    )

    override fun registeredTabs(): List<TabRegistry.TabDescriptor> = coreTabs
}

interface AppLockGate {
    fun isLocked(): Boolean = false
    fun isDuressSessionActive(): Boolean = false
    fun shouldHideSensitiveContent(): Boolean = false
    fun clearTransientSession() {}
}

object NoOpAppLockGate : AppLockGate
