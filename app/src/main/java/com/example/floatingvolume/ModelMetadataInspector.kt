package com.example.floatingvolume

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale

enum class ModelContainerFormat(val label: String) {
    GGUF("GGUF"),
    LITERT_LM("LiteRT-LM"),
    UNKNOWN("Unknown")
}

enum class ChipTargetTag(val id: String, val label: String) {
    GENERIC("generic", "Generic"),
    QUALCOMM_NPU("qualcomm_npu", "Snapdragon NPU"),
    GOOGLE_TENSOR("google_tensor", "Tensor"),
    MEDIATEK_NPU("mediatek_npu", "MediaTek")
}

enum class ModelCapabilityBadge(val label: String) {
    TEXT("Text"),
    VISION("Vision"),
    AUDIO("Audio"),
    TOOLS("Tools"),
    THINKING("Thinking"),
    EMBED("Embed"),
    ASR("ASR"),
    TTS("TTS"),
    NPU("NPU"),
    GPU("GPU"),
    CPU("CPU"),
    VERIFIED("Verified"),
    BYOM("BYOM")
}

data class ModelCapabilities(
    val supportsText: Boolean = true,
    val supportsVision: Boolean = false,
    val supportsAudio: Boolean = false,
    val supportsTools: Boolean = false,
    val supportsThinking: Boolean = false,
    val isEmbedder: Boolean = false,
    val isAsr: Boolean = false,
    val isTts: Boolean = false,
    val supportsNpu: Boolean = false,
    val supportsGpu: Boolean = true,
    val supportsCpu: Boolean = true,
    val ramTierGb: Int = 4,
    val isVerified: Boolean = false
) {
    fun toBadges(): List<ModelCapabilityBadge> {
        val list = mutableListOf<ModelCapabilityBadge>()
        if (supportsText && !isEmbedder && !isAsr && !isTts) list.add(ModelCapabilityBadge.TEXT)
        if (supportsVision) list.add(ModelCapabilityBadge.VISION)
        if (supportsAudio) list.add(ModelCapabilityBadge.AUDIO)
        if (supportsTools) list.add(ModelCapabilityBadge.TOOLS)
        if (supportsThinking) list.add(ModelCapabilityBadge.THINKING)
        if (isEmbedder) list.add(ModelCapabilityBadge.EMBED)
        if (isAsr) list.add(ModelCapabilityBadge.ASR)
        if (isTts) list.add(ModelCapabilityBadge.TTS)
        if (supportsNpu) list.add(ModelCapabilityBadge.NPU)
        if (supportsGpu) list.add(ModelCapabilityBadge.GPU)
        if (supportsCpu) list.add(ModelCapabilityBadge.CPU)
        list.add(if (isVerified) ModelCapabilityBadge.VERIFIED else ModelCapabilityBadge.BYOM)
        return list
    }
}

data class ModelMetadataReport(
    val format: ModelContainerFormat,
    val validHeader: Boolean,
    val ggufVersion: Int = 0,
    val tensorCount: Long = 0L,
    val modelName: String = "",
    val architecture: String = "",
    val contextLength: Int = 0,
    val embeddingLength: Int = 0,
    val quantLabel: String = "Unknown",
    val chatTemplateHint: String = "",
    val chipTag: ChipTargetTag = ChipTargetTag.GENERIC,
    val capabilities: ModelCapabilities = ModelCapabilities(),
    val warning: String = ""
)

object ModelMetadataInspector {

    const val MAX_HEADER_READ_BYTES = 8 * 1024 * 1024 // Strict 8 MiB safety cap
    private const val MAX_KV_ENTRIES = 1024
    private const val MAX_STRING_BYTES = 65536
    private const val MAX_ARRAY_SKIP = 131072
    private const val GGUF_MAGIC_LE = 0x46554747 // "GGUF" little-endian

