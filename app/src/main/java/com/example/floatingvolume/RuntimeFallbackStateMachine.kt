package com.example.floatingvolume

enum class RuntimeBackend {
    NPU,
    GPU,
    CPU
}

data class FallbackState(
    val active: RuntimeBackend,
    val attempted: List<RuntimeBackend>,
    val lastReason: String = "",
    val exhausted: Boolean = false
)

enum class ComparePhase {
    IDLE,
    LOADING_A,
    RUNNING_A,
    UNLOADING_A,
    LOADING_B,
    RUNNING_B,
    DONE,
    CANCELLED,
    ERROR
}

data class CompareResult(
    val modelAId: String,
    val modelBId: String,
    val prompt: String,
    val outputA: String = "",
    val outputB: String = "",
    val ttftMsA: Long = 0L,
    val ttftMsB: Long = 0L,
    val tokPerSecA: Float = 0f,
    val tokPerSecB: Float = 0f,
    val peakRamMbA: Int = 0,
    val peakRamMbB: Int = 0,
    val winner: String = ""
)

object RuntimeFallbackStateMachine {

    fun initialChain(preferred: StudioDelegateMode, supportsNpu: Boolean): List<RuntimeBackend> {
        return when (preferred) {
            StudioDelegateMode.NPU -> if (supportsNpu) listOf(RuntimeBackend.NPU, RuntimeBackend.GPU, RuntimeBackend.CPU) else listOf(RuntimeBackend.GPU, RuntimeBackend.CPU)
            StudioDelegateMode.GPU -> listOf(RuntimeBackend.GPU, RuntimeBackend.CPU)
            StudioDelegateMode.CPU -> listOf(RuntimeBackend.CPU)
            StudioDelegateMode.AUTO -> if (supportsNpu) listOf(RuntimeBackend.NPU, RuntimeBackend.GPU, RuntimeBackend.CPU) else listOf(RuntimeBackend.GPU, RuntimeBackend.CPU)
        }
    }

    fun start(preferred: StudioDelegateMode, supportsNpu: Boolean): FallbackState {
        val chain = initialChain(preferred, supportsNpu)
        return FallbackState(active = chain.first(), attempted = listOf(chain.first()))
    }

    fun onFailure(
        current: FallbackState,
        preferred: StudioDelegateMode,
        supportsNpu: Boolean,
        reason: String
    ): FallbackState {
        val chain = initialChain(preferred, supportsNpu)
        val next = chain.firstOrNull { !current.attempted.contains(it) }
            ?: return current.copy(lastReason = reason, exhausted = true)
        return FallbackState(
            active = next,
            attempted = current.attempted + next,
            lastReason = reason,
            exhausted = false
        )
    }

    fun isLocalAiAvailableForFlavor(isFullFlavor: Boolean): Boolean = isFullFlavor

    /**
     * Strictly guarantees Model A is completely unloaded before Model B begins loading,
     * preventing dual-model OOM kills on 6-12 GB mobile devices.
     */
    fun runSequentialCompare(
        modelAId: String,
        modelBId: String,
        prompt: String,
        load: (String) -> Boolean,
        generate: (String, String) -> Triple<String, Long, Float>,
        unload: (String) -> Unit,
        sampleRamMb: () -> Int,
        isCancelled: () -> Boolean = { false },
        onPhase: (ComparePhase) -> Unit = {}
    ): CompareResult {
        onPhase(ComparePhase.LOADING_A)
        if (isCancelled() || !load(modelAId)) {
            onPhase(if (isCancelled()) ComparePhase.CANCELLED else ComparePhase.ERROR)
            return CompareResult(modelAId, modelBId, prompt)
        }
        onPhase(ComparePhase.RUNNING_A)
        val (outA, ttftA, tpsA) = generate(modelAId, prompt)
        val ramA = sampleRamMb()

        onPhase(ComparePhase.UNLOADING_A)
        unload(modelAId)

        if (isCancelled()) {
            onPhase(ComparePhase.CANCELLED)
            return CompareResult(modelAId, modelBId, prompt, outputA = outA, ttftMsA = ttftA, tokPerSecA = tpsA, peakRamMbA = ramA)
        }

        onPhase(ComparePhase.LOADING_B)
        if (!load(modelBId)) {
            onPhase(ComparePhase.ERROR)
            return CompareResult(modelAId, modelBId, prompt, outputA = outA, ttftMsA = ttftA, tokPerSecA = tpsA, peakRamMbA = ramA)
        }
        onPhase(ComparePhase.RUNNING_B)
        val (outB, ttftB, tpsB) = generate(modelBId, prompt)
        val ramB = sampleRamMb()
        unload(modelBId)

        onPhase(ComparePhase.DONE)
        return CompareResult(
            modelAId = modelAId,
            modelBId = modelBId,
            prompt = prompt,
            outputA = outA,
            outputB = outB,
            ttftMsA = ttftA,
            ttftMsB = ttftB,
            tokPerSecA = tpsA,
            tokPerSecB = tpsB,
            peakRamMbA = ramA,
            peakRamMbB = ramB
        )
    }
}
