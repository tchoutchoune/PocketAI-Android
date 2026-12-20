package com.pocketai.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MemoryPolicyTest {
    private val gib = 1024L * 1024 * 1024
    private val profile = HardwareProfile(12 * gib, 3 * gib, 8, 2, "1.4", false, 0)
    private val fourB = 2_740_937_888L

    @Test fun smallModelKeepsNormalProfileUnlessCompactIsForced() {
        val standard = requireNotNull(MemoryPolicy.plan(profile, gib, "cpu", false))
        val forced = requireNotNull(MemoryPolicy.plan(profile, gib, "performance", true))
        assertFalse(standard.options.compact)
        assertFalse(standard.automaticCompact)
        assertTrue(forced.options.compact)
        assertFalse(forced.automaticCompact)
        assertEquals(0, forced.options.gpuLayers)
    }

    @Test fun modelNearRamLimitSelectsCompactAndLimitsPeakAllocations() {
        val plan = requireNotNull(MemoryPolicy.plan(profile, fourB, "performance", false))
        assertTrue(plan.automaticCompact)
        assertTrue(plan.options.compact)
        assertEquals(0, plan.options.gpuLayers)
        assertFalse(plan.options.preferCpuOutput)
        assertEquals(512, plan.options.contextSize)
        assertEquals(32, plan.options.batchSize)
    }

    @Test fun moreAvailableRamDoesNotShrinkTheForcedCompactContext() {
        val small = requireNotNull(MemoryPolicy.plan(profile, fourB, "performance", true))
        val large = requireNotNull(MemoryPolicy.plan(profile.copy(availableRamBytes = 9 * gib), fourB, "performance", true))
        assertTrue(large.options.contextSize > small.options.contextSize)
        assertEquals(4096, large.options.contextSize)
    }

    @Test fun refusesAndroidLowMemoryOrMissingReserveEvenForCompact() {
        assertNull(MemoryPolicy.plan(profile.copy(lowMemory = true), gib, "cpu", true))
        assertNull(MemoryPolicy.plan(profile.copy(lowMemoryThresholdBytes = 3 * gib), gib, "cpu", true))
        assertNull(MemoryPolicy.plan(profile.copy(availableRamBytes = gib), gib, "cpu", true))
        assertNull(MemoryPolicy.plan(profile, Long.MAX_VALUE, "performance", true))
        assertNull(MemoryPolicy.plan(profile, 0, "cpu", false))
    }

    @Test fun retriesAfterReleaseAndUsesTheFreshSample() = runBlocking {
        var calls = 0
        var waits = 0
        val plan = MemoryPolicy.planAfterRelease(fourB, "cpu", false,
            sample = { if (calls++ == 0) profile.copy(lowMemory = true) else profile.copy(availableRamBytes = 5 * gib) },
            settle = { waits++ },
        )
        assertEquals(2, calls)
        assertEquals(1, waits)
        assertFalse(requireNotNull(plan).options.compact)
    }

    @Test fun neverKeepsAnEarlierPlanIfPressureReturnsAndDoesNotWaitWhenReady() = runBlocking {
        var calls = 0
        val unsafe = MemoryPolicy.planAfterRelease(fourB, "cpu", false,
            sample = { if (calls++ == 0) profile else profile.copy(lowMemory = true) },
            settle = {},
        )
        assertNull(unsafe)
        assertEquals(3, calls)
        val ready = MemoryPolicy.planAfterRelease(gib, "cpu", false,
            sample = { profile }, settle = { fail("Unexpected wait") })
        assertNotNull(ready)
    }

    @Test fun biggerLocalModelCanBeConsideredWithoutUnlimitedOvercommit() {
        val device = profile.copy(availableRamBytes = 5 * gib)
        val large = requireNotNull(MemoryPolicy.plan(device, 6 * gib, "performance", false))
        assertTrue(large.automaticCompact)
        assertEquals(512, large.options.contextSize)
        assertNull(MemoryPolicy.plan(device, 8 * gib, "performance", true))
    }
}
