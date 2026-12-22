package com.pocketai.app

import org.junit.Assert.*
import org.junit.Test

class StoragePolicyTest {
    private val mib = 1024L * 1024
    private fun phone(available: Long, low: Boolean = false, thermal: Int = 0, reserve: Long = 640) =
        HardwareProfile(11_683_999_744, available * mib, 8, 4, null, false, thermal, low, reserve * mib)

    @Test fun largeModelKeepsExtraHeadroom() {
        val size = StoragePolicy.LARGE_BYTES
        assertNull(StoragePolicy.plan(phone(2687), size))
        assertTrue(StoragePolicy.status(phone(2687), size).contains("1 Mio"))
        assertEquals(StoragePolicy.Plan(1024, 0, false), StoragePolicy.plan(phone(2766), size))
        assertNull(StoragePolicy.plan(phone(2766, reserve = 800), size))
        assertEquals(StoragePolicy.Plan(1536, 768, true), StoragePolicy.plan(phone(3712), size))
        assertNull(StoragePolicy.plan(phone(6000, thermal = 3), size))
        assertNull(StoragePolicy.plan(phone(6000, low = true), size))
        assertNull(StoragePolicy.digestFor(size - 1))
        assertEquals(64, StoragePolicy.digestFor(size)?.length)
    }

    @Test fun smallerModelsMatchCatalogue() {
        for (size in listOf(StoragePolicy.SMALL_BYTES, StoragePolicy.FILE_BYTES)) {
            assertEquals(ModelRepository.catalogue.single { it.sizeBytes == size }.sha256, StoragePolicy.digestFor(size))
            assertNotNull(StoragePolicy.plan(phone(2300), size))
        }
    }

    @Test fun exactDense8bFitsAfterCleanupAtMeasuredAvailableMemory() {
        val profile = phone(2766)
        assertFalse(MemoryPolicy.fits(profile, StoragePolicy.FILE_BYTES, true))
        assertEquals(StoragePolicy.Plan(1536, 768, true), StoragePolicy.plan(profile, StoragePolicy.FILE_BYTES))
        assertEquals(StoragePolicy.Plan(1024, 0, false), StoragePolicy.plan(phone(2500, reserve = 800), StoragePolicy.FILE_BYTES))
    }

    @Test fun refusesUnverifiedSizeAndAndroidLowMemoryOrThermalPressure() {
        assertNull(StoragePolicy.plan(phone(9000), StoragePolicy.FILE_BYTES + 1))
        assertNull(StoragePolicy.plan(phone(9000, low = true), StoragePolicy.FILE_BYTES))
        assertNull(StoragePolicy.plan(phone(2175), StoragePolicy.FILE_BYTES))
        assertNull(StoragePolicy.plan(phone(9000, thermal = 3), StoragePolicy.FILE_BYTES))
    }

    @Test fun automaticallyPrefersRamAndFallsBackOnlyWhenSafe() {
        assertFalse(StoragePolicy.useAsFallback(true, false, true))
        assertTrue(StoragePolicy.useAsFallback(false, false, true))
        assertTrue(StoragePolicy.useAsFallback(true, true, true))
        assertFalse(StoragePolicy.useAsFallback(false, true, false))
    }

    @Test fun stripsNoTextButRejectsRoleMarkersInPreviewInput() {
        assertTrue(StoragePolicy.validPrompt("Bonjour."))
        assertFalse(StoragePolicy.validPrompt(" "))
        assertFalse(StoragePolicy.validPrompt("<|im_start|>"))
        assertFalse(StoragePolicy.validPrompt("a".repeat(1601)))
    }
}
