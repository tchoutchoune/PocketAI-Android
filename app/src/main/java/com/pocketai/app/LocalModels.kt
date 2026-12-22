package com.pocketai.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

internal data class ModelSource(
    val name: String, val bytes: Long, val uri: Uri? = null, val privateFile: File? = null,
) {
    val key get() = uri?.toString() ?: requireNotNull(privateFile).absolutePath
    val nameWithoutExtension get() = name.substringBeforeLast('.')
    fun length() = bytes
    companion object {
        fun owned(file: File) = ModelSource(file.name, file.length(), privateFile = file)
    }
}

internal class LocalModels(context: Context) {
    private val resolver = context.contentResolver
    private val prefs = context.getSharedPreferences("gguf-links", 0)
    private val read = Intent.FLAG_GRANT_READ_URI_PERMISSION

    fun linked(): List<ModelSource> = prefs.all.mapNotNull { (key, value) ->
        runCatching {
            val item = JSONObject(value as String)
            ModelSource(item.getString("name"), item.getLong("size"), Uri.parse(key))
        }.getOrNull()
    }.sortedBy { it.name }

    suspend fun link(uri: Uri): ModelSource = withContext(Dispatchers.IO) {
        require(uri.scheme == "content")
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "Modele.gguf"
        val bytes = open(uri).use { it.statSize }
        resolver.takePersistableUriPermission(uri, read)
        val metadata = JSONObject().put("name", name).put("size", bytes)
        check(prefs.edit().putString(uri.toString(), metadata.toString()).commit())
        ModelSource(name, bytes, uri)
    }

    private fun open(uri: Uri): ParcelFileDescriptor {
        val pfd = resolver.openFileDescriptor(uri, "r") ?: error("Accès refusé au fichier.")
        try {
            val fd = pfd.fileDescriptor
            require(OsConstants.S_ISREG(Os.fstat(fd).st_mode) && pfd.statSize >= 24) {
                "Fichier non local ou incomplet. Sélectionne un GGUF local ou importe une copie."
            }
            val header = ByteArray(24)
            var cursor = 0
            while (cursor < header.size) {
                val n = Os.pread(fd, header, cursor, header.size - cursor, cursor.toLong())
                require(n > 0) { "En-tête GGUF incomplet." }
                cursor += n
            }
            validate(header, pfd.statSize)
            return pfd
        } catch (e: Throwable) {
            pfd.close()
            throw e
        }
    }

    suspend fun load(source: ModelSource, loader: suspend (String) -> Unit) = withContext(Dispatchers.IO) {
        val uri = source.uri
        if (uri == null) {
            loader(requireNotNull(source.privateFile).absolutePath)
        } else {
            val descriptor = try { open(uri) } catch (e: Exception) {
                throw IllegalStateException("Fichier inaccessible. Sélectionne à nouveau le GGUF sur le téléphone.", e)
            }
            descriptor.use {
                require(it.statSize == source.bytes) { "La taille a changé. Relie le fichier avant de le charger." }
                // Native code duplicates the descriptor before returning from load.
                loader("fd:${it.fd}")
            }
        }
    }

    suspend fun storageLoad(
        source: ModelSource, onProgress: suspend (Int) -> Unit, loader: suspend (ParcelFileDescriptor) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val pfd = source.uri?.let(::open) ?: ParcelFileDescriptor.open(
            requireNotNull(source.privateFile), ParcelFileDescriptor.MODE_READ_ONLY
        )
        pfd.use {
            val bytes = it.statSize
            require(bytes == source.bytes) { "La taille a changé. Sélectionne à nouveau le fichier." }
            val expected = requireNotNull(StoragePolicy.digestFor(bytes)) { "GGUF non référencé pour la lecture directe." }
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            val fd = it.fileDescriptor
            val start = Os.fstat(fd)
            require(OsConstants.S_ISREG(start.st_mode)) { "Sélectionne un fichier local." }
            val buffer = ByteArray(1024 * 1024)
            var cursor = 0L
            var nextReport = 10
            onProgress(0)
            while (cursor < bytes) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                val count = Os.pread(fd, buffer, 0, minOf(buffer.size.toLong(), bytes - cursor).toInt(), cursor)
                require(count > 0) { "Le fichier est incomplet." }
                digest.update(buffer, 0, count)
                cursor += count
                val pct = (cursor * 100 / bytes).toInt()
                if (pct >= nextReport) {
                    onProgress(pct)
                    nextReport = pct + 10
                }
            }
            val end = Os.fstat(fd)
            require(start.st_size == end.st_size && start.st_mtime == end.st_mtime && start.st_ctime == end.st_ctime) {
                "Le fichier a changé pendant la vérification."
            }
            val fingerprint = digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
            require(fingerprint == expected) { "Empreinte différente du GGUF Unsloth référencé. Le fichier n’a pas été modifié." }
            loader(it)
        }
    }

    fun forget(source: ModelSource) {
        val uri = requireNotNull(source.uri)
        prefs.edit().remove(source.key).apply()
        runCatching { resolver.releasePersistableUriPermission(uri, read) }
    }

    companion object {
        fun validate(header: ByteArray, length: Long) {
            require(header.size >= 24 && length >= 24) { "GGUF tronqué." }
            val b = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            require(b.int == 0x46554747 && b.int in 2..3 && b.long in 1..length/16 && b.long in 1..length/8) {
                "Modèle GGUF invalide, incomplet ou non pris en charge."
            }
        }
    }
}


