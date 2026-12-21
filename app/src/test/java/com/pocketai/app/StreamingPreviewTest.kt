package com.pocketai.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingPreviewTest {
    @Test
    fun firstSampleIsImmediateAndDenseBurstsAreCoalesced() {
        val preview = StreamingPreview()
        assertTrue(preview.shouldSample(0, 1))
        assertFalse(preview.shouldSample(1, 2))
        assertFalse(preview.shouldSample(49, 3))
        assertTrue(preview.shouldSample(50, 4))
        assertFalse(preview.shouldSample(129, 12001))
        assertTrue(preview.shouldSample(130, 12010))
    }

    @Test
    fun onlyARealPrefixGrowthCanAppend() {
        assertTrue(StreamingPreview.canAppend("Bonjour", "Bonjour 🦛"))
        assertFalse(StreamingPreview.canAppend(null, "Bonjour"))
        assertFalse(StreamingPreview.canAppend("", "Bonjour"))
        assertFalse(StreamingPreview.canAppend("Bonjour", "Bonjour"))
        assertFalse(StreamingPreview.canAppend("raisonnement", "Bonjour"))
    }

    @Test
    fun reasoningAndIncompleteDelimitersDoNotReachThePreview() {
        val raw = "<think>raisonnement secret"
        val first = ResponseText.visible(raw)
        assertTrue(first.isEmpty())
        val hiddenEnding = ResponseText.visible(raw + "</thi")
        assertTrue(hiddenEnding.isEmpty())
        val answer = ResponseText.visible(raw + "</think>Bonjour")
        assertFalse(StreamingPreview.canAppend(hiddenEnding, answer))
        assertTrue(StreamingPreview.canAppend(answer, ResponseText.visible(raw + "</think>Bonjour 🦛")))
    }

    @Test
    fun bottomFollowPausesWhileTheUserIsDraggingOrFlinging() {
        val state = StreamingFollowState()
        assertTrue(state.canFollow(false))
        assertFalse(state.canFollow(true))
        state.onUserViewport(false)
        assertFalse(state.canFollow(false))
        state.onUserViewport(true)
        assertTrue(state.canFollow(false))
    }
}
