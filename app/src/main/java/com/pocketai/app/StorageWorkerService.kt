package com.pocketai.app

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.arm.aichat.InferenceOptions
import com.arm.aichat.ModelContextException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

internal object StorageCommand {
    const val LOAD = 1
    const val SYSTEM = 2
    const val COUNT = 3
    const val CAPACITY = 4
    const val START = 5
    const val NEXT = 6
    const val FINISH = 7
    const val INFO = 8
    const val CLEAR = 9
}

class StorageWorkerService : Service() {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = Mutex()
    @Volatile private var engine: InferenceEngine? = null
    @Volatile private var streamJob: Job? = null
    private var stream: Channel<String>? = null

    private fun current(): InferenceEngine = checkNotNull(engine) { "Aucun modèle chargé." }
    private suspend fun finishStream() {
        streamJob?.let {
            engine?.cancelGeneration()
            it.cancelAndJoin()
        }
        streamJob = null
        stream = null
    }

    private val endpoint = object : IStorageWorker.Stub() {
        override fun request(op: Int, args: Bundle): Bundle = handle(op, args, null)
        override fun load(args: Bundle, model: ParcelFileDescriptor): Bundle =
            model.use { handle(StorageCommand.LOAD, args, it) }

        private fun handle(op: Int, args: Bundle, model: ParcelFileDescriptor?): Bundle {
            check(Binder.getCallingUid() == Process.myUid())
            return runBlocking {
                commands.withLock {
                    try { execute(op, args, model) }
                    catch (_: CancellationException) { Bundle().apply { putBoolean("cancelled", true) } }
                    catch (e: Exception) {
                        Bundle().apply {
                            putBoolean("contextError", e is ModelContextException)
                            putBoolean("fatal", engine?.state?.value is InferenceEngine.State.Error)
                            putString("error", e.message ?: "Le moteur à faible mémoire s’est arrêté.")
                        }
                    }
                }
            }
        }

        override fun cancel() {
            if (Binder.getCallingUid() != Process.myUid()) return
            engine?.cancelGeneration()
            streamJob?.cancel()
        }
        override fun setThreads(threads: Int) {
            if (Binder.getCallingUid() == Process.myUid()) engine?.setThreadLimit(threads.coerceIn(1, 4))
        }
    }

    override fun onBind(intent: Intent): Binder? = endpoint.takeIf { BuildConfig.STORAGE_PREVIEW }

    private suspend fun execute(op: Int, args: Bundle, model: ParcelFileDescriptor?): Bundle {
        val result = Bundle()
        val message = args.getString("text").orEmpty()
        when (op) {
            StorageCommand.LOAD -> {
                finishStream()
                val fd = requireNotNull(model) { "Aucun fichier sélectionné." }
                require(StoragePolicy.digestFor(fd.statSize) != null) { "Ce modèle n’est pas encore pris en charge en lecture directe." }
                val profile = HardwareProfile.detect(this)
                val mode = StoragePolicy.plan(profile, fd.statSize)
                    ?: error(StoragePolicy.status(profile, fd.statSize))
                Os.setenv("LLAMA_DISK_STREAM_MB", mode.arena.toString(), true)
                Os.setenv("LLAMA_DISK_PIN_MB", mode.pinned.toString(), true)
                Os.setenv("LLAMA_DISK_PREFETCH", if (mode.prefetch) "1" else "0", true)
                val threads = args.getInt("threads", 4).coerceIn(1, 4)
                val active = engine ?: AiChat.getStoragePreviewEngine(this).also { engine = it }
                active.cleanUp()
                active.configure(InferenceOptions(threads, 512, 32, 0,
                    temperature = 0.6f, compact = true))
                active.loadModel("fd:${fd.fd}")
            }
            StorageCommand.SYSTEM -> current().setSystemPrompt(message)
            StorageCommand.COUNT -> result.putInt("count", current().promptTokenCount(message))
            StorageCommand.CAPACITY -> result.putInt("count", current().promptCapacity())
            StorageCommand.START -> {
                finishStream()
                require(message.length in 1..8192 && "<|" !in message) { "Message trop long ou balises réservées." }
                val output = Channel<String>(capacity = 8)
                stream = output
                streamJob = worker.launch {
                    try {
                        current().sendUserPrompt(message, args.getInt("tokens", 160).coerceIn(1, 256))
                            .collect { output.send(it) }
                        output.close()
                    } catch (e: CancellationException) {
                        output.close()
                        throw e
                    } catch (e: Exception) { output.close(e) }
                }.also { job -> job.invokeOnCompletion { output.close() } }
            }
            StorageCommand.NEXT -> {
                val output = stream ?: return result.apply { putBoolean("end", true) }
                val value = output.receiveCatching()
                value.exceptionOrNull()?.let { throw IOException(it.message, it) }
                if (value.isClosed) result.putBoolean("end", true)
                else {
                    val text = StringBuilder(value.getOrThrow())
                    repeat(7) { output.tryReceive().getOrNull()?.let { text.append(it) } }
                    result.putString("text", text.toString())
                }
            }
            StorageCommand.FINISH -> finishStream()
            StorageCommand.INFO -> result.putString("text", engine?.diagnostics().orEmpty())
            StorageCommand.CLEAR -> { finishStream(); engine?.cleanUp() }
            else -> error("Commande de lecture directe inconnue.")
        }
        return result
    }

    override fun onDestroy() {
        engine?.cancelGeneration()
        worker.cancel()
        val previous = engine
        CoroutineScope(Dispatchers.IO).launch { previous?.cleanUp() }
        super.onDestroy()
    }
}
