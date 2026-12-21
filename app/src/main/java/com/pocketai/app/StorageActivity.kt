package com.pocketai.app

import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.system.Os
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.arm.aichat.InferenceOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** A foreground-only, non-exported CPU session. It does not open the normal chat database. */
class StorageActivity : AppCompatActivity() {
    private var engine: InferenceEngine? = null
    private var task: Job? = null
    private var ready = false
    private var closing = false
    private var release: Job? = null
    private lateinit var choose: Button
    private lateinit var send: Button
    private lateinit var stop: Button
    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var transcript: LinearLayout
    private val power by lazy { getSystemService(PowerManager::class.java) }
    private val thermal = PowerManager.OnThermalStatusChangedListener { level ->
        if (level >= PowerManager.THERMAL_STATUS_SEVERE) {
            dropModel()
            if (::status.isInitialized) status.text = "Téléphone chaud : le mode Stockage a été arrêté."
        } else if (level >= PowerManager.THERMAL_STATUS_MODERATE) engine?.setThreadLimit(2)
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !closing) launchTask {
            val name = "Qwen3 8B Q4_K_M"
            load(ModelSource(name, StoragePolicy.FILE_BYTES, uri))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.STORAGE_PREVIEW || android.app.Application.getProcessName() != "$packageName:storage") {
            finish(); return
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, window ->
            val insets = window.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            val pad = (12 * resources.displayMetrics.density).toInt()
            view.setPadding(insets.left + pad, insets.top + pad, insets.right + pad, insets.bottom + pad)
            window
        }
        fun label(value: String, size: Float) = TextView(this).apply { text = value; textSize = size }
        fun button(title: String, action: () -> Unit) =
            Button(this).apply { text = title; setOnClickListener { action() } }
        root.addView(label("PocketAI · Mode Stockage (test)", 22f))
        root.addView(label("Qwen3 8B Q4_K_M d’Unsloth uniquement. Aucun fichier copié. Plus lent que le mode normal. La session n’est pas sauvegardée.", 14f))
        choose = button("Choisir le GGUF sur le téléphone") {
            if (task?.isActive != true && release?.isActive != true) picker.launch(arrayOf("*/*"))
        }
        root.addView(choose)
        status = label("Sélectionne le fichier déjà téléchargé.", 15f)
        root.addView(status)
        transcript = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(transcript) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        input = EditText(this).apply { hint = "Écris un message court"; maxLines = 4 }
        root.addView(input)
        val row = LinearLayout(this)
        send = button("Envoyer") { startReply(scroll) }
        stop = button("Arrêter") {
            engine?.cancelGeneration()
            if (!ready) dropModel()
        }
        row.addView(send); row.addView(stop)
        row.addView(button("Quitter") { closeSession() })
        root.addView(row)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = closeSession()
        })
        runCatching { power?.addThermalStatusListener(mainExecutor, thermal) }
        refresh()
        if (savedInstanceState == null) {
            val uri = intent.getStringExtra("uri")?.let(Uri::parse)
            val path = intent.getStringExtra("file")
            if (uri != null || path != null) launchTask {
                val local = path?.let {
                    val file = File(it).canonicalFile
                    require(file.parentFile == File(filesDir, "models").canonicalFile) { "Fichier refusé." }
                    file
                }
                load(ModelSource("Qwen3 8B Q4_K_M", StoragePolicy.FILE_BYTES, uri, local))
            }
        }
    }

    private fun refresh() {
        val busy = task?.isActive == true || release?.isActive == true
        choose.isEnabled = !busy && !closing
        send.isEnabled = ready && !busy && !closing
        stop.isEnabled = task?.isActive == true && !closing
    }

    private fun launchTask(block: suspend () -> Unit) {
        if (closing || task?.isActive == true || release?.isActive == true) return
        val job = lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                status.text = e.message ?: "Session interrompue."
                if (engine?.state?.value !is InferenceEngine.State.ModelReady) ready = false
            } finally { task = null; refresh() }
        }
        task = job
        job.start()
        refresh()
    }

    private suspend fun load(source: ModelSource) {
        ready = false
        engine?.cleanUp()
        transcript.removeAllViews()
        refresh()
        fun plan() = StoragePolicy.plan(HardwareProfile.detect(this), source.bytes)
            ?: error("Mémoire disponible insuffisante ou téléphone trop chaud pour le mode Stockage.")
        plan()
        status.text = "Vérification du fichier sans copie…"
        lateinit var active: InferenceEngine
        LocalModels(this).storageLoad(source, beforeLoad = {
            withContext(Dispatchers.Main) {
                val mode = plan()
                Os.setenv("LLAMA_DISK_STREAM_MB", mode.arena.toString(), true)
                Os.setenv("LLAMA_DISK_PIN_MB", mode.pinned.toString(), true)
                Os.setenv("LLAMA_DISK_PREFETCH", if (mode.prefetch) "1" else "0", true)
                status.text = "Ouverture du GGUF local…"
                active = engine ?: AiChat.getStoragePreviewEngine(this@StorageActivity).also { engine = it }
                active.configure(InferenceOptions(threads = 4, contextSize = 512, batchSize = 32,
                    gpuLayers = 0, temperature = 0.6f, compact = true))
                if ((power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_MODERATE) active.setThreadLimit(2)
            }
        }, loader = { path -> active.loadModel(path) })
        active.setSystemPrompt("Réponds en français, clairement et brièvement.")
        ready = true
        status.text = "Prêt · CPU · contexte de 512 tokens · fichier original intact."
    }

    private fun startReply(scroll: ScrollView) {
        val prompt = input.text.toString().trim()
        if (!StoragePolicy.validPrompt(prompt)) { status.text = "Écris un message de 1 à 1 600 caractères sans balises de contrôle."; return }
        val active = engine ?: return
        if (!ready) return
        launchTask {
            if (active.promptTokenCount(prompt) + 32 > active.promptCapacity()) {
                status.text = "Le message est trop long pour ce profil. Raccourcis-le."; return@launchTask
            }
            fun entry(value: String) = TextView(this).apply { text = value; textSize = 16f; setTextIsSelectable(true) }
            transcript.addView(entry("Toi : $prompt"))
            val answer = entry("")
            transcript.addView(answer)
            while (transcript.childCount > 24) transcript.removeViewAt(0)
            input.text.clear()
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            status.text = "Lecture des poids et génération en cours…"
            val raw = StringBuilder()
            val preview = StreamingPreview()
            var interrupted = false
            try {
                active.sendUserPrompt(prompt, 160).collect { token ->
                    raw.append(token)
                    if (preview.shouldSample(android.os.SystemClock.elapsedRealtime(), raw.length)) {
                        answer.text = ResponseText.visible(raw.toString())
                    }
                }
            } catch (e: CancellationException) { interrupted = true; throw e }
            finally {
                answer.text = ResponseText.visible(raw.toString())
                if (isFinishing || interrupted) status.text = "Session interrompue."
            }
            ready = active.state.value is InferenceEngine.State.ModelReady
            status.text = if (ready) "Prêt · génération terminée." else "Recharge le GGUF pour reprendre."
        }
    }

    private fun dropModel() {
        if (!ready && task?.isActive != true) return
        ready = false
        engine?.cancelGeneration()
        val running = task
        running?.cancel()
        release = lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            running?.join()
            runCatching { engine?.cleanUp() }
        }.also { job ->
            job.invokeOnCompletion { runOnUiThread { refresh() } }
        }
        release?.start()
        refresh()
    }

    private fun closeSession() {
        if (closing) return
        closing = true
        dropModel()
        lifecycleScope.launch { release?.join(); finish() }
    }

    override fun onStop() {
        if (::status.isInitialized && (ready || task?.isActive == true)) {
            dropModel()
            status.text = "Modèle déchargé en arrière-plan. Sélectionne à nouveau le fichier."
        }
        super.onStop()
    }

    override fun onDestroy() {
        runCatching { power?.removeThermalStatusListener(thermal) }
        val previous = engine
        previous?.cancelGeneration()
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch { runCatching { previous?.destroy() } }
        super.onDestroy()
    }
}
