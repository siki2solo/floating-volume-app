package com.example.floatingvolume

import android.content.Context
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.util.Locale

data class SocTopologyInfo(
    val socName: String,
    val totalCores: Int,
    val bigCoreCount: Int,
    val littleCoreCount: Int,
    val recommendedThreads: Int,
    val recommendedPinMode: CorePinMode,
    val thermalStatusLabel: String,
    val chipTag: ChipTargetTag
)

object SocTopologyHelper {

    fun probe(context: Context? = null): SocTopologyInfo {
        val socName = readSocName()
        val coreFreqs = readCpuMaxFreqsKhz()
        val total = maxOf(Runtime.getRuntime().availableProcessors(), coreFreqs.size, 1)
        val (big, little) = splitBigLittle(coreFreqs, total)
        val thermalStatus = readThermalStatus(context)
        val recommendedThreads = computeRecommendedThreads(total, big, little, thermalStatus >= 3)
        val pinMode = when {
            thermalStatus >= 3 -> CorePinMode.EFFICIENCY
            big in 2..6 -> CorePinMode.PERFORMANCE
            else -> CorePinMode.AUTO
        }
        val label = when (thermalStatus) {
            0 -> "Nominal"
            1 -> "Light"
            2 -> "Moderate"
            3 -> "Severe"
            4 -> "Critical"
            5 -> "Emergency"
            6 -> "Shutdown"
            else -> "Unknown"
        }
        return SocTopologyInfo(
            socName = socName,
            totalCores = total,
            bigCoreCount = big,
            littleCoreCount = little,
            recommendedThreads = recommendedThreads,
            recommendedPinMode = pinMode,
            thermalStatusLabel = label,
            chipTag = detectDeviceChipTag(socName)
        )
    }

    fun computeRecommendedThreads(
        totalCores: Int,
        bigCores: Int,
        littleCores: Int,
        isThermallyThrottled: Boolean
    ): Int {
        val safeTotal = totalCores.coerceIn(1, 16)
        if (isThermallyThrottled) {
            return littleCores.coerceIn(2, 4).coerceAtMost(safeTotal)
        }
        val target = when {
            bigCores >= 4 -> bigCores.coerceAtMost(6)
            bigCores in 1..3 -> (bigCores + 1).coerceAtMost(4)
            else -> (safeTotal / 2).coerceAtLeast(2)
        }
        return target.coerceIn(1, safeTotal.coerceAtMost(8))
    }

    fun splitBigLittle(maxFreqsKhz: List<Long>, fallbackTotal: Int): Pair<Int, Int> {
        if (maxFreqsKhz.size < 2) {
            val total = fallbackTotal.coerceAtLeast(1)
            val big = (total / 2).coerceAtLeast(1)
            return Pair(big, (total - big).coerceAtLeast(0))
        }
        val maxFreq = maxFreqsKhz.maxOrNull() ?: 0L
        val minFreq = maxFreqsKhz.minOrNull() ?: 0L
        if (maxFreq <= 0L || maxFreq - minFreq < 150_000L) {
            val big = (maxFreqsKhz.size / 2).coerceAtLeast(1)
            return Pair(big, maxFreqsKhz.size - big)
        }
        val threshold = minFreq + ((maxFreq - minFreq) * 45L) / 100L
        val big = maxFreqsKhz.count { it >= threshold }.coerceAtLeast(1)
        return Pair(big, (maxFreqsKhz.size - big).coerceAtLeast(0))
    }

    fun detectDeviceChipTag(socName: String): ChipTargetTag {
        val lower = socName.lowercase(Locale.US)
        return when {
            lower.contains("sm8") || lower.contains("sm7") || lower.contains("snapdragon") || lower.contains("qualcomm") || lower.contains("qcom") -> ChipTargetTag.QUALCOMM_NPU
            lower.contains("tensor") || lower.contains("gs1") || lower.contains("gs2") || lower.contains("gs3") || lower.contains("zuma") -> ChipTargetTag.GOOGLE_TENSOR
            lower.contains("mt6") || lower.contains("dimensity") || lower.contains("mediatek") -> ChipTargetTag.MEDIATEK_NPU
            else -> ChipTargetTag.GENERIC
        }
    }

    private fun readSocName(): String {
        val model = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.orEmpty().trim()
        } else {
            ""
        }
        if (model.isNotEmpty() && !model.equals("unknown", ignoreCase = true)) return model
        return Build.HARDWARE.orEmpty().ifBlank { "Unknown SoC" }
    }

    private fun readCpuMaxFreqsKhz(): List<Long> {
        val out = mutableListOf<Long>()
        for (i in 0 until 16) {
            val file = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
            if (!file.exists()) {
                if (i >= 4) break
                continue
            }
            val khz = runCatching { file.readText().trim().toLong() }.getOrDefault(0L)
            if (khz > 0L) out.add(khz)
        }
        return out
    }

    private fun readThermalStatus(context: Context?): Int {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.currentThermalStatus ?: 0
        }.getOrDefault(0)
    }
}
