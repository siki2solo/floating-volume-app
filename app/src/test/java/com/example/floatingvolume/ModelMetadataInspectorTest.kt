package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class ModelMetadataInspectorTest {

    private fun writeIntLE(out: ByteArrayOutputStream, value: Int) {
        val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
        out.write(buf)
    }

    private fun writeLongLE(out: ByteArrayOutputStream, value: Long) {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).array()
        out.write(buf)
    }

    private fun writeString(out: ByteArrayOutputStream, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        writeLongLE(out, bytes.size.toLong())
        out.write(bytes)
    }

    @Test
    fun parsesSyntheticGgufV3HeaderAndCapabilities() {
        val out = ByteArrayOutputStream()
        out.write("GGUF".toByteArray(StandardCharsets.US_ASCII))
        writeIntLE(out, 3)
        writeLongLE(out, 120L)
        writeLongLE(out, 5L)

        writeString(out, "general.name")
        writeIntLE(out, 8)
        writeString(out, "Qwen3.5-0.8B-Instruct")

        writeString(out, "general.architecture")
        writeIntLE(out, 8)
        writeString(out, "qwen3")

        writeString(out, "qwen3.context_length")
        writeIntLE(out, 4)
        writeIntLE(out, 8192)

        writeString(out, "general.file_type")
        writeIntLE(out, 4)
        writeIntLE(out, 15)

        writeString(out, "tokenizer.chat_template")
        writeIntLE(out, 8)
        writeString(out, "<|im_start|>user\n{prompt}<|im_end|>")

        val report = ModelMetadataInspector.inspectBytes(out.toByteArray(), "Qwen3.5-0.8B-Q4_K_M.gguf", 520_000_000L, true)
        assertTrue(report.validHeader)
        assertEquals(ModelContainerFormat.GGUF, report.format)
        assertEquals(3, report.ggufVersion)
        assertEquals("Qwen3.5-0.8B-Instruct", report.modelName)
        assertEquals("qwen3", report.architecture)
        assertEquals(8192, report.contextLength)
        assertEquals("Q4_K_M", report.quantLabel)
        assertEquals("chatml", report.chatTemplateHint)
        assertTrue(report.capabilities.supportsThinking)
        assertTrue(report.capabilities.supportsTools)
        assertTrue(report.capabilities.isVerified)
    }

    @Test
    fun rejectsTruncatedAndCorruptGgufHeaders() {
        val truncated = ModelMetadataInspector.inspectBytes(byteArrayOf(0x47, 0x47), "broken.gguf", 2L)
        assertFalse(truncated.validHeader)
        assertTrue(truncated.warning.isNotBlank())

        val badMagic = ModelMetadataInspector.inspectBytes("NOTGGUF123456".toByteArray(), "fake.gguf", 100L)
        assertFalse(badMagic.validHeader)
    }

    @Test
    fun detectsLiteRtChipTagsAndMismatchWarnings() {
        val qcom = ModelMetadataInspector.inspectLiteRtMetadata("mnn_qualcomm_npu_int4.litertlm", 300_000_000L, false)
        assertEquals(ChipTargetTag.QUALCOMM_NPU, qcom.chipTag)
        assertTrue(qcom.capabilities.supportsNpu)
        assertEquals("INT4", qcom.quantLabel)
        assertFalse(qcom.capabilities.isVerified)

        val mismatch = ModelMetadataInspector.estimateChipMismatchWarning(ChipTargetTag.QUALCOMM_NPU, "MT6989")
        assertTrue(mismatch.isNotBlank())
        assertEquals("", ModelMetadataInspector.estimateChipMismatchWarning(ChipTargetTag.QUALCOMM_NPU, "SM8650"))
    }
}
