package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelUrlPolicyTest {

    @Test
    fun enforcesHttpsForRemoteHostsAndAllowsLoopbackHttp() {
        assertTrue(ModelUrlPolicy.isAllowedModelUrl("https://huggingface.co/litert-community/model.litertlm"))
        assertTrue(ModelUrlPolicy.isAllowedModelUrl("http://localhost:8080/local.gguf"))
        assertTrue(ModelUrlPolicy.isAllowedModelUrl("http://127.0.0.1:11434/termux.gguf"))

        assertFalse(ModelUrlPolicy.isAllowedModelUrl("http://example.com/model.gguf"))
        assertFalse(ModelUrlPolicy.isAllowedModelUrl("file:///sdcard/model.gguf"))
        assertFalse(ModelUrlPolicy.isAllowedModelUrl("javascript:alert(1)"))
        assertFalse(ModelUrlPolicy.isAllowedModelUrl("content://com.android/doc"))
        assertFalse(ModelUrlPolicy.isAllowedModelUrl("   "))
    }

    @Test
    fun validatesOptionalSha256AndHfPageUrls() {
        val validSha = "a".repeat(64)
        assertTrue(ModelUrlPolicy.isValidOptionalSha256(""))
        assertTrue(ModelUrlPolicy.isValidOptionalSha256(validSha))
        assertEquals(validSha, ModelUrlPolicy.normalizeOptionalSha256(validSha.uppercase()))
        assertFalse(ModelUrlPolicy.isValidOptionalSha256("1234"))
        assertNull(ModelUrlPolicy.normalizeOptionalSha256("not-a-hash"))

        assertTrue(ModelUrlPolicy.isAllowedHfPageUrl("https://huggingface.co/litert-community/MNN-Pocket-0.3B"))
        assertFalse(ModelUrlPolicy.isAllowedHfPageUrl("http://huggingface.co/litert-community/MNN-Pocket-0.3B"))
        assertFalse(ModelUrlPolicy.isAllowedHfPageUrl("http://localhost:8080/model"))
    }
}
