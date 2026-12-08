package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Builds with the NPU runtime AAR: LiteRT 2.x CompiledModel with this phone's vendor dispatch library. */
object LiteRtNpuModelFactory {
    const val AVAILABLE = true

    /**
     * [vote]: the Hexagon clock vote (Qualcomm only). Leave it at [NpuVotePolicy.APP]: the dispatch library keeps the
     * vote of the first NPU model opened in the process for the life of the process (see [NpuVotePolicy]), so a
     * different vote here would only take effect when this model happens to open first. Default vote vs high
     * performance: Parakeet encoder on the S24 Ultra 154-205 vs 34 ms per 5 s window (Device Run 2026-12-01).
     */
    fun open(context: Context, modelPath: String, vote: NpuVote = NpuVotePolicy.APP): LiteRtNpuModel {
        val status = LiteRtNpuSupport.status(context)
        val env = Environment.create(
            mapOf(
                Environment.Option.DispatchLibraryDir to LiteRtNpuSupport.dispatchDir(context, status),
            ),
        )
        val options = CompiledModel.Options(Accelerator.NPU).apply {
            NpuVotePolicy.requested(status.vendor, vote)?.let { requested ->
                qualcommOptions = CompiledModel.QualcommOptions(
                    // Info (the default) logs every graph execution; that slowed LiteRT-LM's Gemma decode when these
                    // options were the ones the dispatch library kept.
                    logLevel = CompiledModel.QualcommOptions.LogLevel.OFF,
                    htpPerformanceMode = when (requested) {
                        NpuVote.BURST -> CompiledModel.QualcommOptions.HtpPerformanceMode.BURST
                        NpuVote.HIGH_PERFORMANCE -> CompiledModel.QualcommOptions.HtpPerformanceMode.HIGH_PERFORMANCE
                        NpuVote.DEFAULT -> CompiledModel.QualcommOptions.HtpPerformanceMode.DEFAULT
                    },
                )
            }
        }
        val model = try {
            CompiledModel.create(modelPath, options, env)
        } catch (error: Exception) {
            env.close()
            throw error
        }
        return CompiledNpuModel(env, model)
    }
}

private class CompiledNpuModel(
    private val env: Environment,
    private val model: CompiledModel,
) : LiteRtNpuModel {
    private val inputs: List<TensorBuffer> = model.createInputBuffers()
    private val outputs: List<TensorBuffer> = model.createOutputBuffers()

    override fun run(input: ByteBuffer, inputIsFloat: Boolean, outputIsFloat: List<Boolean>): List<ByteBuffer> {
        require(inputs.size == 1) { "Expected one input, model has ${inputs.size}" }
        require(outputIsFloat.size == outputs.size) { "Expected ${outputIsFloat.size} outputs, model has ${outputs.size}" }
        input.rewind()
        if (inputIsFloat) {
            val values = FloatArray(input.remaining() / Float.SIZE_BYTES)
            input.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer().get(values)
            inputs[0].writeFloat(values)
        } else {
            val bytes = ByteArray(input.remaining())
            input.duplicate().get(bytes)
            inputs[0].writeInt8(bytes)
        }
        model.run(inputs, outputs)
        return outputs.mapIndexed { index, output ->
            if (outputIsFloat[index]) {
                val values = output.readFloat()
                ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).also {
                    it.asFloatBuffer().put(values)
                }
            } else {
                ByteBuffer.wrap(output.readInt8()).order(ByteOrder.nativeOrder())
            }
        }
    }

    override fun runTensors(inputs: List<NpuTensor>, outputTypes: List<NpuDType>): List<NpuTensor> {
        require(inputs.size == this.inputs.size) { "Expected ${this.inputs.size} inputs, got ${inputs.size}" }
        require(outputTypes.size == outputs.size) { "Expected ${outputs.size} outputs, got ${outputTypes.size}" }
        inputs.forEachIndexed { index, tensor ->
            when (tensor) {
                is NpuTensor.Floats -> this.inputs[index].writeFloat(tensor.values)
                is NpuTensor.Bytes -> this.inputs[index].writeInt8(tensor.values)
                is NpuTensor.Shorts -> this.inputs[index].writeInt16(tensor.values)
            }
        }
        model.run(this.inputs, outputs)
        return outputs.mapIndexed { index, output ->
            when (outputTypes[index]) {
                NpuDType.FLOAT32 -> NpuTensor.Floats(output.readFloat())
                NpuDType.INT8, NpuDType.UINT8 -> NpuTensor.Bytes(output.readInt8())
                NpuDType.INT16 -> NpuTensor.Shorts(output.readInt16())
            }
        }
    }

    override fun close() {
        inputs.forEach { it.close() }
        outputs.forEach { it.close() }
        model.close()
        env.close()
    }
}
