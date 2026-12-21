package com.arm.aichat

import android.app.Application
import android.content.Context
import com.arm.aichat.internal.InferenceEngineImpl

/**
 * Main entry point for Arm's AI Chat library.
 */
object AiChat {
    /**
     * Get the inference engine single instance.
     */
    fun getInferenceEngine(context: Context) = InferenceEngineImpl.getInstance(context)

    /** Experimental CPU-only engine, kept out of the default process and linker namespace. */
    fun getStoragePreviewEngine(context: Context): InferenceEngine {
        check(Application.getProcessName() == "${context.packageName}:storage")
        return InferenceEngineImpl.getInstance(context, storage = true)
    }
}
