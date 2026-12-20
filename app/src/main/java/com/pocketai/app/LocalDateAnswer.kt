package com.pocketai.app

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object LocalDateAnswer {
    private val format = DateTimeFormatter.ofPattern("EEEE d MMMM uuuu", Locale.FRANCE)
    private val query = Regex(
        """(?:(?:bonjour|salut|bonsoir)[ ,!]+)?(?:quel jour (?:est on|sommes nous|on est)|on est quel jour|quelle est la date|quelle date sommes nous|c est quel jour)(?: (?:d )?aujourd hui)?"""
    )
    fun answer(text: String, date: LocalDate = LocalDate.now()): String? {
        val normalized = text.lowercase(Locale.FRANCE).trim().trimEnd('?', '!', '.', ' ')
            .replace(Regex("""[\s’'\-]+"""), " ")
        return if (query.matches(normalized)) "Nous sommes le ${date.format(format)}." else null
    }
}
