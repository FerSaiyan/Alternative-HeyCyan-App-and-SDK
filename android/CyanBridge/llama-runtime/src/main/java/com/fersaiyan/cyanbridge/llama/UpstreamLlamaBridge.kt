package com.fersaiyan.cyanbridge.llama

/** Small JNI surface backed by official llama.cpp/libmtmd, rather than the old RN wrapper. */
object UpstreamLlamaBridge {
    const val REVISION = "1579b02545274244eb159d204218d8dfab37baf0" // v1.1.1
    const val VISION = 1
    const val AUDIO = 2
    init { System.loadLibrary("cyan_llama") }

    fun interface TokenSink { fun onToken(bytes: ByteArray) }
    /**
     * [gpuLayers] 0 keeps the model on the CPU; any other value loads Vulkan (once per process) and offloads that
     * many layers (negative = all). Falls back to the CPU when there's no usable GPU; see [activeGpu].
     */
    external fun load(modelPath: String, projectorPath: String?, contextSize: Int, threads: Int, embedding: Boolean, gpuLayers: Int): Long
    /** The GPU the model was offloaded to, or null when it runs on the CPU. */
    external fun activeGpu(handle: Long): String?
    external fun release(handle: Long)
    external fun capabilities(handle: Long): Int
    external fun generate(handle: Long, prompt: ByteArray, imagePaths: Array<String>, audioPath: String?, maxTokens: Int,
        temperature: Float, topP: Float, topK: Int, repeatPenalty: Float, seed: Int, grammar: String?, sink: TokenSink, stats: IntArray): ByteArray
    external fun cancel(handle: Long)
    external fun tokenCount(handle: Long, text: ByteArray): Int
    external fun embed(handle: Long, text: ByteArray): FloatArray
}
