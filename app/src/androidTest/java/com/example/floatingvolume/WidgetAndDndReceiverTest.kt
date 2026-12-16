package com.example.floatingvolume

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WidgetAndDndReceiverTest {

    private lateinit var appContext: Context

    @Before
    fun setUp() {
        appContext = ApplicationProvider.getApplicationContext()
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        prefs.edit().clear().commit()
        val presets = JSONArray().apply {
            put(JSONObject().apply {
                put("id", "stealth")
                put("name", "Stealth")
                put("widthDp", 14)
                put("heightDp", 76)
                put("transparencyPct", 45)
                put("colorHex", "#38BDF8")
                put("audioStream", FloatingVolumeService.STREAM_MUSIC)
                put("maxVolumeLimitPct", 75)
            })
        }
        prefs.edit().putString(FloatingVolumeService.KEY_PRESETS_JSON, presets.toString()).commit()
    }

    @Test
    fun automationReceiver_appliesPresetAndSetsSleepTimerAndExtraDim() {
        val receiver = AutomationActionReceiver()
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)

        receiver.onReceive(appContext, Intent(AutomationActionReceiver.ACTION_TASKER_APPLY_PRESET).apply {
            putExtra(AutomationActionReceiver.EXTRA_PRESET_ID, "stealth")
        })
        assertEquals("stealth", prefs.getString("active_preset_id", ""))
        assertEquals(75, prefs.getInt(FloatingVolumeService.KEY_MAX_VOLUME_LIMIT_PCT, 100))

        receiver.onReceive(appContext, Intent(AutomationActionReceiver.ACTION_TASKER_SET_SLEEP_TIMER).apply {
            putExtra(AutomationActionReceiver.EXTRA_MINUTES, 25)
        })
        assertEquals(25, prefs.getInt(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES, 0))
        assertTrue(prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L) > System.currentTimeMillis())

        receiver.onReceive(appContext, Intent(AutomationActionReceiver.ACTION_TASKER_TOGGLE_EXTRA_DIM).apply {
            putExtra(AutomationActionReceiver.EXTRA_ENABLED, true)
        })
        assertTrue(prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false))
    }

    @Test
    fun sleepTimerWidget_togglesAndExtends15MinutesWhenServiceIdle() {
        val widget = FloatingSleepTimerWidgetProvider()
        val prefs = FloatingVolumeService.openCanonicalPrefs(appContext)
        prefs.edit().putInt(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES, 20).commit()

        widget.onReceive(appContext, Intent(FloatingSleepTimerWidgetProvider.ACTION_SLEEP_WIDGET_TOGGLE))
        val firstEnd = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        assertTrue(firstEnd > System.currentTimeMillis())

        widget.onReceive(appContext, Intent(FloatingSleepTimerWidgetProvider.ACTION_SLEEP_WIDGET_EXTEND_15M))
        val extendedEnd = prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, 0L)
        assertTrue(extendedEnd >= firstEnd + 14 * 60_000L)

        widget.onReceive(appContext, Intent(FloatingSleepTimerWidgetProvider.ACTION_SLEEP_WIDGET_TOGGLE))
        assertEquals(0L, prefs.getLong(FloatingVolumeService.KEY_SLEEP_TIMER_END_MS, -1L))
    }
}
