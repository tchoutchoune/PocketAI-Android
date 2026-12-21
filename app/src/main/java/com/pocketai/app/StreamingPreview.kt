package com.pocketai.app

/** Timing and prefix decision shared by the streaming producer and chat row. */
internal class StreamingPreview {
    private var previousSampleAt: Long? = null

    fun shouldSample(nowMillis: Long, rawLength: Int): Boolean {
        val interval = if (rawLength > 12000) 80L else 50L
        val previous = previousSampleAt
        if (previous != null && nowMillis - previous < interval) return false
        previousSampleAt = nowMillis
        return true
    }

    companion object {
        // Blank text displays a placeholder; a newly recognized delimiter may
        // remove earlier visible text and must replace, not append, that preview.
        fun canAppend(previous: String?, next: String): Boolean =
            !previous.isNullOrBlank() && next.length > previous.length && next.startsWith(previous)
    }
}
