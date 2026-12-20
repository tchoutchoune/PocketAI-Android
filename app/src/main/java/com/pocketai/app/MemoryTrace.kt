package com.pocketai.app

import android.os.Trace
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Perfetto uses Android's own ATrace API; no SDK, permission or telemetry endpoint. */
internal class PocketTrace(
    private val isEnabled: () -> Boolean = { Trace.isEnabled() },
    private val begin: (String, Int) -> Unit = Trace::beginAsyncSection,
    private val end: (String, Int) -> Unit = Trace::endAsyncSection,
    private val counter: (String, Long) -> Unit = Trace::setCounter,
) {
    private val next = AtomicInteger()

    enum class Phase(val traceName: String) {
        RELEASE("PocketAI RAM release"),
        RAM_CHECK("PocketAI RAM check"),
        MODEL_LOAD("PocketAI GGUF and context load"),
    }

    suspend fun <T> section(phase: Phase, block: suspend () -> T): T {
        if (!isEnabled()) return block()
        val cookie = next.incrementAndGet()
        begin(phase.traceName, cookie)
        return try { block() } finally { end(phase.traceName, cookie) }
    }

    fun sample(memory: PocketMemorySample, availableBytes: Long?) {
        if (!isEnabled()) return
        memory.residentKiB?.let { counter("PocketAI RSS KiB", it) }
        memory.anonKiB?.let { counter("PocketAI anon RSS KiB", it) }
        memory.fileKiB?.let { counter("PocketAI file RSS KiB", it) }
        memory.swapKiB?.let { counter("PocketAI swap KiB", it) }
        availableBytes?.let { counter("PocketAI system available KiB", it / 1024) }
    }
}

internal data class PocketMemorySample(
    val residentKiB: Long? = null,
    val anonKiB: Long? = null,
    val fileKiB: Long? = null,
    val swapKiB: Long? = null,
) {
    fun journal() = "rss_kib=${residentKiB ?: "na"} anon_kib=${anonKiB ?: "na"} " +
        "file_kib=${fileKiB ?: "na"} swap_kib=${swapKiB ?: "na"}"

    companion object {
        private val keys = setOf("VmRSS", "RssAnon", "RssFile", "VmSwap")
        private val kib = Regex("""^([0-9]{1,15})\s+kB$""")

        // Only these four numbers are extracted. Never retain identifiers from /proc.
        fun parse(lines: Sequence<String>): PocketMemorySample {
            val values = mutableMapOf<String, Long>()
            for (line in lines) {
                val key = line.substringBefore(':')
                if (key !in keys || key in values) continue
                val value = kib.matchEntire(line.substringAfter(':').trim())?.groupValues?.get(1)?.toLongOrNull()
                if (value != null) values[key] = value
            }
            return PocketMemorySample(values["VmRSS"], values["RssAnon"], values["RssFile"], values["VmSwap"])
        }

        suspend fun readSelf() = withContext(Dispatchers.IO) {
            runCatching { File("/proc/self/status").useLines { parse(it) } }.getOrDefault(PocketMemorySample())
        }
    }
}
