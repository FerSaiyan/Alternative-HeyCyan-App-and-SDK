package com.fersaiyan.cyanbridge.ai.speaker

import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** Maps exactly one [SpeakerModelSpec.windowSamples] window of PCM in [-1, 1] to a raw embedding. */
interface SpeakerEmbedder : Closeable {
    val spec: SpeakerModelSpec
    fun embed(window: FloatArray): FloatArray
}

/**
 * CPU [Interpreter] runner, the same path as AudioSpeakerLiteRtProbeTest (about 230 ms per 2 s
 * window on the Pixel 9a AVD). Not thread-safe; callers serialize access.
 */
class LiteRtSpeakerEmbedder(
    override val spec: SpeakerModelSpec,
    modelFile: File,
    threads: Int = 4,
) : SpeakerEmbedder {
    private val interpreter: Interpreter
    private val input = ByteBuffer.allocateDirect(spec.windowSamples * 4).order(ByteOrder.nativeOrder())
    // Flat, so a [1, dims] embedding and a front end's [1, frames, mels] filterbank read the same way.
    private val output = ByteBuffer.allocateDirect(spec.dims * 4).order(ByteOrder.nativeOrder())

    init {
        val buffer = FileInputStream(modelFile).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
        interpreter = Interpreter(buffer, Interpreter.Options().setNumThreads(threads))
        val inShape = interpreter.getInputTensor(0).shape()
        val outShape = interpreter.getOutputTensor(0).shape()
        check(inShape.contentEquals(intArrayOf(1, spec.windowSamples))) {
            interpreter.close()
            "${spec.id} input ${inShape.contentToString()} != [1, ${spec.windowSamples}]"
        }
        check(outShape.firstOrNull() == 1 && outShape.fold(1) { a, d -> a * d } == spec.dims) {
            interpreter.close()
            "${spec.id} output ${outShape.contentToString()} does not hold ${spec.dims} values"
        }
    }

    override fun embed(window: FloatArray): FloatArray {
        require(window.size == spec.windowSamples) { "Window has ${window.size} samples, expected ${spec.windowSamples}" }
        input.rewind()
        input.asFloatBuffer().put(window)
        output.rewind()
        interpreter.run(input, output)
        output.rewind()
        return FloatArray(spec.dims).also { output.asFloatBuffer().get(it) }
    }

    override fun close() = interpreter.close()
}

/**
 * NPU runner for [SpeakerModelSpec.npu] builds (LiteRT CompiledModel on this phone's vendor dispatch library; int16
 * input on MediaTek, float elsewhere): 12 ms per 2 s window on the Fold6 vs about 230 ms on the CPU.
 * Not thread-safe; callers serialize access.
 */
internal class NpuSpeakerEmbedder(
    override val spec: SpeakerModelSpec,
    context: android.content.Context,
    artifact: com.fersaiyan.cyanbridge.localmodels.engine.NpuArtifacts.Artifact,
    modelFile: File,
) : SpeakerEmbedder {
    // Cached for the app's lifetime (VoiceProfile) and run once per question: no held high-performance NPU vote.
    private val runner = com.fersaiyan.cyanbridge.localmodels.engine.NpuFloatRunner.open(
        context, artifact, modelFile.absolutePath, highPerformance = false,
    )

    override fun embed(window: FloatArray): FloatArray {
        require(window.size == spec.windowSamples) { "Window has ${window.size} samples, expected ${spec.windowSamples}" }
        val values = runner.run(window).single()
        check(values.size == spec.dims) { "${spec.id} output has ${values.size} values, expected ${spec.dims}" }
        return values
    }

    override fun close() = runner.close()
}

/**
 * GPU runner for [SpeakerModelSpec.gpu] models: the filterbank front end ([SpeakerModelSpec.frontEnd], PCM ->
 * `float32[1, 198, 80]`) on the CPU Interpreter, the body on the GPU through LiteRtGpu (OpenCL on Snapdragon, OpenGL
 * elsewhere, program cache, checked against the same body on the CPU). Throws when the GPU cannot run the body.
 * Not thread-safe; callers serialize access.
 */
internal class GpuSpeakerEmbedder(
    override val spec: SpeakerModelSpec,
    context: android.content.Context,
    bodyFile: File,
    frontEndFile: File,
) : SpeakerEmbedder {
    private val frontEnd = LiteRtSpeakerEmbedder(checkNotNull(spec.frontEnd) { "${spec.id} has no front end" }, frontEndFile, threads = 2)
    private val body: com.fersaiyan.cyanbridge.localmodels.engine.GpuFloatModel

    init {
        // A filterbank-like probe (log-mel values roughly in [-4, 11]) for the GPU-vs-CPU check.
        val probe = FloatArray(FRAMES * MELS) { i -> ((i * 37 + (i / MELS) * 11) % 150) / 10f - 4f }
        body = try {
            checkNotNull(
                com.fersaiyan.cyanbridge.localmodels.engine.LiteRtGpu.open(
                    context, bodyFile, com.google.ai.edge.litert.CompiledModel.GpuOptions.Precision.FP16, listOf(probe),
                ),
            ) { "GPU could not run ${bodyFile.name}" }
        } catch (error: Throwable) {
            frontEnd.close()
            throw error
        }
    }

    override fun embed(window: FloatArray): FloatArray {
        require(window.size == spec.windowSamples) { "Window has ${window.size} samples, expected ${spec.windowSamples}" }
        val fbank = frontEnd.embed(window)
        val values = body.run(fbank).single()
        check(values.size == spec.dims) { "${spec.id} output has ${values.size} values, expected ${spec.dims}" }
        return values
    }

    override fun close() {
        body.close()
        frontEnd.close()
    }

    private companion object {
        const val FRAMES = 198
        const val MELS = 80
    }
}