    private const val TYPE_UINT8 = 0
    private const val TYPE_INT8 = 1
    private const val TYPE_UINT16 = 2
    private const val TYPE_INT16 = 3
    private const val TYPE_UINT32 = 4
    private const val TYPE_INT32 = 5
    private const val TYPE_FLOAT32 = 6
    private const val TYPE_BOOL = 7
    private const val TYPE_STRING = 8
    private const val TYPE_ARRAY = 9
    private const val TYPE_UINT64 = 10
    private const val TYPE_INT64 = 11
    private const val TYPE_FLOAT64 = 12

    fun inspectFile(file: File, isVerifiedCatalog: Boolean = false): ModelMetadataReport {
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            return ModelMetadataReport(
                format = ModelContainerFormat.UNKNOWN,
                validHeader = false,
                capabilities = ModelCapabilities(isVerified = isVerifiedCatalog),
                warning = "File does not exist or is empty"
            )
        }
        val lowerName = file.name.lowercase(Locale.US)
        if (lowerName.endsWith(".litertlm") || lowerName.endsWith(".task")) {
            return inspectLiteRtMetadata(file.name, file.length(), isVerifiedCatalog)
        }
        return runCatching {
            FileInputStream(file).use { fis ->
                BufferedInputStream(fis, 32 * 1024).use { bis ->
                    inspectStream(bis, file.name, file.length(), isVerifiedCatalog)
                }
            }
        }.getOrElse { err ->
            ModelMetadataReport(
                format = inferFormatFromName(file.name),
                validHeader = false,
                chipTag = detectChipTag(file.name),
                capabilities = ModelCapabilities(isVerified = isVerifiedCatalog),
                warning = "Header read failed: ${err.message ?: "I/O error"}"
            )
        }
    }

    fun inspectBytes(
        bytes: ByteArray,
        fileName: String,
        totalFileBytes: Long = bytes.size.toLong(),
        isVerifiedCatalog: Boolean = false
    ): ModelMetadataReport {
        val cappedLen = minOf(bytes.size, MAX_HEADER_READ_BYTES)
        val input = java.io.ByteArrayInputStream(bytes, 0, cappedLen)
        return inspectStream(input, fileName, totalFileBytes, isVerifiedCatalog)
    }

    fun inspectStream(
        input: InputStream,
        fileName: String,
        totalFileBytes: Long,
        isVerifiedCatalog: Boolean = false
    ): ModelMetadataReport {
        val lowerName = fileName.lowercase(Locale.US)
        if (lowerName.endsWith(".litertlm") || lowerName.endsWith(".task")) {
            return inspectLiteRtMetadata(fileName, totalFileBytes, isVerifiedCatalog)
        }

        val limited = BoundedCountingInputStream(input, MAX_HEADER_READ_BYTES)
        val magicBytes = ByteArray(4)
        if (!readFullySafe(limited, magicBytes)) {
            return ModelMetadataReport(
                format = inferFormatFromName(fileName),
                validHeader = false,
                chipTag = detectChipTag(fileName),
                capabilities = ModelCapabilities(isVerified = isVerifiedCatalog),
                warning = "Truncated file (shorter than 4-byte magic header)"
            )
        }

        val magicLe = ByteBuffer.wrap(magicBytes).order(ByteOrder.LITTLE_ENDIAN).int
        if (magicLe != GGUF_MAGIC_LE) {
            return ModelMetadataReport(
                format = inferFormatFromName(fileName),
                validHeader = false,
                chipTag = detectChipTag(fileName),
                capabilities = ModelCapabilities(
                    supportsGpu = true,
                    ramTierGb = estimateRamTierGb(totalFileBytes),
                    isVerified = isVerifiedCatalog
                ),
                warning = "Invalid GGUF magic header"
            )
        }

        var ggufVersion = 0
        var tensorCount = 0L
        var kvCount = 0L
        var modelName = ""
        var architecture = ""
        var contextLength = 0
        var embeddingLength = 0
        var fileType = -1
        var chatTemplateHint = ""
        var visionHint = lowerName.contains("vl") || lowerName.contains("vision") || lowerName.contains("mmproj")
        var audioHint = lowerName.contains("audio") || lowerName.contains("asr")
        var warning = ""

        try {
            ggufVersion = readIntLE(limited)
            if (ggufVersion !in 2..3) {
                return ModelMetadataReport(
                    format = ModelContainerFormat.GGUF,
                    validHeader = false,
                    ggufVersion = ggufVersion,
                    chipTag = detectChipTag(fileName),
                    capabilities = ModelCapabilities(isVerified = isVerifiedCatalog),
                    warning = "Unsupported GGUF version: $ggufVersion"
                )
            }
            tensorCount = readLongLE(limited)
            kvCount = readLongLE(limited)
            val safeKvCount = kvCount.coerceIn(0L, MAX_KV_ENTRIES.toLong()).toInt()
            if (kvCount > MAX_KV_ENTRIES) {
                warning = "Metadata KV count capped at $MAX_KV_ENTRIES (file declares $kvCount)"
            }

            for (idx in 0 until safeKvCount) {
                val key = readGgufString(limited) ?: break
                val valType = readIntLE(limited)
                val keyLower = key.lowercase(Locale.US)
                when (valType) {
                    TYPE_STRING -> {
                        val str = readGgufString(limited) ?: break
                        when {
                            keyLower == "general.name" -> modelName = str.take(128)
                            keyLower == "general.architecture" -> architecture = str.take(64)
                            keyLower == "tokenizer.chat_template" -> chatTemplateHint = classifyChatTemplate(str)
                        }
                        if (keyLower.contains("vision") || keyLower.contains("clip") || str.lowercase(Locale.US).contains("mmproj")) {
                            visionHint = true
                        }
                        if (keyLower.contains("audio") || keyLower.contains("whisper")) {
                            audioHint = true
                        }
                    }
                    TYPE_UINT32, TYPE_INT32 -> {
                        val v = readIntLE(limited)
                        when {
                            keyLower == "general.file_type" -> fileType = v
                            keyLower.endsWith(".context_length") && v > 0 -> contextLength = v
                            keyLower.endsWith(".embedding_length") && v > 0 -> embeddingLength = v
                        }
                    }
                    TYPE_UINT64, TYPE_INT64 -> {
                        val v = readLongLE(limited)
                        if (keyLower.endsWith(".context_length") && v in 1..2_000_000L) contextLength = v.toInt()
                        if (keyLower.endsWith(".embedding_length") && v in 1..131_072L) embeddingLength = v.toInt()
                    }
                    TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> limited.skipBytesSafe(1)
                    TYPE_UINT16, TYPE_INT16 -> limited.skipBytesSafe(2)
                    TYPE_FLOAT32 -> limited.skipBytesSafe(4)
                    TYPE_FLOAT64 -> limited.skipBytesSafe(8)
                    TYPE_ARRAY -> {
                        if (!skipGgufArray(limited)) {
                            warning = "Stopped scanning metadata at oversized array ($key)"
                            break
                        }
                    }
                    else -> {
                        warning = "Encountered unknown GGUF KV type $valType for '$key'"
                        break
                    }
                }
                if (limited.limitReached()) {
                    warning = "Header scan reached 8 MiB safety cap"
                    break
                }
            }
        } catch (_: EOFException) {
            warning = "Truncated GGUF metadata block; using partial header info"
        } catch (err: Exception) {
            warning = "Partial GGUF metadata read: ${err.message ?: "error"}"
        }

        val quantLabel = mapGgufFileType(fileType, fileName)
        val namePlusArch = "$fileName $modelName $architecture".lowercase(Locale.US)
        val thinking = namePlusArch.contains("qwen3") || namePlusArch.contains("gemma-4") ||
            namePlusArch.contains("gemma4") || namePlusArch.contains("lfm3") ||
            namePlusArch.contains("think") || namePlusArch.contains("minicpm5")
        val tools = namePlusArch.contains("function") || namePlusArch.contains("granite") ||
            namePlusArch.contains("ministral") || namePlusArch.contains("qwen3") ||
            namePlusArch.contains("gemma")
        val isEmbed = namePlusArch.contains("embed") || namePlusArch.contains("bge") || namePlusArch.contains("e5-")
        val isAsr = namePlusArch.contains("asr") || namePlusArch.contains("whisper")
        val isTts = namePlusArch.contains("tts") || namePlusArch.contains("kokoro")

        val caps = ModelCapabilities(
            supportsText = !isEmbed && !isAsr && !isTts,
            supportsVision = visionHint,
            supportsAudio = audioHint || isAsr || isTts,
            supportsTools = tools && !isEmbed && !isAsr && !isTts,
            supportsThinking = thinking && !isEmbed && !isAsr && !isTts,
            isEmbedder = isEmbed,
            isAsr = isAsr,
            isTts = isTts,
            supportsNpu = false,
            supportsGpu = true,
            supportsCpu = true,
            ramTierGb = estimateRamTierGb(totalFileBytes),
            isVerified = isVerifiedCatalog
        )

        return ModelMetadataReport(
            format = ModelContainerFormat.GGUF,
            validHeader = true,
            ggufVersion = ggufVersion,
            tensorCount = tensorCount,
            modelName = modelName.ifBlank { fileName.substringBeforeLast('.') },
            architecture = architecture.ifBlank { "unknown" },
            contextLength = if (contextLength > 0) contextLength else 4096,
            embeddingLength = embeddingLength,
            quantLabel = quantLabel,
            chatTemplateHint = chatTemplateHint.ifBlank { inferTemplateFromArch(architecture, fileName) },
            chipTag = detectChipTag(fileName),
            capabilities = caps,
            warning = warning
        )
    }

    fun inspectLiteRtMetadata(
        fileName: String,
        totalFileBytes: Long,
        isVerifiedCatalog: Boolean = false
    ): ModelMetadataReport {
        val lower = fileName.lowercase(Locale.US)
        val chipTag = detectChipTag(fileName)
        val isEmbed = lower.contains("embedding")
        val isAsr = lower.contains("asr") || lower.contains("whisper")
        val isTts = lower.contains("tts") || lower.contains("kokoro")
        val isVision = lower.contains("vision") || lower.contains("-vl") ||
            lower.contains("gemma-4") || lower.contains("medgemma") ||
            lower.contains("lfm3-vl") || lower.contains("minicpm")
        val isAudio = lower.contains("audio") || lower.contains("gemma-4") || isAsr || isTts
        val isThinking = lower.contains("gemma-4") || lower.contains("lfm3") ||
            lower.contains("qwen3") || lower.contains("minicpm5")
        val isTools = lower.contains("functiongemma") || lower.contains("gemma-4") ||
            lower.contains("granite") || lower.contains("qwen3") || lower.contains("ministral")
        val quant = when {
            lower.contains("int4") || lower.contains("q4") -> "INT4"
            lower.contains("int8") || lower.contains("q8") -> "INT8"
            lower.contains("fp16") || lower.contains("f16") -> "FP16"
            lower.contains("mixed") -> "MIXED INT4/8"
            else -> "LiteRT"
        }
        val ctxMatch = Regex("ekv(\\d+)|ctx(\\d+)").find(lower)
        val ctx = ctxMatch?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toIntOrNull() ?: 4096

        return ModelMetadataReport(
            format = ModelContainerFormat.LITERT_LM,
            validHeader = totalFileBytes > 1024L,
            modelName = fileName.substringBeforeLast('.'),
            architecture = when {
                lower.contains("gemma") -> "gemma"
                lower.contains("qwen") -> "qwen"
                lower.contains("lfm") -> "lfm"
                lower.contains("minicpm") -> "minicpm"
                lower.contains("mnn") -> "mnn"
                else -> "litert"
            },
            contextLength = ctx,
            quantLabel = quant,
            chatTemplateHint = inferTemplateFromArch("", fileName),
            chipTag = chipTag,
            capabilities = ModelCapabilities(
                supportsText = !isEmbed && !isAsr && !isTts,
                supportsVision = isVision,
                supportsAudio = isAudio,
                supportsTools = isTools && !isEmbed && !isAsr && !isTts,
                supportsThinking = isThinking && !isEmbed && !isAsr && !isTts,
                isEmbedder = isEmbed,
                isAsr = isAsr,
                isTts = isTts,
                supportsNpu = chipTag != ChipTargetTag.GENERIC,
                supportsGpu = true,
                supportsCpu = true,
                ramTierGb = estimateRamTierGb(totalFileBytes),
                isVerified = isVerifiedCatalog
            ),
            warning = if (totalFileBytes <= 1024L) "File appears truncated" else ""
        )
    }

    fun detectChipTag(fileName: String): ChipTargetTag {
        val lower = fileName.lowercase(Locale.US)
        return when {
            lower.contains("_qualcomm_npu") || lower.contains("qualcomm") || lower.contains("snapdragon") || lower.contains("sm8") -> ChipTargetTag.QUALCOMM_NPU
            lower.contains("_google_tensor_") || lower.contains("tensor") -> ChipTargetTag.GOOGLE_TENSOR
            lower.contains(".mediatek.") || lower.contains("mediatek") || lower.contains("dimensity") -> ChipTargetTag.MEDIATEK_NPU
            else -> ChipTargetTag.GENERIC
        }
    }

    fun estimateChipMismatchWarning(tag: ChipTargetTag, socModelOrHardware: String): String {
        if (tag == ChipTargetTag.GENERIC) return ""
        val soc = socModelOrHardware.lowercase(Locale.US)
        val matchesQualcomm = soc.contains("sm") || soc.contains("qcom") || soc.contains("snapdragon") || soc.contains("qualcomm")
        val matchesTensor = soc.contains("tensor") || soc.contains("gs1") || soc.contains("gs2") || soc.contains("gs3") || soc.contains("zuma")
        val matchesMediatek = soc.contains("mt6") || soc.contains("mediatek") || soc.contains("dimensity")
        return when (tag) {
            ChipTargetTag.QUALCOMM_NPU -> if (matchesQualcomm || soc.isBlank()) "" else "Built for Snapdragon NPU — may fall back to GPU/CPU on this chip"
            ChipTargetTag.GOOGLE_TENSOR -> if (matchesTensor || soc.isBlank()) "" else "Built for Google Tensor — may fall back to GPU/CPU on this chip"
            ChipTargetTag.MEDIATEK_NPU -> if (matchesMediatek || soc.isBlank()) "" else "Built for MediaTek NPU — may fall back to GPU/CPU on this chip"
            ChipTargetTag.GENERIC -> ""
        }
    }

    fun estimateRamTierGb(fileBytes: Long): Int {
        val gb = fileBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        return when {
            gb <= 0.6 -> 4
            gb <= 1.8 -> 6
            gb <= 3.5 -> 8
            gb <= 6.2 -> 12
            else -> 16
        }
    }

    fun mapGgufFileType(fileType: Int, fileName: String): String {
        return when (fileType) {
            0 -> "F32"
            1 -> "F16"
            2 -> "Q4_0"
            3 -> "Q4_1"
            7 -> "Q8_0"
            8 -> "Q8_1"
            10 -> "Q2_K"
            11 -> "Q3_K_S"
            12 -> "Q3_K_M"
            13 -> "Q3_K_L"
            14 -> "Q4_K_S"
            15 -> "Q4_K_M"
            16 -> "Q5_K_S"
            17 -> "Q5_K_M"
            18 -> "Q6_K"
            19 -> "IQ2_XXS"
            20 -> "IQ2_XS"
            21 -> "Q2_K_S"
            22 -> "IQ3_XS"
            23 -> "IQ3_XXS"
            24 -> "IQ1_S"
            25 -> "IQ4_NL"
            26 -> "IQ3_S"
            27 -> "IQ3_M"
            28 -> "IQ2_S"
            29 -> "IQ2_M"
            30 -> "IQ4_XS"
            else -> Regex("(IQ[0-9]_[A-Z]+|Q[0-9]_K_[SML]|Q[0-9]_[01KM]|F16|BF16)", RegexOption.IGNORE_CASE)
                .find(fileName)?.value?.uppercase(Locale.US) ?: "GGUF"
        }
    }

    private fun classifyChatTemplate(rawTemplate: String): String {
        val t = rawTemplate.lowercase(Locale.US)
        return when {
            t.contains("<start_of_turn>") -> "gemma"
            t.contains("<|im_start|>") -> "chatml"
            t.contains("<|start_header_id|>") -> "llama"
            t.contains("<|user|>") && t.contains("<|end|>") -> "phi"
            t.isNotBlank() -> "jinja"
            else -> ""
        }
    }

    private fun inferTemplateFromArch(arch: String, fileName: String): String {
        val combined = "$arch $fileName".lowercase(Locale.US)
        return when {
            combined.contains("gemma") -> "gemma"
            combined.contains("qwen") || combined.contains("lfm") || combined.contains("minicpm") -> "chatml"
            combined.contains("llama") || combined.contains("ministral") -> "llama"
            combined.contains("phi") -> "phi"
            else -> "auto"
        }
    }

    private fun inferFormatFromName(fileName: String): ModelContainerFormat {
        val lower = fileName.lowercase(Locale.US)
        return when {
            lower.endsWith(".gguf") -> ModelContainerFormat.GGUF
            lower.endsWith(".litertlm") || lower.endsWith(".task") -> ModelContainerFormat.LITERT_LM
            else -> ModelContainerFormat.UNKNOWN
        }
    }

    private fun readFullySafe(input: BoundedCountingInputStream, buf: ByteArray): Boolean {
        var offset = 0
        while (offset < buf.size) {
            val read = input.read(buf, offset, buf.size - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    private fun readIntLE(input: BoundedCountingInputStream): Int {
        val buf = ByteArray(4)
        if (!readFullySafe(input, buf)) throw EOFException()
        return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun readLongLE(input: BoundedCountingInputStream): Long {
        val buf = ByteArray(8)
        if (!readFullySafe(input, buf)) throw EOFException()
        return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).long
    }

    private fun readGgufString(input: BoundedCountingInputStream): String? {
        val lenLong = readLongLE(input)
        if (lenLong < 0L || lenLong > MAX_STRING_BYTES.toLong()) return null
        val buf = ByteArray(lenLong.toInt())
        if (!readFullySafe(input, buf)) throw EOFException()
        return String(buf, StandardCharsets.UTF_8)
    }

    private fun skipGgufArray(input: BoundedCountingInputStream): Boolean {
        val elemType = readIntLE(input)
        val count = readLongLE(input)
        if (count < 0L || count > MAX_ARRAY_SKIP.toLong()) return false
        val n = count.toInt()
        when (elemType) {
            TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> input.skipBytesSafe(n.toLong())
            TYPE_UINT16, TYPE_INT16 -> input.skipBytesSafe(n * 2L)
            TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> input.skipBytesSafe(n * 4L)
            TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> input.skipBytesSafe(n * 8L)
            TYPE_STRING -> {
                for (i in 0 until n) {
                    val strLen = readLongLE(input)
                    if (strLen < 0L || strLen > MAX_STRING_BYTES.toLong()) return false
                    input.skipBytesSafe(strLen)
                    if (input.limitReached()) return false
                }
            }
            else -> return false
        }
        return !input.limitReached()
    }

    private class BoundedCountingInputStream(
        private val delegate: InputStream,
        private val maxBytes: Int
    ) {
        private var consumed: Long = 0L

        fun read(buf: ByteArray, offset: Int, len: Int): Int {
            val remaining = maxBytes.toLong() - consumed
            if (remaining <= 0L) return -1
            val toRead = minOf(len.toLong(), remaining).toInt()
            val n = delegate.read(buf, offset, toRead)
            if (n > 0) consumed += n.toLong()
            return n
        }

        fun skipBytesSafe(bytes: Long) {
            var left = bytes
            val scratch = ByteArray(1024)
            while (left > 0L && consumed < maxBytes.toLong()) {
                val chunk = minOf(left, scratch.size.toLong(), maxBytes.toLong() - consumed).toInt()
                val n = delegate.read(scratch, 0, chunk)
                if (n < 0) throw EOFException()
                consumed += n.toLong()
                left -= n.toLong()
            }
        }

        fun limitReached(): Boolean = consumed >= maxBytes.toLong()
    }
}
