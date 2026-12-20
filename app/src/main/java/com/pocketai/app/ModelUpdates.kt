package com.pocketai.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

internal object PublishedModel {
    fun repo(seed: ModelEntry): String {
        val name = seed.url.removePrefix("https://huggingface.co/").substringBefore("/resolve/")
        require(name.matches(Regex("(Qwen|unsloth)/[a-zA-Z0-9._-]+")))
        return name
    }

    fun parse(seed: ModelEntry, json: String): ModelEntry {
        val data = JSONObject(json)
        val repo = repo(seed)
        require(data.getString("id") == repo)
        val revision = data.getString("sha")
        require(revision.matches(Regex("[a-f0-9]{40}")))
        val filename = seed.url.substringAfterLast('/')
        val siblings = data.getJSONArray("siblings")
        val item = (0 until siblings.length()).map { siblings.getJSONObject(it) }
            .single { it.getString("rfilename") == filename }
        val lfs = item.getJSONObject("lfs")
        val hash = lfs.getString("sha256")
        val bytes = lfs.getLong("size")
        require(hash.matches(Regex("[a-f0-9]{64}")))
        require(bytes == item.getLong("size") && bytes in seed.sizeBytes / 2..seed.sizeBytes * 3 / 2)
        return seed.copy(url = "https://huggingface.co/$repo/resolve/$revision/$filename",
            sizeBytes = bytes, sha256 = hash)
    }
}

internal class ModelUpdates(private val context: Context) {
    private val prefs = context.getSharedPreferences("gguf-updates", Context.MODE_PRIVATE)
    private val directory = File(context.filesDir, "models")
    val enabled get() = prefs.getBoolean("auto", true)
    val status get() = prefs.getString("status", null) ?: "Aucune vérification pour le moment."

    fun schedule(enable: Boolean = enabled) {
        prefs.edit().putBoolean("auto", enable).apply()
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        if (!enable) {
            scheduler.cancel(JOB_ID)
            return
        }
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, ModelUpdateService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresCharging(true).setRequiresStorageNotLow(true)
            .setPeriodic(TimeUnit.DAYS.toMillis(1)).setPersisted(true).build()
        if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS)
            prefs.edit().putString("status", "Planification indisponible. Vérifie manuellement.").apply()
    }

    fun current(seed: ModelEntry): File? {
        val name = prefs.getString("file.${seed.id}", null) ?: return null
        return File(directory, name).takeIf { it.isFile && it.length() == prefs.getLong("size.${seed.id}", -1) }
    }

    fun register(entry: ModelEntry, file: File) {
        require(file.parentFile == directory && file.isFile && file.length() == entry.sizeBytes)
        check(prefs.edit().putString("file.${entry.id}", file.name)
            .putLong("size.${entry.id}", entry.sizeBytes)
            .putString("digest.${entry.id}", requireNotNull(entry.sha256)).commit())
    }

    suspend fun refresh(repository: ModelRepository, automatic: Boolean,
        resolve: suspend (ModelEntry) -> ModelEntry = repository::latest): String = withContext(Dispatchers.IO) {
        if (!lock.tryLock()) return@withContext "Vérification déjà en cours"
        try {
            var checked = 0
            var changed = 0
            val failed = mutableListOf<String>()
            for (seed in ModelRepository.catalogue) {
                currentCoroutineContext().ensureActive()
                if (automatic && !enabled) break
                val old = current(seed) ?: continue
                try {
                    val latest = resolve(seed)
                    if (latest.sha256 != prefs.getString("digest.${seed.id}", null)) {
                        if (current(seed) != old) continue
                        repository.install(latest, old) { _, _ -> }
                        changed++
                    }
                    checked++
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed.add(seed.title)
                }
            }
            val result = buildString {
                append(android.text.format.DateFormat.format("dd/MM HH:mm", System.currentTimeMillis()))
                if (checked == 0 && failed.isEmpty()) append(" · Aucun modèle du catalogue installé")
                else append(" · $checked vérifié(s) · $changed mis à jour")
                if (failed.isNotEmpty()) append(" · Échec : " + failed.joinToString())
                if (changed > 0) append(" · Charge la nouvelle version. L’ancienne reste disponible.")
            }
            prefs.edit().putString("status", result).apply()
            result
        } finally { lock.unlock() }
    }

    companion object {
        const val JOB_ID = 44017
        private val lock = Mutex()
    }
}

class ModelUpdateService : JobService() {
    private var running: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        running = CoroutineScope(Dispatchers.Main.immediate).launch {
            try {
                ModelUpdates(applicationContext).refresh(ModelRepository(applicationContext), true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("PocketAI", "Update failed: " + e.javaClass.simpleName)
            }
            if (isActive) jobFinished(params, false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }
}
