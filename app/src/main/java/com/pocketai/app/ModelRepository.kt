package com.pocketai.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

data class ModelEntry(
    val id: String,
    val title: String,
    val url: String,
    val sizeBytes: Long,
    val description: String,
    val useCases: String = "",
    val sha256: String? = null,
    val licenseUrl: String = "",
)

/** Private GGUF storage. Downloads are pinned, authenticated by checksum, and never overwrite imports. */
class ModelRepository(private val context: Context,
    private val transport: ((String, Long) -> HttpsURLConnection)? = null,
) {
    private val directory = File(context.filesDir, "models").apply { mkdirs() }

    private fun partials() = directory.listFiles().orEmpty().filter { it.isFile && it.name.startsWith(".") && it.extension == "part" }

    internal fun savedBytes(entry: ModelEntry): Long =
        File(directory, ".sync-${entry.id}-${entry.sha256}.part").length()
            .takeIf { it in 1 until entry.sizeBytes } ?: 0L

    fun incompleteBytes() = partials().sumOf { it.length() }

    suspend fun clearIncomplete() = withContext(Dispatchers.IO) {
        check(ioMutex.tryLock()) { "Transfert en cours. Réessaie après la fin du transfert." }
        try { partials().forEach { check(it.delete()) { "Suppression impossible." } } }
        finally { ioMutex.unlock() }
    }

    fun installed(): List<File> = directory.listFiles().orEmpty().filter {
        it.isFile && it.extension.equals("gguf", true) && runCatching { validateHeader(it) }.isSuccess
    }.sortedBy { it.name.lowercase(Locale.ROOT) }

    suspend fun import(uri: Uri): File = withContext(Dispatchers.IO) {
        ioMutex.withLock {
            require(uri.scheme == "content" || uri.scheme == "file") { "Sélectionnez un fichier GGUF local." }
            var displayName = uri.lastPathSegment ?: "modele.gguf"
            var expectedSize = -1L
            if (uri.scheme == "content") {
                context.contentResolver.query(
                    uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIndex >= 0 && !cursor.isNull(nameIndex)) displayName = cursor.getString(nameIndex)
                        if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) expectedSize = cursor.getLong(sizeIndex)
                    }
                }
            } else expectedSize = File(uri.path.orEmpty()).length()
            val limit = modelSizeLimit()
            if (expectedSize > 0) preflight(expectedSize)
            val destination = uniqueFile(safeFilename(displayName))
            val temporary = partialFile()
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("Impossible d’ouvrir ce fichier.")
                val count = input.use { copyToFile(it, temporary, limit) }
                require(expectedSize <= 0 || count == expectedSize) { "Import incomplet : resélectionnez le fichier." }
                validateHeader(temporary)
                currentCoroutineContext().ensureActive()
                commit(temporary, destination)
                destination
            } finally {
                temporary.delete()
            }
        }
    }

    internal val updates = ModelUpdates(context)

    internal fun latestBlocking(seed: ModelEntry): ModelEntry {
        val connection = openHttps("https://huggingface.co/api/models/${PublishedModel.repo(seed)}?blobs=true")
        try {
            val out = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16384)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(out.size() + count <= 2_097_152)
                    out.write(buffer, 0, count)
                }
            }
            return PublishedModel.parse(seed, out.toString("UTF-8"))
        } finally { connection.disconnect() }
    }

    internal suspend fun latest(seed: ModelEntry) = withContext(Dispatchers.IO) { if (directDownload(seed)) seed else latestBlocking(seed) }

    suspend fun download(entry: ModelEntry, onProgress: (Long, Long) -> Unit): File {
        require(entry in catalogue) { "Modèle hors catalogue." }
        val published = try { latest(entry) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { entry }
        return install(published, null, onProgress)
    }

    internal suspend fun install(entry: ModelEntry, previous: File?, onProgress: (Long, Long) -> Unit): File =
        withContext(Dispatchers.IO) {
            ioMutex.withLock {
                if (previous != null) require(updates.current(entry) == previous)
                val expectedHash = entry.sha256?.lowercase(Locale.ROOT)
                require(expectedHash != null && expectedHash.matches(Regex("[a-f0-9]{64}"))) {
                    "Une empreinte SHA-256 officielle est requise pour le téléchargement."
                }
                require(entry.sizeBytes >= 16) { "Taille du modèle invalide." }
                val stem = safeFilename(URL(entry.url).path.substringAfterLast('/')).removeSuffix(".gguf")
                val name = "$stem-${expectedHash.take(10)}.gguf"
                val preferred = File(directory, name)
                if (preferred.isFile && preferred.length() == entry.sizeBytes &&
                    runCatching { validateHeader(preferred) }.isSuccess && sha256(preferred) == expectedHash
                ) {
                    updates.register(entry, preferred)
                    onProgress(entry.sizeBytes, entry.sizeBytes)
                    return@withLock preferred
                }
                val destination = uniqueFile(name)
                val temporary = File(directory, ".sync-${entry.id}-$expectedHash.part")
                directory.listFiles().orEmpty().filter {
                    it.name.startsWith(".sync-${entry.id}-") && it.extension == "part" && it != temporary
                }.forEach { it.delete() }
                var offset = temporary.length()
                if (offset >= entry.sizeBytes) {
                    temporary.delete()
                    offset = 0
                }
                preflight(entry.sizeBytes, offset, entry)
                var connection: HttpsURLConnection? = null
                try {
                    connection = openHttps(entry.url, offset)
                    if (connection.responseCode == 200) {
                        offset = 0
                        temporary.delete()
                        preflight(entry.sizeBytes, entry = entry)
                    } else {
                        require(validRange(connection.getHeaderField("Content-Range"), offset, entry.sizeBytes))
                    }
                    val advertisedLength = connection.contentLengthLong
                    require(advertisedLength <= 0 || advertisedLength == entry.sizeBytes - offset) {
                        "La taille annoncée ne correspond pas au catalogue."
                    }
                    val digest = MessageDigest.getInstance("SHA-256")
                    if (offset > 0) digestFile(temporary, digest)
                    val count = connection.inputStream.use {
                        copyToFile(it, temporary, entry.sizeBytes, digest, offset) { progress ->
                            onProgress(progress, entry.sizeBytes)
                        }
                    }
                    require(count == entry.sizeBytes) { "Téléchargement incomplet. Relance pour reprendre." }
                    try {
                        validateHeader(temporary)
                        require(digest.digest().toHex() == expectedHash) { "Empreinte SHA-256 incorrecte." }
                    } catch (e: Exception) {
                        temporary.delete()
                        throw e
                    }
                    currentCoroutineContext().ensureActive()
                    if (previous != null && updates.current(entry) != previous) {
                        temporary.delete()
                        error("Modèle supprimé pendant le transfert.")
                    }
                    commit(temporary, destination)
                    updates.register(entry, destination)
                    onProgress(count, entry.sizeBytes)
                    destination
                } finally {
                    connection?.disconnect()
                    if (temporary.length() == 0L) temporary.delete()
                }
            }
        }

    private fun preflight(bytes: Long, offset: Long = 0, entry: ModelEntry? = null) {
        require(bytes <= modelSizeLimit() || (entry != null && bytes == entry.sizeBytes && directDownload(entry))) {
            "Ce modèle dépasse le budget mémoire prudent de cet appareil. Choisissez un modèle plus petit."
        }
        val missing = bytes - offset + STORAGE_RESERVE - directory.usableSpace
        require(missing <= 0) {
            "Espace insuffisant. Libère encore ${(missing + MIB - 1) / MIB} Mio de stockage."
        }
    }

    private fun modelSizeLimit(): Long {
        val memory = HardwareProfile.detect(context).totalRamBytes
        return if (memory > 0) minOf(MAX_MODEL_BYTES, (memory * 65 / 100 - 384 * MIB).coerceAtLeast(64 * MIB))
        else MAX_MODEL_BYTES
    }

    private suspend fun copyToFile(
        input: InputStream,
        target: File,
        maximumBytes: Long,
        digest: MessageDigest? = null,
        offset: Long = 0,
        progress: ((Long) -> Unit)? = null,
    ): Long {
        var count = offset
        var lastReport = 0L
        BufferedInputStream(input, BUFFER_BYTES).use { buffered ->
            FileOutputStream(target, offset > 0).use { fileOutput ->
                BufferedOutputStream(fileOutput, BUFFER_BYTES).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = buffered.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        count += read
                        require(count <= maximumBytes) { "Le fichier dépasse la taille autorisée." }
                        if (count == read.toLong()) validateHeader(buffer, read)
                        output.write(buffer, 0, read)
                        digest?.update(buffer, 0, read)
                        val now = System.nanoTime()
                        if (now - lastReport >= 250_000_000L) {
                            require(directory.usableSpace >= STORAGE_RESERVE) { "Espace insuffisant pendant la copie." }
                            progress?.invoke(count)
                            lastReport = now
                        }
                    }
                    output.flush()
                    fileOutput.fd.sync()
                }
            }
        }
        return count
    }

    private suspend fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digestFile(file, digest)
        return digest.digest().toHex()
    }

    private suspend fun digestFile(file: File, digest: MessageDigest) {
        file.inputStream().buffered(BUFFER_BYTES).use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
    }

    private fun uniqueFile(name: String): File {
        var candidate = File(directory, name)
        var suffix = 2
        while (candidate.exists()) candidate = File(directory, "${name.removeSuffix(".gguf")}-${suffix++}.gguf")
        return candidate
    }

    private fun partialFile(): File = File(directory, ".${UUID.randomUUID()}.part")

    private fun commit(temporary: File, destination: File) {
        require(!destination.exists()) { "Un autre fichier porte déjà ce nom." }
        try {
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), destination.toPath())
        }
    }

    private fun openHttps(address: String, offset: Long = 0): HttpsURLConnection {
        transport?.let { return it(address, offset) }
        var next = URL(address)
        repeat(6) {
            require(next.protocol == "https" && next.userInfo == null) { "Seules les adresses HTTPS sont autorisées." }
            val connection = next.openConnection() as HttpsURLConnection
            if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 20_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("User-Agent", "PocketAI-Android/4.5.8")
            connection.setRequestProperty("Accept-Encoding", "identity")
            try {
                val code = connection.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location") ?: throw IOException("Redirection sans destination.")
                    next = URL(next, location)
                    connection.disconnect()
                } else {
                    if (code != 200 && !(code == 206 && offset > 0)) throw IOException("Le serveur du modèle répond HTTP $code.")
                    return connection
                }
            } catch (error: Exception) {
                connection.disconnect()
                throw error
            }
        }
        throw IOException("Trop de redirections du serveur de téléchargement.")
    }

    companion object {
        private const val MIB = 1024L * 1024
        private const val MAX_MODEL_BYTES = 8L * 1024 * MIB
        private const val STORAGE_RESERVE = 256L * MIB
        private const val BUFFER_BYTES = 256 * 1024
        private val ioMutex = Mutex()

        // Keep the exact GGUF revisions supported by the disk engine, even during automatic updates.
        internal fun directDownload(entry: ModelEntry): Boolean =
            BuildConfig.STORAGE_PREVIEW && entry in catalogue && entry.sha256 != null &&
                entry.sha256 == StoragePolicy.digestFor(entry.sizeBytes)

        internal fun validRange(value: String?, offset: Long, size: Long): Boolean =
            offset in 1 until size && value == "bytes $offset-${size - 1}/$size"

        // Immutable initial snapshots. Runtime updates stay within the same repo and filename.
        val catalogue: List<ModelEntry> = listOf(
            ModelEntry(
                id = "gemma-4-e2b-it-q4_k_m", title = "Gemma 4 E2B",
                url = "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/0314792d7f1f7e229411f620751375812bb9faf2/gemma-4-E2B-it-Q4_K_M.gguf",
                sizeBytes = 3106738272L, description = "Q4_K_M · Unsloth · texte local",
                useCases = "Français, synthèse et rédaction",
                sha256 = "740185b21d22ceb83a11c3aa62ad5842ef32c70f6096d756bbee85a1e4ec34b8",
                licenseUrl = "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF",
            ),
            ModelEntry(
                id = "gemma-4-e4b-it-q4_k_m", title = "Gemma 4 E4B",
                url = "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF/resolve/bfc15c382204943c3a8fff0c750b94ae2364d7a3/gemma-4-E4B-it-Q4_K_M.gguf",
                sizeBytes = 4977171584L, description = "Q4_K_M · Unsloth · texte local",
                useCases = "Analyse et rédaction approfondie",
                sha256 = "85a896a047553e842f25297ee5b031d64ff30147d9c4af17b1e4b394cd1fab87",
                licenseUrl = "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF",
            ),
            ModelEntry(
                id = "qwen3.5-4b-q4_k_m", title = "Qwen 3.5 4B",
                url = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF/resolve/e87f176479d0855a907a41277aca2f8ee7a09523/Qwen3.5-4B-Q4_K_M.gguf",
                sizeBytes = 2740937888L, description = "Q4_K_M · Unsloth · texte local",
                useCases = "Code, raisonnement et documents",
                sha256 = "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4",
                licenseUrl = "https://huggingface.co/unsloth/Qwen3.5-4B-GGUF",
            ),
            ModelEntry(
                id = "qwen3.5-2b-q4_k_m", title = "Qwen 3.5 2B",
                url = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/f6d5376be1edb4d416d56da11e5397a961aca8ae/Qwen3.5-2B-Q4_K_M.gguf",
                sizeBytes = 1280835840L, description = "Q4_K_M · Unsloth · texte local",
                useCases = "Usage quotidien et résumés rapides",
                sha256 = "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223",
                licenseUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF",
            ),
            ModelEntry(
                id = "qwen3.5-2b-q5_k_m", title = "Qwen 3.5 2B · Q5_K_M",
                url = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/f6d5376be1edb4d416d56da11e5397a961aca8ae/Qwen3.5-2B-Q5_K_M.gguf",
                sizeBytes = 1435238656L, description = "Q5_K_M · Unsloth · texte local",
                useCases = "Comparer précision et consommation mémoire",
                sha256 = "1885b3a9195f8cc09da9a7a7a75afdc1e8d5cbf9fc4a499c3961dddea37098ac",
                licenseUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF",
            ),
            ModelEntry(
                id = "qwen3.5-2b-q6_k", title = "Qwen 3.5 2B · Q6_K",
                url = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/f6d5376be1edb4d416d56da11e5397a961aca8ae/Qwen3.5-2B-Q6_K.gguf",
                sizeBytes = 1574961408L, description = "Q6_K · Unsloth · texte local",
                useCases = "Comparer précision et consommation mémoire",
                sha256 = "fc90339420b4298887aafb307a4291c55440b730133bbffe6ba9630503dcb548",
                licenseUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF",
            ),
            ModelEntry(
                id = "qwen3.5-2b-q8_0", title = "Qwen 3.5 2B · Q8_0",
                url = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/f6d5376be1edb4d416d56da11e5397a961aca8ae/Qwen3.5-2B-Q8_0.gguf",
                sizeBytes = 2012012800L, description = "Q8_0 · Unsloth · texte local",
                useCases = "Comparer précision et consommation mémoire",
                sha256 = "1b04acba824817554f4ce23639bc8495ff70453b8fcb047900c731521021f2c1",
                licenseUrl = "https://huggingface.co/unsloth/Qwen3.5-2B-GGUF",
            ),
            ModelEntry(
                id = "qwen3-4b-instruct-2507-q4_k_m", title = "Qwen 3 4B Instruct 2507",
                url = "https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/resolve/a06e946bb6b655725eafa393f4a9745d460374c9/Qwen3-4B-Instruct-2507-Q4_K_M.gguf",
                sizeBytes = 2497281120L, description = "Q4_K_M · Unsloth · texte local",
                useCases = "Instructions directes et code",
                sha256 = "3605803b982cb64aead44f6c1b2ae36e3acdb41d8e46c8a94c6533bc4c67e597",
                licenseUrl = "https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF",
            ),
            ModelEntry(
                id = "qwen3-8b-q4_k_m", title = "Qwen 3 8B",
                url = "https://huggingface.co/unsloth/Qwen3-8B-GGUF/resolve/a6adef130ffb23ddaf1a62fec9dced968c9bc482/Qwen3-8B-Q4_K_M.gguf",
                sizeBytes = 5027784512L, description = "Q4_K_M · Unsloth · texte local",
                useCases = "Raisonnement, RAM importante",
                sha256 = "120307ba529eb2439d6c430d94104dabd578497bc7bfe7e322b5d9933b449bd4",
                licenseUrl = "https://huggingface.co/unsloth/Qwen3-8B-GGUF",
            ),
            ModelEntry(
                id = "qwen3-14b-q4_k_m", title = "Qwen 3 14B",
                url = "https://huggingface.co/unsloth/Qwen3-14B-GGUF/resolve/a04a82c4739b3ef5fa6da7d10261db2c67dd1985/Qwen3-14B-Q4_K_M.gguf",
                sizeBytes = 9001753984L, description = "Q4_K_M · Unsloth · expérimental",
                useCases = "Essai sur stockage, réponses très lentes possibles",
                sha256 = "5eaa0870bd81ed3b58a630a271234cfa604e43ffb3a19cd68e54a80dd9d52a66",
                licenseUrl = "https://huggingface.co/unsloth/Qwen3-14B-GGUF",
            ),
            ModelEntry(
                id = "qwen3.5-9b-q4_k_m", title = "Qwen 3.5 9B",
                url = "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/3885219b6810b007914f3a7950a8d1b469d598a5/Qwen3.5-9B-Q4_K_M.gguf",
                sizeBytes = 5680522464L, description = "Q4_K_M · Unsloth · texte local",
                useCases = "Analyse complexe, RAM importante",
                sha256 = "03b74727a860a56338e042c4420bb3f04b2fec5734175f4cb9fa853daf52b7e8",
                licenseUrl = "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF",
            ),
            ModelEntry(
                id = "qwen3.5-9b-ud-iq2_xxs", title = "Qwen 3.5 9B léger",
                url = "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF/resolve/3885219b6810b007914f3a7950a8d1b469d598a5/Qwen3.5-9B-UD-IQ2_XXS.gguf",
                sizeBytes = 3190613216L, description = "UD-IQ2_XXS · 9B en 3,19 Go de stockage · Unsloth",
                useCases = "Essayer un 9B avec moins de RAM, au prix d’une qualité potentiellement moindre. Pour la qualité, compare avec le 4B Q4.",
                sha256 = "570ce2bbc92545cffbcb01df43cba59d86093dadc34c25da9f554d256bc70b91",
                licenseUrl = "https://huggingface.co/unsloth/Qwen3.5-9B-GGUF",
            ),
            ModelEntry(
                id = "smollm3-3b-q4_k_m", title = "SmolLM3 3B",
                url = "https://huggingface.co/unsloth/SmolLM3-3B-GGUF/resolve/a7bc17204c8a326d6bd6e466e076959eddae2025/SmolLM3-3B-Q4_K_M.gguf",
                sizeBytes = 1915306528L, description = "Q4_K_M · Unsloth · texte local",
                useCases = "Rédaction multilingue et synthèse",
                sha256 = "4de907d2d388a5508fb7cb443a06effe14cce3518b0a78d3bdd9e74d9edce989",
                licenseUrl = "https://huggingface.co/unsloth/SmolLM3-3B-GGUF",
            ),
            ModelEntry(
                id = "qwen2.5-1.5b-q4_k_m",
                title = "Qwen 2.5 · 1,5B · équilibré",
                url = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/91cad51170dc346986eccefdc2dd33a9da36ead9/qwen2.5-1.5b-instruct-q4_k_m.gguf",
                sizeBytes = 1117320736L,
                description = "1,12 Go · compromis qualité et rapidité. Licence Apache 2.0.",
                useCases = "Chat général, résumés, rédaction, questions techniques courantes.",
                sha256 = "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e",
                licenseUrl = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/blob/91cad51170dc346986eccefdc2dd33a9da36ead9/LICENSE",
            ),
            ModelEntry(
                id = "qwen2.5-3b-q4_k_m",
                title = "Qwen 2.5 · 3B · qualité",
                url = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/7dabda4d13d513e3e842b20f0d435c732f172cbe/qwen2.5-3b-instruct-q4_k_m.gguf",
                sizeBytes = 2104932768L,
                description = "2,10 Go · réponses plus riches, au moins 4 Go de RAM conseillés. Licence Qwen Research (conditions spécifiques).",
                useCases = "Réponses plus riches, documents, raisonnement et code léger à intermédiaire.",
                sha256 = "626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d",
                licenseUrl = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/blob/7dabda4d13d513e3e842b20f0d435c732f172cbe/LICENSE",
            ),
        )

        internal fun safeFilename(name: String): String {
            val basename = name.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("(?i)\\.gguf$"), "")
                .replace(Regex("[^A-Za-z0-9._-]+"), "_")
                .trim('.', '_', '-').take(100).ifBlank { "modele" }
            return "$basename.gguf"
        }

        internal fun validateHeader(file: File) {
            require(file.length() >= 16) { "Le fichier est trop court pour être un modèle GGUF." }
            file.inputStream().use { input ->
                val header = ByteArray(8)
                var read = 0
                while (read < header.size) {
                    val count = input.read(header, read, header.size - read)
                    require(count > 0) { "En-tête GGUF incomplet." }
                    read += count
                }
                validateHeader(header, read)
            }
        }

        private fun validateHeader(header: ByteArray, size: Int) {
            // A stream may return fewer than eight bytes initially; final file validation covers that case.
            if (size < 8) return
            require(header[0] == 'G'.code.toByte() && header[1] == 'G'.code.toByte() &&
                header[2] == 'U'.code.toByte() && header[3] == 'F'.code.toByte()) {
                "Ce fichier n’est pas un modèle GGUF."
            }
            require(header[4].toInt() in 2..3 && header.slice(5..7).all { it == 0.toByte() }) {
                "Version GGUF non prise en charge (versions 2 et 3 attendues)."
            }
        }

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
