package com.pocketai.app

internal object PromptBudget {
    const val MIN_REPLY = 64

    fun fits(tokens: Int, capacity: Int): Boolean =
        tokens >= 0 && capacity >= MIN_REPLY && tokens <= capacity - MIN_REPLY

    // A cut between UTF-16 surrogates would inject U+FFFD into the native prompt.
    fun excerpt(text: String, limit: Int): String {
        val n = limit.coerceIn(0, text.length)
        return text.take(if (n in 1 until text.length && text[n - 1].isHighSurrogate() &&
            text[n].isLowSurrogate()) n - 1 else n)
    }
}
