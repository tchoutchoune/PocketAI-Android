package com.pocketai.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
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
    fun fits(profile: HardwareProfile, bytes: Long, compact: Boolean): Boolean {
        if (bytes <= 0 || profile.availableRamBytes <= 0) return false
        if (!compact) return bytes <= profile.availableRamBytes * 75 / 100
        // Working-set guard for read-only file mappings. Android can reclaim
        // clean weight pages, but the context, runtime and OS still need RAM.
        return profile.availableRamBytes >= 1536 * MIB &&
            bytes <= minOf(profile.totalRamBytes / 2, profile.availableRamBytes * 3 / 2, 8L * 1024 * MIB)
    }

    fun options(profile: HardwareProfile, bytes: Long, mode: String, compact: Boolean) =
        profile.recommend(bytes, mode).let {
            if (!compact) it else it.copy(compact = true, gpuLayers = 0, preferCpuOutput = false,
                contextSize = minOf(it.contextSize, 2048), batchSize = minOf(it.batchSize, 64))
        }
}
