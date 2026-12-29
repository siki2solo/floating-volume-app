package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V77AgentGroundingTest {

    @Test
    fun typedTextMatcher_classifiesAllFiveOutcomes() {
        assertEquals(TypedTextMatcher.MatchResult.EXACT, TypedTextMatcher.compare("Hello World", "Hello World"))
        assertEquals(TypedTextMatcher.MatchResult.NORMALIZED, TypedTextMatcher.compare("Hello  World", "hello world"))
        assertEquals(TypedTextMatcher.MatchResult.PREFIX_CONTAINED, TypedTextMatcher.compare("Hello", "Say Hello there"))
        assertEquals(
            TypedTextMatcher.MatchResult.PASSWORD_MASKED_LEN_MATCH,
            TypedTextMatcher.compare("Secret1!", "\u2022\u2022\u2022\u2022\u2022\u2022\u2022\u2022", isPassword = true)
        )
        assertEquals(
            TypedTextMatcher.MatchResult.MISMATCH,
            TypedTextMatcher.compare("Secret1!", "\u2022\u2022\u2022", isPassword = true)
        )
        assertEquals(TypedTextMatcher.MatchResult.MISMATCH, TypedTextMatcher.compare("Alpha", "Beta"))
        assertEquals(TypedTextMatcher.MatchResult.MISMATCH, TypedTextMatcher.compare("Alpha", null))
    }

    @Test
    fun typingCascadePolicy_ordersLevelsAndBansClipboardOnSecretsAndPasswords() {
        val fullOrder = TypingCascadePolicy.planCascade(
            text = "hello world",
            isPassword = false,
            inputType = TypingCascadePolicy.TYPE_CLASS_TEXT,
            apiLevel = 33,
            shellAvailable = true
        )
        assertEquals(
            listOf(
                TypingCascadePolicy.TypingLevel.SET_TEXT,
                TypingCascadePolicy.TypingLevel.IME_COMMIT,
                TypingCascadePolicy.TypingLevel.CLIPBOARD_PASTE,
                TypingCascadePolicy.TypingLevel.SHELL_INPUT_TEXT
            ),
            fullOrder
        )

        // Password boolean hard-bans clipboard
        val pwBoolOrder = TypingCascadePolicy.planCascade("myPass123", isPassword = true, apiLevel = 33, shellAvailable = true)
        assertFalse(pwBoolOrder.contains(TypingCascadePolicy.TypingLevel.CLIPBOARD_PASTE))

        // Password inputType bitmasks hard-ban clipboard
        val pwInputTypes = listOf(
            TypingCascadePolicy.TYPE_CLASS_TEXT or TypingCascadePolicy.TYPE_TEXT_VARIATION_PASSWORD,
            TypingCascadePolicy.TYPE_CLASS_TEXT or TypingCascadePolicy.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            TypingCascadePolicy.TYPE_CLASS_TEXT or TypingCascadePolicy.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            TypingCascadePolicy.TYPE_CLASS_NUMBER or TypingCascadePolicy.TYPE_NUMBER_VARIATION_PASSWORD
        )
        for (it in pwInputTypes) {
            assertTrue(TypingCascadePolicy.isPasswordInputType(it))
            assertTrue(TypingCascadePolicy.isClipboardBanned("1234", isPassword = false, inputType = it))
        }

        // Luhn PAN / bearer token hard-bans clipboard
        val pan = "4111" + "1111" + "1111" + "1111"
        assertTrue(TypingCascadePolicy.isClipboardBanned(pan, isPassword = false))
        assertTrue(TypingCascadePolicy.isClipboardBanned("hf_" + "A".repeat(16), isPassword = false))

        // Non-API-33 skips IME_COMMIT; non-ASCII skips SHELL_INPUT_TEXT
        val api30Order = TypingCascadePolicy.planCascade("café", isPassword = false, apiLevel = 30, shellAvailable = true)
        assertFalse(api30Order.contains(TypingCascadePolicy.TypingLevel.IME_COMMIT))
        assertFalse(api30Order.contains(TypingCascadePolicy.TypingLevel.SHELL_INPUT_TEXT))
    }

    @Test
    fun setOfMark_capsAt48SanitizesLabelsAndRedactsPasswords() {
        val cleaned = AgentGroundingCore.cleanLabel(
            "OTP 482910 for user@example.com at https://example.com/reset " + "x".repeat(120),
            isPassword = false
        )
        assertFalse(cleaned.contains("482910"))
        assertFalse(cleaned.contains("user@example.com"))
        assertFalse(cleaned.contains("https://example.com"))
        assertTrue(cleaned.contains("[OTP]"))
        assertTrue(cleaned.contains("[EMAIL]"))
        assertTrue(cleaned.contains("[URL]"))
        assertTrue(cleaned.length <= AgentGroundingCore.MAX_LABEL_CHARS)
        assertEquals("[REDACTED_PASSWORD]", AgentGroundingCore.cleanLabel("hunter2", isPassword = true))

        val raw = (1..65).map { idx ->
            AgentGroundingCore.UiMarkNode(
                index = idx,
                role = "Button",
                label = "Btn $idx",
                left = 0,
                top = idx * 10,
                right = 100,
                bottom = idx * 10 + 8,
                isClickable = true,
                isEditable = false,
                isScrollable = false,
                isPassword = false,
                viewIdResName = "id/btn_$idx",
                packageName = "com.demo.app"
            )
        }
        val marks = AgentGroundingCore.SetOfMarkFormatter.buildMarks(raw)
        assertEquals(48, marks.size)
        assertEquals(1, marks.first().index)
        assertEquals(48, marks.last().index)
    }

    @Test
    fun uiTreeDeltaBuilder_emitsDeltaFallbackAbove65PctAndCapsAt7200() {
        fun makeNode(i: Int, label: String = "Item $i") = AgentGroundingCore.UiMarkNode(
            index = i,
            role = "Button",
            label = label,
            left = 0,
            top = i * 20,
            right = 200,
            bottom = i * 20 + 16,
            isClickable = true,
            isEditable = false,
            isScrollable = false,
            isPassword = false,
            viewIdResName = "id/item_$i",
            packageName = "com.demo.app"
        )

        val prev = (1..10).map { makeNode(it) }
        val smallChange = prev.map { if (it.index == 2) it.copy(label = "Updated 2") else it }
        val delta = AgentGroundingCore.UiTreeDeltaBuilder.buildDeltaOrFull(prev, smallChange)
        assertTrue(delta.startsWith("DELTA: +0 -0 ~1"))
        assertTrue(delta.contains("Updated 2"))

        val highChurn = (1..10).map { i -> if (i <= 8) makeNode(i, "Changed $i") else makeNode(i) }
        val fullFallback = AgentGroundingCore.UiTreeDeltaBuilder.buildDeltaOrFull(prev, highChurn)
        assertTrue(fullFallback.startsWith("SNAPSHOT (10 marks):"))

        val huge = (1..48).map { i -> makeNode(i, "L".repeat(220)) }
        val capped = AgentGroundingCore.SetOfMarkFormatter.formatSnapshot(huge)
        assertTrue(capped.length <= AgentGroundingCore.MAX_OUTPUT_CHARS)
    }

    @Test
    fun staleTreeVerifier_rejectsMismatchAndBoundsDriftAbove12Dp() {
        val base = AgentGroundingCore.TreeFingerprint(
            packageName = "com.demo.app",
            windowId = 7,
            displayId = 0,
            rotation = 0,
            sequenceToken = 42L,
            nodeCount = 12,
            targetNodeHash = 1234,
            treeStructuralHash = 5678
        )
        val rect = PrivacyFrameGuard.SensitiveRect(100, 100, 200, 160)
        assertEquals(
            AgentGroundingCore.VerifyResult.OK,
            AgentGroundingCore.StaleTreeVerifier.verifyPreDispatch(base, base, rect, rect, density = 2f)
        )
        assertEquals(
            AgentGroundingCore.VerifyResult.STALE_PACKAGE,
            AgentGroundingCore.StaleTreeVerifier.verifyPreDispatch(base, base.copy(packageName = "com.other.app"))
        )
        assertEquals(
            AgentGroundingCore.VerifyResult.STALE_WINDOW,
            AgentGroundingCore.StaleTreeVerifier.verifyPreDispatch(base, base.copy(windowId = 8))
        )
        assertEquals(
            AgentGroundingCore.VerifyResult.STALE_ROTATION,
            AgentGroundingCore.StaleTreeVerifier.verifyPreDispatch(base, base.copy(rotation = 1))
        )
        val drifted = PrivacyFrameGuard.SensitiveRect(130, 100, 230, 160) // 30px > 12dp*2 (24px)
        assertEquals(
            AgentGroundingCore.VerifyResult.STALE_TARGET_DRIFT,
            AgentGroundingCore.StaleTreeVerifier.verifyPreDispatch(base, base, rect, drifted, density = 2f)
        )
    }

    @Test
    fun dispatchStateGuard_forbidsRetryOnceDispatched() {
        val guard = AgentGroundingCore.DispatchStateGuard()
        assertTrue(guard.canDispatchOrRetry("tap_pay"))
        assertTrue(guard.markDispatched("tap_pay"))
        assertEquals(AgentGroundingCore.ActionState.DISPATCHED, guard.getState("tap_pay"))
        assertFalse(guard.canDispatchOrRetry("tap_pay"))
        assertFalse(guard.markDispatched("tap_pay"))
        guard.markFailed("tap_pay")
        assertFalse(guard.canDispatchOrRetry("tap_pay"))
    }
}
