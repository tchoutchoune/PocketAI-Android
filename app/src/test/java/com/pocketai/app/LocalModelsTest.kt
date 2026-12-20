package com.pocketai.app

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalModelsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val profile = HardwareProfile(11683999744, 2901405696, 8, 2, "1.4", false, 0)
    @Test fun compactBudgetAllowsMappedFourBButRejectsHugeFiles() {
        assertFalse(MemoryPolicy.fits(profile, 2740937888, false))
        assertTrue(MemoryPolicy.fits(profile, 2740937888, true))
        assertTrue(MemoryPolicy.fits(profile, 3106738272, true))
        assertFalse(MemoryPolicy.fits(profile, 5680522464, true))
        assertFalse(MemoryPolicy.fits(profile.copy(availableRamBytes = 900000000), 1280835840, true))
        val options = MemoryPolicy.options(profile, 2740937888, "performance", true)
        assertTrue(options.compact && options.contextSize <= 2048 && options.batchSize <= 64)
        assertEquals(0, options.gpuLayers)
    }

    @Test fun validatesHeaderBeforePassingDescriptor() {
        val b = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x46554747).putInt(3).putLong(250).putLong(42)
        LocalModels.validate(b.array(), 3106738272)
        assertTrue(runCatching { LocalModels.validate(b.array(), 32) }.isFailure)
        b.putInt(0, 0)
        assertTrue(runCatching { LocalModels.validate(b.array(), 3106738272) }.isFailure)
    }

    @Test fun forgettingOneLinkDoesNotDeleteFileOrOtherLink() {
        val file = File(context.cacheDir, "source.gguf").apply { writeText("original") }
        val a = Uri.parse("content://files/1")
        val b = Uri.parse("content://files/2")
        val prefs = context.getSharedPreferences("gguf-links", 0)
        val meta = """{"name":"source.gguf","size":8}"""
        prefs.edit().clear().putString(a.toString(), meta).putString(b.toString(), meta).commit()
        val local = LocalModels(context)
        assertEquals(2, local.linked().map { it.key }.distinct().size)
        local.forget(local.linked().first { it.uri == a })
        assertEquals(b, LocalModels(context).linked().single().uri)
        assertEquals("original", file.readText())
        prefs.edit().clear().commit()
    }

    @Test fun cleanupOnlyRemovesPartials() = runBlocking {
        val repo = ModelRepository(context)
        val directory = File(context.filesDir, "models")
        val partial = File(directory, ".sync-x.part").apply { writeText("unfinished") }
        val model = File(directory, "kept.gguf").apply { writeText("model") }
        assertTrue(repo.incompleteBytes() >= 10)
        repo.clearIncomplete()
        assertFalse(partial.exists())
        assertEquals("model", model.readText())
    }
}
