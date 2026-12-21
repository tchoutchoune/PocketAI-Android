package com.pocketai.app

internal object StoragePolicy {
    const val FILE_BYTES = 5_027_784_512L
    const val SHA256 = "120307ba529eb2439d6c430d94104dabd578497bc7bfe7e322b5d9933b449bd4"
    private const val MIB = 1024L * 1024
    data class Plan(val arena: Int, val pinned: Int, val prefetch: Boolean)

    fun plan(profile: HardwareProfile, bytes: Long): Plan? {
        if (bytes != FILE_BYTES || profile.lowMemory || profile.totalRamBytes < 4096 * MIB ||
            profile.thermalStatus >= 3) return null // Android THERMAL_STATUS_SEVERE
        val reserve = maxOf(640 * MIB, profile.lowMemoryThresholdBytes)
        val room = (profile.availableRamBytes - reserve) / MIB
        return when {
            room >= 2048 -> Plan(1536, 768, true)
            room >= 1536 -> Plan(1024, 0, false)
            else -> null
        }
    }

    fun useAsFallback(normalFits: Boolean, explicitlyRequested: Boolean, storageFits: Boolean) =
        storageFits && (explicitlyRequested || !normalFits)

    // The pinned fork has a segmented template API. This short preview
    // disallows raw control delimiters rather than accepting them as roles.
    fun validPrompt(prompt: String) = prompt.length in 1..1600 && prompt.isNotBlank() &&
        !prompt.contains("<|") && !prompt.contains("<think>", true) && !prompt.contains("</think>", true)
}
