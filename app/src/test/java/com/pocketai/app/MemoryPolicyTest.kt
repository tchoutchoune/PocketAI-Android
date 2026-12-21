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
    @Test fun lighterQuantizationMakesNineBEligibleOnSamePhoneWithoutWeakeningGlobalGuard() {
        // Device log example; these are bytes, not GiB.
        val nearPhone = profile.copy(totalRamBytes = 11_683_999_744, availableRamBytes = 2_901_405_696)
        val light = requireNotNull(MemoryPolicy.plan(nearPhone, 3_190_613_216, "cpu", false))
        assertTrue(light.options.compact)
        assertEquals(512, light.options.contextSize)
        assertNull(MemoryPolicy.plan(nearPhone, 5_680_522_464, "cpu", false))
        assertTrue(MemoryPolicy.fitSummary(nearPhone, 5_680_522_464).startsWith("Il manque au moins"))
    }

    @Test fun preflightExplainsTheHardLimitAndHonoursAndroidPressure() {
        assertTrue(MemoryPolicy.fitSummary(profile, 9 * gib).contains("hors limite"))
        assertTrue(MemoryPolicy.fitSummary(profile.copy(lowMemory = true), gib).contains("Android signale"))
        assertEquals(0L, MemoryPolicy.maxModelBytes(profile.copy(availableRamBytes = 500 * 1024 * 1024), true))
    }

    @Test fun exactEightBQ4CanBecomeEligibleOnlyAfterRealMemoryIsFreed() = runBlocking {
        val file = 5_027_784_512L
        val before = profile.copy(totalRamBytes = 11_683_999_744, availableRamBytes = 2_901_405_696)
        val after = before.copy(availableRamBytes = 3_865_470_566)
        assertNull(MemoryPolicy.plan(before, file, "cpu", false))
        assertTrue(MemoryPolicy.canRecheckAfterUnload(before, file, true))
        assertFalse(MemoryPolicy.canRecheckAfterUnload(before, file, false))
        assertFalse(MemoryPolicy.canRecheckAfterUnload(before, 9 * gib, true))
        assertEquals(512, requireNotNull(MemoryPolicy.plan(after, file, "cpu", false)).options.contextSize)
        var samples = 0
        assertNull(MemoryPolicy.planAfterRelease(file, "cpu", false,
            sample = { if (samples++ < 2) after else after.copy(lowMemory = true) },
            settle = {},
        ))
        assertEquals(3, samples)
    }

}
