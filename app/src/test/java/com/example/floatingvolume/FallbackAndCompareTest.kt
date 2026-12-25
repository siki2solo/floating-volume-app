package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FallbackAndCompareTest {

    @Test
    fun fallsBackFromNpuToGpuToCpuAndExhaustsCleanly() {
        var state = RuntimeFallbackStateMachine.start(StudioDelegateMode.AUTO, supportsNpu = true)
        assertEquals(RuntimeBackend.NPU, state.active)
        assertFalse(state.exhausted)

        state = RuntimeFallbackStateMachine.onFailure(state, StudioDelegateMode.AUTO, true, "NPU unavailable")
        assertEquals(RuntimeBackend.GPU, state.active)

        state = RuntimeFallbackStateMachine.onFailure(state, StudioDelegateMode.AUTO, true, "GPU 3s 0-token timeout")
        assertEquals(RuntimeBackend.CPU, state.active)

        state = RuntimeFallbackStateMachine.onFailure(state, StudioDelegateMode.AUTO, true, "OOM")
        assertTrue(state.exhausted)
    }

    @Test
    fun sequentialCompareUnloadsModelABeforeLoadingModelB() {
        val events = mutableListOf<String>()
        val result = RuntimeFallbackStateMachine.runSequentialCompare(
            modelAId = "modelA",
            modelBId = "modelB",
            prompt = "Hello",
            load = { id -> events.add("load:$id"); true },
            generate = { id, _ -> events.add("gen:$id"); Triple("out:$id", 120L, 18.5f) },
            unload = { id -> events.add("unload:$id") },
            sampleRamMb = { 1024 }
        )
        assertEquals(
            listOf("load:modelA", "gen:modelA", "unload:modelA", "load:modelB", "gen:modelB", "unload:modelB"),
            events
        )
        assertEquals("out:modelA", result.outputA)
        assertEquals("out:modelB", result.outputB)
    }

    @Test
    fun socThreadRecommendationsAndFlavorGateWorkSafely() {
        assertEquals(4, SocTopologyHelper.computeRecommendedThreads(8, 4, 4, isThermallyThrottled = false))
        assertEquals(4, SocTopologyHelper.computeRecommendedThreads(8, 4, 4, isThermallyThrottled = true))
        assertTrue(RuntimeFallbackStateMachine.isLocalAiAvailableForFlavor(isFullFlavor = true))
        assertFalse(RuntimeFallbackStateMachine.isLocalAiAvailableForFlavor(isFullFlavor = false))
    }
}