internal object MemoryPolicy {
    private const val MIB = 1024L * 1024
    private const val GIB = 1024L * MIB
    data class Plan(val options: com.arm.aichat.InferenceOptions, val automaticCompact: Boolean)

    private fun reserve(profile: HardwareProfile) =
        maxOf(640 * MIB, profile.lowMemoryThresholdBytes.coerceAtLeast(0))

    fun maxModelBytes(profile: HardwareProfile, compact: Boolean): Long {
        val available = profile.availableRamBytes
        if (available <= 0 || profile.totalRamBytes <= 0 || profile.lowMemory) return 0
        val afterReserve = (available - reserve(profile)).coerceAtLeast(0)
        if (!compact) return minOf(available / 4 * 3, afterReserve)
        if (available < 1536 * MIB || afterReserve < 768 * MIB) return 0
        // The CPU can fault clean weights from local storage, but decoding
        // a dense model still needs the weights repeatedly. Bound overcommit.
        return minOf(compactFileCeiling(profile), roomWithReclaim(afterReserve, available))
    }

    private fun compactFileCeiling(profile: HardwareProfile) =
        minOf(profile.totalRamBytes.coerceAtLeast(0) / 5 * 3, 8 * GIB)

    fun canRecheckAfterUnload(profile: HardwareProfile, bytes: Long, hasActiveModel: Boolean): Boolean =
        hasActiveModel && bytes > 0 && bytes <= compactFileCeiling(profile) && !fits(profile, bytes, compact = true)

    private fun roomWithReclaim(afterReserve: Long, available: Long) =
        if (afterReserve > Long.MAX_VALUE - available / 2) Long.MAX_VALUE else afterReserve + available / 2

    fun fits(profile: HardwareProfile, bytes: Long, compact: Boolean) =
        bytes > 0 && bytes <= maxModelBytes(profile, compact)

    /** Read-only, and reports a lower bound, never a successful load. */
    fun fitSummary(profile: HardwareProfile, bytes: Long): String {
        if (profile.totalRamBytes <= 0 || profile.availableRamBytes <= 0)
            return "Android ne fournit pas de mesure RAM exploitable."
        if (profile.lowMemory)
            return "Android signale un manque de RAM. Ferme les apps inutilisées puis refais la mesure."
        val cap = maxModelBytes(profile, compact = true)
        val mib = cap / MIB
        if (bytes <= cap) return "Plafond estimé du fichier en CPU compact : $mib Mio. Le chargement reste à vérifier."
        if (bytes > compactFileCeiling(profile))
            return "Fichier hors limite sur cet appareil. Choisis une quantification plus légère (IQ3, IQ2) ou un modèle plus petit."
        // Match the exact policy (including rounding) and report rounded-up
        // missing available RAM, not the difference between two file sizes.
        var lo = profile.availableRamBytes
        var hi = profile.totalRamBytes
        if (hi < lo || !fits(profile.copy(availableRamBytes = hi), bytes, true))
            return "Réserve Android insuffisante. Choisis un GGUF plus léger."
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            if (fits(profile.copy(availableRamBytes = mid), bytes, true)) hi = mid else lo = mid + 1
        }
        val missing = lo - profile.availableRamBytes
        val missingMiB = missing / MIB + if (missing % MIB == 0L) 0 else 1
        return "Il manque au moins $missingMiB Mio de RAM disponible pour tenter ce fichier (CPU compact)."
    }

    fun options(profile: HardwareProfile, bytes: Long, mode: String, compact: Boolean): com.arm.aichat.InferenceOptions {
        val recommended = profile.recommend(bytes, mode)
        if (!compact) return recommended
        val headroom = (profile.availableRamBytes - reserve(profile)).coerceAtLeast(0) - bytes
        val (context, batch) = when {
            headroom < 256 * MIB -> 512 to 32
            headroom < 1024 * MIB -> 1024 to 32
            headroom < 3 * GIB -> 2048 to 64
            else -> 4096 to 64
        }
        return recommended.copy(compact = true, gpuLayers = 0, preferCpuOutput = false,
            contextSize = minOf(recommended.contextSize, context), batchSize = minOf(recommended.batchSize, batch))
    }

    // Called after unload/allocator purge. Android's RAM accounting is not
    // synchronous with the cleanup. Wait only when extra headroom could matter.
    suspend fun planAfterRelease(
        bytes: Long, mode: String, forceCompact: Boolean,
        sample: () -> HardwareProfile,
        settle: suspend () -> Unit,
    ): Plan? {
        var current = plan(sample(), bytes, mode, forceCompact)
        repeat(2) {
            if (current?.automaticCompact == false) return current
            settle()
            current = plan(sample(), bytes, mode, forceCompact)
        }
        // Do not keep a fit from an earlier sample if memory pressure returned.
        return current
    }

    fun plan(profile: HardwareProfile, bytes: Long, mode: String, forceCompact: Boolean): Plan? {
        if (!forceCompact && fits(profile, bytes, false)) return Plan(options(profile, bytes, mode, false), false)
        if (fits(profile, bytes, true)) return Plan(options(profile, bytes, mode, true), !forceCompact)
        return null
    }
}
