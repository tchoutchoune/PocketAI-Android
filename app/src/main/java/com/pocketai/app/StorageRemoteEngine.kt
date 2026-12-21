package com.pocketai.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.arm.aichat.InferenceEngine
import com.arm.aichat.InferenceOptions
import com.arm.aichat.ModelContextException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.IOException

internal class StorageRemoteEngine(context: Context) : InferenceEngine {
    private val app = context.applicationContext
    private val mutable = MutableStateFlow<InferenceEngine.State>(InferenceEngine.State.Initialized)
    override val state = mutable.asStateFlow()
    @Volatile private var remote: IStorageWorker? = null
    @Volatile private var ready = CompletableDeferred<IStorageWorker>()
    @Volatile private var threads = 4
    @Volatile private var cancelled = false
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!bound) return
            val endpoint = IStorageWorker.Stub.asInterface(binder)
            remote = endpoint
            ready.complete(endpoint)
        }
        override fun onServiceDisconnected(name: ComponentName) = disconnected()
        override fun onBindingDied(name: ComponentName) = disconnected()
        override fun onNullBinding(name: ComponentName) = disconnected()
    }

    private fun disconnected() {
        val failure = IOException("La lecture directe a été arrêtée par Android. Recharge le modèle pour réessayer.")
        mutable.value = InferenceEngine.State.Error(failure)
        remote = null
        ready.completeExceptionally(failure)
    }

    private suspend fun link(): IStorageWorker {
        remote?.let { return it }
        withContext(Dispatchers.Main.immediate) {
            if (!bound) {
                ready = CompletableDeferred()
                bound = app.bindService(Intent(app, StorageWorkerService::class.java), connection, Context.BIND_AUTO_CREATE)
                if (!bound) disconnected()
            }
        }
        return try { withTimeout(5_000) { ready.await() } }
        catch (_: TimeoutCancellationException) { throw IOException("Le moteur de lecture directe n’a pas démarré.") }
    }

    private suspend fun call(op: Int, data: Bundle = Bundle(), fd: ParcelFileDescriptor? = null): Bundle =
        withContext(Dispatchers.IO) {
            val reply = try {
                val worker = link()
                if (fd == null) worker.request(op, data) else worker.load(data, fd)
            } catch (e: android.os.RemoteException) {
                disconnected()
                throw IOException("Le moteur de lecture directe s’est arrêté.", e)
            }
            if (reply.getBoolean("cancelled")) throw CancellationException()
            reply.getString("error")?.let {
                val failure = if (reply.getBoolean("contextError")) ModelContextException() else IOException(it)
                if (reply.getBoolean("fatal")) mutable.value = InferenceEngine.State.Error(failure)
                throw failure
            }
            reply
        }

    override suspend fun configure(options: InferenceOptions) {
        require(options.gpuLayers == 0 && options.contextSize == 512 && options.compact)
        threads = options.threads.coerceIn(1, 4)
    }
    suspend fun loadDescriptor(fd: ParcelFileDescriptor) {
        mutable.value = InferenceEngine.State.LoadingModel
        cancelled = false
        try {
            call(StorageCommand.LOAD, Bundle().apply { putInt("threads", threads) }, fd)
            if (cancelled) throw CancellationException()
            mutable.value = InferenceEngine.State.ModelReady
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutable.value = InferenceEngine.State.Error(e)
            throw e
        }
    }

    override suspend fun loadModel(pathToModel: String): Unit = error("Un descripteur est requis.")
    override suspend fun diagnostics() = if (remote == null) "" else call(StorageCommand.INFO).getString("text").orEmpty()
    override suspend fun promptTokenCount(message: String) =
        call(StorageCommand.COUNT, text(message)).getInt("count")
    override suspend fun promptCapacity() = call(StorageCommand.CAPACITY).getInt("count")
    override suspend fun setSystemPrompt(systemPrompt: String) { call(StorageCommand.SYSTEM, text(systemPrompt)) }
    override fun sendUserPrompt(message: String, predictLength: Int): Flow<String> = flow {
        cancelled = false
        mutable.value = InferenceEngine.State.Generating
        try {
            call(StorageCommand.START, text(message).apply { putInt("tokens", predictLength) })
            while (!cancelled) {
                val next = call(StorageCommand.NEXT)
                if (next.getBoolean("end")) break
                next.getString("text")?.let { emit(it) }
            }
        } finally {
            withContext(NonCancellable) {
                if (remote != null) runCatching { call(StorageCommand.FINISH) }
            }
            if (mutable.value !is InferenceEngine.State.Error) mutable.value = InferenceEngine.State.ModelReady
        }
    }
    override suspend fun tuneThreads(maxThreads: Int) = threads.coerceAtMost(maxThreads)
    override suspend fun bench(pp: Int, tg: Int, pl: Int, nr: Int) =
        "La lecture directe ne lance pas de benchmark prolongé."
    override fun cancelGeneration() {
        cancelled = true
        runCatching { remote?.cancel() }
    }
    override fun setThreadLimit(threads: Int) {
        this.threads = threads.coerceIn(1, 4)
        runCatching { remote?.setThreads(this.threads) }
    }
    override suspend fun cleanUp() {
        if (remote != null) call(StorageCommand.CLEAR)
        mutable.value = InferenceEngine.State.Initialized
    }
    override suspend fun destroy() {
        cancelGeneration()
        try {
            if (remote != null) cleanUp()
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                if (bound) app.unbindService(connection)
                bound = false
                remote = null
                mutable.value = InferenceEngine.State.Uninitialized
            }
        }
    }
    private fun text(value: String) = Bundle().apply { putString("text", value) }
}
