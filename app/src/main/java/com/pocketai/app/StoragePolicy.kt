package com.pocketai.app

internal object StoragePolicy {
    const val FILE_BYTES = 5_027_784_512L
    const val SHA256 = "120307ba529eb2439d6c430d94104dabd578497bc7bfe7e322b5d9933b449bd4"
    const val LARGE_BYTES = 9_001_753_984L
    const val SMALL_BYTES = 2_497_281_120L
    fun digestFor(bytes: Long): String? = when (bytes) {
        SMALL_BYTES -> "3605803b982cb64aead44f6c1b2ae36e3acdb41d8e46c8a94c6533bc4c67e597"
        FILE_BYTES -> SHA256
        LARGE_BYTES -> "5eaa0870bd81ed3b58a630a271234cfa604e43ffb3a19cd68e54a80dd9d52a66"
        else -> null
    }

    private const val MIB = 1024L * 1024
    data class Plan(val arena: Int, val pinned: Int, val prefetch: Boolean)

    fun plan(profile: HardwareProfile, bytes: Long): Plan? {
        if (digestFor(bytes) == null || profile.lowMemory || profile.totalRamBytes < 4096 * MIB ||
            profile.thermalStatus >= 3) return null // Android THERMAL_STATUS_SEVERE
        val reserve = maxOf(640 * MIB, profile.lowMemoryThresholdBytes)
        val room = (profile.availableRamBytes - reserve) / MIB
        // Leave extra room for the larger embedding/output tensors. Avoid
        // allocating pinned weights and prefetch buffers under pressure.
        if (bytes == LARGE_BYTES) {
            if (profile.totalRamBytes < 8192 * MIB || room < 2048) return null
            return if (room >= 3072) Plan(1536, 768, true) else Plan(1024, 0, false)
        }
        return when {
            room >= 2048 -> Plan(1536, 768, true)
            room >= 1536 -> Plan(1024, 0, false)
            else -> null
        }
    }

    fun status(profile: HardwareProfile, bytes: Long): String {
        if (digestFor(bytes) == null) return "Fichier non référencé pour la lecture directe."
        if (profile.thermalStatus >= 3) return "Téléphone trop chaud. Laisse-le refroidir avant de réessayer."
        if (profile.lowMemory) return "Android signale un manque de mémoire. Ferme les applications inutilisées."
        val minimum = if (bytes == LARGE_BYTES) 8192 else 4096
        if (profile.totalRamBytes < minimum * MIB) return "Lecture directe indisponible sur cet appareil (minimum ${minimum / 1024} Gio)."
        val missing = maxOf(640 * MIB, profile.lowMemoryThresholdBytes) +
            (if (bytes == LARGE_BYTES) 2048 else 1536) * MIB - profile.availableRamBytes
        if (missing > 0) return "Lecture directe · libère encore ${(missing + MIB - 1) / MIB} Mio de RAM puis réessaie."
        return "Lecture directe possible après vérification · réponses lentes · contexte de 512 tokens."
    }

    fun useAsFallback(normalFits: Boolean, explicitlyRequested: Boolean, storageFits: Boolean) =
        storageFits && (explicitlyRequested || !normalFits)

    // The pinned fork has a segmented template API. This short preview
    // disallows raw control delimiters rather than accepting them as roles.
    fun validPrompt(prompt: String) = prompt.length in 1..1600 && prompt.isNotBlank() &&
        !prompt.contains("<|") && !prompt.contains("<think>", true) && !prompt.contains("</think>", true)
}
