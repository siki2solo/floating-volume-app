package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelStudioProfileStoreTest {

    @Test
    fun isolatesProfilesPerModelKeyAndClampsValues() {
        var backing = ""
        val store = ModelStudioProfileStore(
            loadJson = { backing },
            saveJson = { backing = it }
        )
        val a = store.saveProfile(
            ModelStudioProfile(
                modelKey = "model_a",
                temperature = 9.0f,
                minP = -0.5f,
                nBatch = 4096,
                nUbatch = 5000,
                contextWindow = 100
            )
        )
        val b = store.saveProfile(ModelStudioProfile(modelKey = "model_b", temperature = 0.25f))

        assertEquals(2.0f, a.temperature, 0.001f)
        assertEquals(0.0f, a.minP, 0.001f)
        assertEquals(2048, a.nBatch)
        assertEquals(2048, a.nUbatch)
        assertEquals(512, a.contextWindow)
        assertNotEquals(store.getProfile("model_a").temperature, store.getProfile("model_b").temperature)
        assertEquals(0.25f, b.temperature, 0.001f)
    }

    @Test
    fun appliesPresetsAndRecoversFromCorruptJson() {
        var backing = "{not valid json"
        val store = ModelStudioProfileStore(
            loadJson = { backing },
            saveJson = { backing = it }
        )
        val codePreset = store.applyPreset("gemma-4-e2b", StudioPreset.CODE_STRICT, baseThreads = 6)
        assertEquals(StudioPreset.CODE_STRICT, codePreset.preset)
        assertEquals(0.15f, codePreset.temperature, 0.001f)
        assertEquals(CorePinMode.PERFORMANCE, codePreset.corePinMode)

        val cool = store.applyPreset("gemma-4-e2b", StudioPreset.ULTRA_COOL, baseThreads = 6)
        assertEquals(StudioDelegateMode.CPU, cool.delegateMode)
        assertEquals(KvCachePrecision.Q4_0, cool.kvCachePrecision)
        assertTrue(cool.estimateKvRamMb() >= 8)

        store.resetToRecommended("gemma-4-e2b", recommendedThreads = 4)
        assertTrue(store.allKeys().isEmpty())
    }
}
