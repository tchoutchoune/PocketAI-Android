package com.pocketai.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MemoryTraceTest {
    @Test fun excludesIdentityAndDistinguishesFileFromAnonymousPages() {
        val memory = PocketMemorySample.parse(sequenceOf(
            "Name: sensitive-name", "VmRSS:\t2048 kB", "RssFile:\t1536 kB", "RssAnon: 512 kB", "VmSwap: 0 kB",
            "RssAnon: 9999 kB", "Uid: 012345",
        ))
        assertEquals(PocketMemorySample(2048, 512, 1536, 0), memory)
        assertFalse(memory.journal().contains("sensitive"))
        assertTrue(memory.journal().contains("swap_kib=0"))
    }

    @Test fun unavailableOrMalformedIsNotReportedAsZero() {
        val memory = PocketMemorySample.parse(sequenceOf("VmRSS: bad", "RssAnon: -20 kB", "VmSwap: 10 MB"))
        assertEquals(PocketMemorySample(), memory)
        assertTrue(memory.journal().contains("rss_kib=na"))
    }

    @Test fun endsAnAsyncSectionEvenWhenCancelled() = runBlocking {
        val actions = mutableListOf<Triple<String, String, Int>>()
        val trace = PocketTrace({ true }, { name, id -> actions.add(Triple("begin", name, id)) },
            { name, id -> actions.add(Triple("end", name, id)) }, { _, _ -> fail() })
        try {
            trace.section(PocketTrace.Phase.MODEL_LOAD) { throw CancellationException() }
        } catch (_: CancellationException) {}
        assertEquals(listOf("begin", "end"), actions.map { it.first })
        assertEquals(actions.first().second, actions.last().second)
        assertEquals(actions.first().third, actions.last().third)
    }

    @Test fun emitsNoEventsWhenDisabledAndOmitsUnmeasurableCounters() = runBlocking {
        val disabled = PocketTrace({ false }, { _, _ -> fail() }, { _, _ -> fail() }, { _, _ -> fail() })
        assertEquals(7, disabled.section(PocketTrace.Phase.RELEASE) { 7 })
        disabled.sample(PocketMemorySample(fileKiB = 900), 0)
        val counters = mutableMapOf<String, Long>()
        val enabled = PocketTrace({ true }, { _, _ -> }, { _, _ -> }, { key, value -> counters[key] = value })
        enabled.sample(PocketMemorySample(fileKiB = 900), 2048)
        assertEquals(mapOf("PocketAI file RSS KiB" to 900L, "PocketAI system available KiB" to 2L), counters)
    }
}
